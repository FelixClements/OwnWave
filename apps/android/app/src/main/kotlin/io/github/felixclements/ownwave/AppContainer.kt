package io.github.felixclements.ownwave

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import coil3.SingletonImageLoader
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.auth.AccountRepository
import io.github.felixclements.ownwave.auth.AuthInterceptor
import io.github.felixclements.ownwave.auth.DeviceRepository
import io.github.felixclements.ownwave.auth.OfUser
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.auth.SessionStore
import io.github.felixclements.ownwave.auth.TokenCipher
import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.data.ApiFactory
import io.github.felixclements.ownwave.data.HomeFeed
import io.github.felixclements.ownwave.data.Net
import io.github.felixclements.ownwave.data.PlaybackRepository
import io.github.felixclements.ownwave.data.RecentSearches
import io.github.felixclements.ownwave.data.ResumeStore
import io.github.felixclements.ownwave.data.SettingsStore
import io.github.felixclements.ownwave.data.StationRepository
import io.github.felixclements.ownwave.data.currentNet
import io.github.felixclements.ownwave.data.currentNetwork
import io.github.felixclements.ownwave.data.forget
import io.github.felixclements.ownwave.data.personalPlaylistRequests
import io.github.felixclements.ownwave.data.yourMusicRequests
import io.github.felixclements.ownwave.downloads.DownloadJobs
import io.github.felixclements.ownwave.downloads.DownloadNotices
import io.github.felixclements.ownwave.downloads.DownloadRequests
import io.github.felixclements.ownwave.downloads.DownloadSearch
import io.github.felixclements.ownwave.downloads.DownloadSettings
import io.github.felixclements.ownwave.downloads.DownloadSwitches
import io.github.felixclements.ownwave.downloads.Downloads
import io.github.felixclements.ownwave.downloads.ListRefresh
import io.github.felixclements.ownwave.downloads.ListRequests
import io.github.felixclements.ownwave.downloads.ListServer
import io.github.felixclements.ownwave.downloads.OutboxKnows
import io.github.felixclements.ownwave.downloads.SavedCovers
import io.github.felixclements.ownwave.downloads.chosenOf
import io.github.felixclements.ownwave.outbox.Answered
import io.github.felixclements.ownwave.outbox.ChosenAnswers
import io.github.felixclements.ownwave.outbox.JobWaker
import io.github.felixclements.ownwave.outbox.Outbox
import io.github.felixclements.ownwave.outbox.OutboxFile
import io.github.felixclements.ownwave.outbox.Report
import io.github.felixclements.ownwave.outbox.owner
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.reach.LocalNetwork
import io.github.felixclements.ownwave.reach.Probe
import io.github.felixclements.ownwave.reach.Reach
import io.github.felixclements.ownwave.reach.ReachInterceptor
import io.github.felixclements.ownwave.reach.Why
import io.github.felixclements.ownwave.reach.keepTo
import io.github.felixclements.ownwave.ui.library.YourMusic
import io.github.felixclements.ownwave.ui.playlists.PersonalPlaylists
import io.github.felixclements.ownwave.ui.playlists.PersonalPlaylistsOfUser
import java.io.File
import java.io.InterruptedIOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cache
import okhttp3.OkHttpClient

private val Context.sessionDataStore by preferencesDataStore(name = "session")
private val Context.settingsDataStore by preferencesDataStore(name = "settings")
private val Context.resumeDataStore by preferencesDataStore(name = "resume")
private val Context.queueDataStore by preferencesDataStore(name = "queue")
private val Context.searchesDataStore by preferencesDataStore(
    name = "searches",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** The app's long-lived objects, built once in [OwnWaveApp]. */
class AppContainer(context: Context) {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val settingsStore = SettingsStore(context.settingsDataStore, appScope)
    val resumeStore = ResumeStore(context.resumeDataStore, context.queueDataStore)
    val recentSearches = RecentSearches(context.searchesDataStore) { sessionStore.current?.userId }

    /** OkHttp keeps every answer here, the user's playlists too. */
    private val answers = Cache(File(context.cacheDir, "http"), 50L * 1024 * 1024)

    /** What was played, queued, searched and shown belongs to the user who did, so it goes with the session. */
    val sessionStore: SessionStore = SessionStore(context.sessionDataStore, TokenCipher(), appScope) {
        resumeStore.clear()
        recentSearches.clear()
        answers.forget()
        SingletonImageLoader.get(context).forget()
    }

    private val chosenAnswers = ChosenAnswers(session = { sessionStore.current }) { session ->
        // On a thread of OkHttp, for the moment that the file takes after the app was started.
        try {
            runBlocking { outbox.loaded() }
        } catch (_: InterruptedException) {
            throw InterruptedIOException()
        }
        outbox.choicesOf(session)
    }

    private val currentNetwork = context.currentNetwork()

    private val localNetwork = LocalNetwork.of(context, appScope)

    /** Whether the server can be asked. Everything that asks it goes by this. */
    val reach = Reach(
        appScope,
        currentNetwork,
        settingsStore.onlyDownloads,
        sessionStore.isExpired,
        isKept = { sessionStore.current?.let { localNetwork.keepsFrom(it.server) } == true },
        probe = Probe { sessionStore.current?.server },
    )

    /**
     * Shared by Retrofit, Coil, ExoPlayer and the artwork provider.
     * Redirects are not followed: a redirect means a login gate, not OwnWave.
     */
    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .cache(answers)
        .addInterceptor(SavedCovers(session = { sessionStore.current }) { downloads.coverOf(it) })
        .addInterceptor(ReachInterceptor(reach) { sessionStore.current?.server })
        // Outside of the cache, so it sees every answer.
        .addInterceptor(chosenAnswers)
        .addInterceptor(AuthInterceptor(session = { sessionStore.current }, isExpired = { sessionStore.isExpired.value }, onUnauthorized = sessionStore::expire))
        .build()

    val apiFactory = ApiFactory(httpClient)
    private val apis = apiFactory

    val accountRepository = AccountRepository(apis, allowHttp = BuildConfig.DEBUG) { localNetwork.keepsFrom(it) && !Probe { it }() }
    val deviceRepository = DeviceRepository(apis)
    val stationRepository = StationRepository(apis)
    val playbackRepository = PlaybackRepository(apis)

    private val homeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** What Home shows, and the daily stations for Android Auto and voice. */
    val home = OfUser(sessionStore.state, homeScope, { session, scope ->
        HomeFeed(scope, canAsk = { reach.current == null }, { stationRepository.home(session) }, { stationRepository.olderHome(session) })
    }, HomeFeed::end)

    /** The likes, bans and hides that the server took or refused, for what shows them. */
    val answered = MutableSharedFlow<Answered>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * What the user did, until the server has it. It outlives a session that the server ended: the same
     * user can sign in again. Not in a backup, like everything of the app.
     */
    val outbox: Outbox = Outbox(
        OutboxFile(File(context.noBackupFilesDir, "outbox")),
        appScope,
        disk = Dispatchers.IO.limitedParallelism(1),
        sessions = sessionStore.state,
        sender = playbackRepository,
        network = currentNetwork,
        waker = JobWaker(context),
    ) {
        chosenAnswers.answered(it)
        val switch = it.report as? Report.Switch
        // The server refused it: the song is as it was before.
        if (switch?.what == Report.What.BAN && !it.accepted) downloads.setBanned(it.owner, switch.trackId, !switch.on)
        if (it.report is Report.Switch) answered.tryEmit(it)
        // Home goes by what the user played, likes and banned.
        if (it.accepted && (it.report is Report.Play || switch?.what == Report.What.LIKE || switch?.what == Report.What.BAN)) {
            homeScope.launch { sessionStore.current?.takeIf { s -> s.owner == it.owner }?.let { s -> home.of(s).changed() } }
        }
    }

    init {
        appScope.launch(Dispatchers.IO) { httpClient.connectionPool.keepTo(currentNetwork) }
        appScope.launch {
            var before: Why? = null
            reach.why.collect {
                // What waited out a long pause of its own need not any more.
                if (before?.isNoAnswer == true && it == null) {
                    outbox.hurry()
                    downloads.hurry()
                }
                before = it
            }
        }
    }

    /** What the phone is connected to. Null: nothing. */
    val network: StateFlow<Net?> = context.currentNet()

    /** Reads what the downloaded stations and lists have. */
    val lists: ListServer = ListRequests(apis)

    /** The songs on the phone. They outlive a session that the server ended, as the outbox does. */
    val downloads: Downloads = Downloads(
        File(context.noBackupFilesDir, "downloads"),
        appScope,
        disk = Dispatchers.IO.limitedParallelism(1),
        io = Dispatchers.IO,
        sessions = sessionStore.state,
        settings = settingsStore.downloads,
        network = network,
        server = DownloadRequests(httpClient, apis),
        outbox = object : OutboxKnows {
            override val changes get() = outbox.choices
            override suspend fun chosenOf(session: Session) = outbox.chosenOf(session)
            override fun hasDownloads(server: String) = outbox.hasDownloads(server)
            override fun learned(session: Session, answer: Answer) = outbox.learned(session, answer)

            override suspend fun bansOf(session: Session): Map<String, Boolean> {
                outbox.loaded()
                return outbox.choicesOf(session).bans
            }
        },
        waker = DownloadJobs(context),
        tell = { DownloadNotices(context).tell(it) },
        refresh = ListRefresh(lists),
        resumes = { setOfNotNull(resumeStore.load()?.song()?.id) },
    )

    val downloadSearch = DownloadSearch(downloads.state)

    /** The download switches of the pages. */
    val downloadSwitches = OfUser(sessionStore.state, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), { session, scope ->
        DownloadSwitches(session, scope, downloads, lists, { (settingsStore.downloads.value ?: DownloadSettings()).quality }) { outbox.chosenOf(session) }
    }, DownloadSwitches::end)

    /** What the user does with their own playlists outlives the screens, and ends with the session. */
    val personalPlaylists = PersonalPlaylistsOfUser(sessionStore.state, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)) { session, scope ->
        PersonalPlaylists(apis.forServer(session.server).personalPlaylistRequests(), scope) { id, now ->
            // A deleted one goes when the server says twice that it is gone.
            downloads.touch(session.owner, Source.personalPlaylist(id, now?.name.orEmpty()), now?.version)
            downloads.touchStationOf(session.owner, id, now?.updatedAt?.toInstant()?.toEpochMilli())
        }
    }

    /** The releases they saved and the artists they follow, for the pages and for Android Auto. */
    val yourMusic = OfUser(sessionStore.state, CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), { session, scope ->
        YourMusic(apis.forServer(session.server).yourMusicRequests(), scope) { personalPlaylists.of(session).say(it) }
    }, YourMusic::end)

    /** The stations that the player had made from a song or an artist, with whose they are, for the pages that show stations. */
    val songStations = MutableSharedFlow<Pair<Session, Station>>(extraBufferCapacity = 8)

    /** Set by the player: its last report has to go out while the token still works. */
    var beforeSignOut: suspend () -> Unit = {}

    private val _signingOut = MutableStateFlow(false)

    /** The user is signing out: the last reports are on their way. */
    val signingOut: StateFlow<Boolean> = _signingOut.asStateFlow()

    /**
     * Removes the downloads, sends what waits and revokes the device token when the server is reachable, then forgets the
     * session. The player stops itself. In the app's scope: the screen that asks can close at any time.
     */
    fun signOut(session: Session) {
        if (!_signingOut.compareAndSet(expect = false, update = true)) return
        appScope.launch {
            try {
                beforeSignOut()
                downloads.signOut(session)
                outbox.signOut(session)
                withTimeoutOrNull(LOGOUT_MS) { accountRepository.logout(session) }
                sessionStore.clear(session)
            } finally {
                _signingOut.value = false
            }
        }
    }

    private companion object {
        /** A server that is away should not hold up the user. */
        const val LOGOUT_MS = 5_000L
    }
}
