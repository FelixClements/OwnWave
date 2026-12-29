package io.github.felixclements.ownwave.playback

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import io.github.felixclements.ownwave.AppContainer
import io.github.felixclements.ownwave.MainActivity
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.api.apis.PlaybackApi.FeedbackListFeedback
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.api.models.HomeItem
import io.github.felixclements.ownwave.api.models.Listen
import io.github.felixclements.ownwave.api.models.QueueTrack
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.artwork.ArtworkUris
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.auth.SessionState
import io.github.felixclements.ownwave.container
import io.github.felixclements.ownwave.data.ApiException
import io.github.felixclements.ownwave.data.QueueJson
import io.github.felixclements.ownwave.data.ResumePoint
import io.github.felixclements.ownwave.data.SavedQueue
import io.github.felixclements.ownwave.data.StationPreviews
import io.github.felixclements.ownwave.data.bannedOrLiked
import io.github.felixclements.ownwave.data.dailyOf
import io.github.felixclements.ownwave.data.madeForYou
import io.github.felixclements.ownwave.data.songPage
import io.github.felixclements.ownwave.data.source
import io.github.felixclements.ownwave.data.toSong
import io.github.felixclements.ownwave.downloads.Chosen
import io.github.felixclements.ownwave.downloads.Downloads
import io.github.felixclements.ownwave.downloads.chosenOf
import io.github.felixclements.ownwave.downloads.known
import io.github.felixclements.ownwave.downloads.lastStation
import io.github.felixclements.ownwave.outbox.Answered
import io.github.felixclements.ownwave.outbox.Report
import io.github.felixclements.ownwave.outbox.owner
import io.github.felixclements.ownwave.playback.Commands.putSource
import io.github.felixclements.ownwave.reach.NotAsked
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The one player. It serves the phone UI (through a MediaController), the notification, the lock
 * screen, Bluetooth and Android Auto.
 *
 * - A controller plays a station by setting one item with media id `station:<id>`; [Callback.onSetMediaItems]
 *   swaps it for the station's queue. A voice request ("play techno on OwnWave") plays the best search hit.
 * - Track URIs are `ownwave://track/<id>`; [StreamResolver] picks the URL and quality when each one loads.
 * - The app plays a list of songs (liked, an artist, a playlist) with [Commands.PLAY_LIST]. Only the app
 *   itself can; the notification and Bluetooth show and control it like a station.
 * - The app also queues songs, and switches shuffle and repeat ([Commands.ENQUEUE] and those after it).
 *   The others show the queue as it is then, but change none of this ([ControllerAccess]).
 * - What comes next, for a station, a list and the queued songs, is decided by [PlaybackQueue]. After a list
 *   songs can follow that sound like it, whoever started it ([SessionPlayer]).
 * - The app starts the station of a song or an artist with [Commands.START_STATION]. The song, when it plays then, plays on.
 * - A downloaded song plays from its file ([DownloadsFirst]), without a request.
 * - While the server cannot be asked (`Reach`), what comes next and what a car shows are the downloads. A
 *   song that is not on the phone gives way to the next one that is ([PlaybackQueue.onAway]).
 * - Plays are reported after 30 s ([PlayReporter]).
 * - Every song that made a sound is reported once more when it ends or is left, as a listen ([PlayReporter]).
 * - Auto browses `/api/browse` through [BrowseTree], with the user's own music in it ([CarTree]), and starts a list
 *   of that by its media id `list:…`. Covers are `content://` URIs served by the artwork provider.
 * - The last station or list, track and position are saved ([ResumePoint]) so playback can resume after the app stopped,
 *   and so are the queued songs and repeat ([SavedQueue]). When the app opens, it shows them paused.
 * - A headset can start this service with nothing to play. Android ends the app if it then shows no
 *   notification in time, so it shows one at once, and stops when nothing can be played ([onStartCommand]).
 * - Signing out stops playback and clears the queue and the resume point. When the server ends the
 *   session (a 401), the downloads go on, and so does everything once the same user signed in again.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var player: ExoPlayer
    private lateinit var sessionPlayer: SessionPlayer
    private var librarySession: MediaLibrarySession? = null

    private val queuedPlayer = QueuedPlayer()
    private val queue: PlaybackQueue = PlaybackQueue(
        queuedPlayer,
        scope,
        loadStation = { stationSongs.of(it) },
        loadPage = { source, offset, limit ->
            downloadedPage(source) ?: signedIn { s ->
                container.apiFactory.forServer(s.server).songPage(source, offset, limit) { container.yourMusic.of(s).movedRelease(it).getOrNull() }
            }.let { page -> if (page.isUnanswered()) downloadedPage(source) ?: page else page }
        },
        loadBans = { signedIn(::bans) },
        findSimilar = { like, leaveOut ->
            signedIn { s -> container.playbackRepository.similarSongs(s, like, leaveOut).map { it.map(QueueTrack::toSong) } }
        },
        isHere = { container.downloads.has(it) },
        whyNot = { container.reach.current?.text },
    )
    private val stationSongs: StationSongs = StationSongs(
        canAsk = { container.reach.current == null },
        ask = { id -> signedIn { s -> container.playbackRepository.queue(s, id).map { it.map(QueueTrack::toSong) } } },
        downloaded = { container.downloads.stationSongs(it) },
        chosen = { session?.let { s -> container.outbox.chosenOf(s) } ?: Chosen() },
        isUrgent = { queue.isStarting || !player.hasNextMediaItem() },
        untilAway = { container.reach.why.first { it != null } },
    )
    private val preloadDelay = PreloadDelay()
    private val playReporter = PlayReporter()
    private val browseTree = BrowseTree()
    private val carTexts by lazy {
        CarTexts(
            yourMusic = getString(R.string.auto_your_music),
            liked = getString(R.string.auto_liked_songs),
            playlists = getString(R.string.auto_playlists),
            releases = getString(R.string.auto_releases),
            stationsByPlaylist = getString(R.string.auto_stations_by_playlist),
            unnamed = getString(R.string.downloads_unnamed),
            stations = getString(R.string.auto_stations),
            madeForYou = getString(R.string.auto_made_for_you),
        )
    }
    private val carDownloads by lazy { CarDownloads(carTexts) }
    private val carTree by lazy {
        CarTree(
            carTexts,
            playlists = carList({ container.personalPlaylists.of(it).all.value }) { container.personalPlaylists.of(it).refresh() },
            releases = carList({ container.yourMusic.of(it).releases.now() }) { container.yourMusic.of(it).releases.refresh() },
            daily = object : CarList<HomeItem> {
                override fun now() = session?.let { container.home.of(it).daily() }
                override suspend fun read() = session?.let { container.home.of(it).ready() } ?: false
            },
            scope,
        )
    }

    /** The nodes that somebody browsed, to tell when they changed. */
    private val browsed = HashSet<String>()

    /** The last search Auto ran, so paging through its results does not search again. */
    private var lastSearch: Pair<String, List<BrowseEntry>>? = null

    /** Like state per track id, seeded from the queue and changed by the like button. */
    private val liked = mutableMapOf<String, Boolean>()

    /** The song is over and the next one is not here yet. */
    private var waitingForNext = false
    private var progressJob: Job? = null
    private var loadingJob: Job? = null

    /** Ends [lookForServer]. */
    private var lookingJob: Job? = null

    /** Looks after a song that has no sound left and cannot be loaded. */
    private var stuckJob: Job? = null

    /** The player lets the phone sleep when a list is over. The songs that follow it are only waited for while this is held. */
    private val waitLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ownwave:similar").apply { setReferenceCounted(false) }
    }

    /** The song or artist whose station is being made. */
    private var newStation: NewStation? = null

    private class NewStation(val of: String)

    /** Names this play of the current song, see [playKey]. */
    private var currentPlay: String? = null

    /** The queued songs of the last time, which come before anything that is started or queued now. */
    private lateinit var restored: Job
    private var savedQueue = SavedQueue()

    /** What this service saved last of what it played. */
    private var savedPoint: ResumePoint? = null

    /** How many streams are open. */
    private val streaming = AtomicInteger()

    /** The song whose download was lost while it was the current or the next one. */
    private var lostDownload: String? = null

    /** Songs that were tried again from their file since the last song began. */
    private val triedFile = HashSet<String>()

    private val downloadedFiles = object : DownloadedFiles {
        override fun of(trackId: String): Downloads.Local? = try {
            runBlocking { container.downloads.fileOf(trackId) }
        } catch (_: InterruptedException) {
            throw InterruptedIOException()
        }

        override fun isWhole(local: Downloads.Local) = container.downloads.isWhole(local)
        override fun broken(local: Downloads.Local) = container.downloads.broken(local)
    }

    /** Set while a headset has started this service and there is no song yet. Done when there is one, or when none will come. */
    private var headsetStart: CompletableJob? = null

    override fun onCreate() {
        super.onCreate()
        val app = container
        val http = OkHttpDataSource.Factory(app.httpClient)
        val resolver = StreamResolver(
            server = { app.sessionStore.current?.server },
            quality = { QualityPolicy.choose(isMetered(), app.settingsStore.current) },
        )
        val streams = ResolvingDataSource.Factory(http) { spec ->
            if (spec.uri.scheme != MediaIds.SCHEME) {
                spec
            } else {
                waitForTurn(MediaIds.trackIdFromUri(spec.uri.toString()))
                val url = resolver.resolve(spec.uri.toString()) ?: throw IOException("Not signed in")
                spec.withUri(url.toString().toUri())
            }
        }

        val downloadsFirst = DownloadsFirst.Factory(streams, downloadedFiles, streaming)

        player = ExoPlayer.Builder(this)
            // AAC and some MP3 files have no index: their place in time is reckoned from the bitrate.
            .setMediaSourceFactory(DefaultMediaSourceFactory(downloadsFirst, DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)).setLoadErrorHandlingPolicy(Retries { app.reach.current != null }))
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(MIN_BUFFER_MS, MAX_BUFFER_MS, START_BUFFER_MS, REBUFFER_MS)
                    .build(),
            )
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.addListener(PlayerEvents())
        sessionPlayer = SessionPlayer()

        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        librarySession = MediaLibrarySession.Builder(this, sessionPlayer, Callback())
            .setSessionActivity(openApp)
            // Covers are content:// URIs from the artwork provider; DefaultDataSource reads those (and http, through OkHttp).
            .setBitmapLoader(
                CacheBitmapLoader(
                    DataSourceBitmapLoader.Builder(this).setDataSourceFactory(DefaultDataSource.Factory(this, http)).build(),
                ),
            )
            .setMediaButtonPreferences(buttons(liked = false))
            .build()

        app.beforeSignOut = { withContext(Dispatchers.Main.immediate) { endListen(Listen.EndReason.STOPPED) } }
        scope.launch {
            app.outbox.choices.collect {
                liked += it.likes
                publishState()
            }
        }
        scope.launch { app.answered.collect(::onAnswered) }
        scope.launch {
            app.settingsStore.playOn.filterNotNull().collect {
                queue.setPlayOn(it)
                publishState()
            }
        }
        restored = scope.launch {
            queue.setPlayOn(app.settingsStore.playOn.filterNotNull().first())
            val state = app.sessionStore.state.first { it !is SessionState.Loading } as? SessionState.SignedIn ?: return@launch
            // Without the server only these can play.
            if (app.reach.current != null) app.downloads.loaded()
            app.outbox.loaded()
            app.outbox.choicesOf(state.session).bans.forEach { (id, on) -> queue.setBanned(id, on) }
            savedQueue = app.resumeStore.loadQueue()
            queue.restore(savedQueue.queued, savedQueue.repeat)
        }
        scope.launch {
            var before = app.reach.current
            app.reach.why.collect { why ->
                queue.reachChanged()
                leaveIfStuck()
                publishState()
                // A car has the downloads now, or what the server has.
                if ((why == null) != (before == null)) {
                    lastSearch = null
                    browsed.toList().forEach(::browseChanged)
                }
                before = why
            }
        }
        scope.launch {
            var last: SessionState = SessionState.Loading
            app.sessionStore.state.collect {
                // Someone can sign in before this has seen that the one before signed out. The same user goes on.
                val before = (last as? SessionState.SignedIn)?.session
                if (it is SessionState.SignedOut || (before != null && (it as? SessionState.SignedIn)?.session?.owner != before.owner)) stopAndClear(before)
                // A car that stays connected would go on showing the music of the user before.
                if (last !is SessionState.Loading && it != last) browsed.toList().forEach(::browseChanged)
                last = it
            }
        }
        scope.launch {
            app.sessionStore.state.collectLatest { state ->
                val s = (state as? SessionState.SignedIn)?.session ?: return@collectLatest
                coroutineScope {
                    tellCar(CarTree.PLAYLISTS, app.personalPlaylists.of(s).all.map { it?.map(CarTree::entry) })
                    tellCar(CarTree.RELEASES, app.yourMusic.of(s).releases.all.map { it?.map(CarTree::entry) })
                    val daily = app.home.of(s).state.map { it.fresh }.distinctUntilChanged().map { it?.let(::dailyOf)?.map(CarTree::entry) }
                    tellCar(CarTree.MADE_FOR_YOU, daily)
                    // Its folder comes and goes with the first and the last of them.
                    launch { daily.filterNotNull().collect { if (carTree.isRootOld()) listOf(MediaIds.ROOT, CarTree.YOUR_MUSIC).filter { it in browsed }.forEach(::browseChanged) } }
                }
            }
        }
    }

    /** The first list is the one that the car gets itself. */
    private fun CoroutineScope.tellCar(node: String, entries: Flow<List<BrowseEntry>?>) = launch {
        entries.filterNotNull().distinctUntilChanged().drop(1).flowOn(Dispatchers.Default).collect { if (node in browsed) browseChanged(node) }
    }

    /** Whoever has this node open asks for it again. */
    private fun browseChanged(node: String) {
        librarySession?.notifyChildrenChanged(node, Int.MAX_VALUE, null)
    }

    private fun <T> carList(now: (Session) -> List<T>?, read: (Session) -> Deferred<Boolean>) = object : CarList<T> {
        override fun now() = session?.let(now)
        // It is cancelled when the user signs out meanwhile.
        override suspend fun read() = session?.let { s -> read(s).let { it.join(); !it.isCancelled && it.await() } } ?: false
    }

    /**
     * What played last, paused and not loaded, for a page that opens: nothing is streamed until play.
     * Only into an empty player, and not when something is about to play.
     */
    private suspend fun showSaved() {
        restored.join()
        if (session == null || player.mediaItemCount > 0 || queue.isStarting) return
        val point = queue.resume { container.resumeStore.load() }
        if (point != null) player.setMediaItem(point.toMediaItem(), point.startMs) else queue.fill()
    }

    // --- Started by a headset --------------------------------------------------------------------

    /**
     * A headset's play button starts this service in the foreground. Android ends the app when no
     * notification follows within seconds, or when the service stops without one. Media3 shows one
     * only once there is a song, so an empty player shows its own first, whatever comes of the start.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == Intent.ACTION_MEDIA_BUTTON && player.mediaItemCount == 0 && headsetStart == null && showStarting()) {
            val start = Job().also { headsetStart = it }
            // Not at once when it is done: Media3 tells the player to play first, also without a song.
            scope.launch(Dispatchers.Main) {
                withTimeoutOrNull(HEADSET_START_MS) { start.join() }
                headsetStart = null
                if (player.mediaItemCount == 0) stopEmpty()
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    /** Uses the notification of Media3, which takes its place with the first song. False when Android does not allow it. */
    private fun showStarting(): Boolean {
        val channel = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, getString(DefaultMediaNotificationProvider.DEFAULT_CHANNEL_NAME_RESOURCE_ID), NotificationManager.IMPORTANCE_LOW),
        )
        val notification = NotificationCompat.Builder(this, channel)
            .setSmallIcon(androidx.media3.session.R.drawable.media3_notification_small_icon)
            .setContentTitle(getString(R.string.app_name))
            .setSilent(true)
            // It is mostly gone before it would be seen.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .build()
        return try {
            @SuppressLint("InlinedApi") // ServiceCompat leaves it out before Android 10
            val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            ServiceCompat.startForeground(this, DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID, notification, type)
            true
        } catch (e: IllegalStateException) { // ForegroundServiceStartNotAllowedException, from Android 12 on
            Log.w(TAG, "Could not start in the foreground", e)
            false
        }
    }

    private fun stopEmpty() {
        player.pause() // Media3 asked it to play all the same
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Media3 removes the notification of an empty player, and the service would be in the background while it still loads. */
    override fun onUpdateNotificationAsync(session: MediaSession, startInForegroundRequired: Boolean): ListenableFuture<Void?> =
        if (headsetStart != null && player.mediaItemCount == 0) {
            Futures.immediateFuture(null)
        } else {
            super.onUpdateNotificationAsync(session, startInForegroundRequired)
        }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = librarySession

    override fun onDestroy() {
        endListen(Listen.EndReason.STOPPED)
        container.beforeSignOut = {}
        container.reach.watch(this, false)
        container.reach.watch(BROWSER, false)
        container.downloads.playerNeedsNetwork(false)
        container.downloads.playerHas(emptySet())
        scope.cancel()
        librarySession?.run {
            player.release()
            release()
        }
        librarySession = null
        super.onDestroy()
    }

    private val session: Session? get() = container.sessionStore.current

    private fun isMetered(): Boolean =
        getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true

    private suspend fun <T> signedIn(call: suspend (Session) -> Result<T>): Result<T> =
        session?.let { call(it) } ?: Result.failure(IOException("Not signed in"))

    /** All that the phone knows of a list, for one that goes on without the server. */
    private suspend fun downloadedPage(source: Source): Result<SongPage>? {
        if (container.reach.current == null) return null
        val songs = container.downloads.loaded().known(source) ?: return null
        return Result.success(SongPage(songs, at = 0, next = songs.size, more = false, isDownload = true))
    }

    /** Whether this failed because the server cannot be asked. It waits until that is known. */
    private suspend fun Result<*>.isUnanswered(): Boolean {
        val e = exceptionOrNull() ?: return false
        return e is IOException && (e as? ApiException)?.code !in 400..499 && container.reach.verdict() != null
    }

    /**
     * Without the server nobody waits for a request that hangs: when the sound that was loaded is over,
     * the next song that is here plays. One that is here by now goes on from its file.
     */
    private fun leaveIfStuck() {
        stuckJob?.cancel()
        if (!isStuck()) return
        stuckJob = scope.launch {
            delay(STUCK_MS)
            if (!isStuck()) return@launch
            if (container.downloads.has(currentTrack()?.trackId.orEmpty())) {
                player.stop()
                player.prepare()
            } else {
                queue.onAway()
            }
        }
    }

    private fun isStuck() = container.reach.current != null && player.playWhenReady && player.playbackState == Player.STATE_BUFFERING &&
        !waitingForNext && currentTrack() != null && streaming.get() > 0

    /** On the player's loading thread, which Media3 interrupts when the song is no longer needed. */
    private fun waitForTurn(trackId: String?) {
        try {
            while (true) Thread.sleep(preloadDelay.waitMs(trackId).coerceAtMost(PRELOAD_CHECK_MS).takeIf { it > 0 } ?: return)
        } catch (_: InterruptedException) {
            throw InterruptedIOException()
        }
    }

    /** The ids of all songs the user banned, also those that the server does not know yet. */
    private suspend fun bans(session: Session): Result<Set<String>> {
        val ids = container.outbox.choicesOf(session).bans.filterValues { it }.keys.toMutableSet()
        var offset = 0
        while (true) {
            val (songs, total) = container.apiFactory.forServer(session.server).bannedOrLiked(FeedbackListFeedback.BAN, offset)
                .getOrElse { return Result.failure(it) }
            songs.mapTo(ids) { it.id }
            offset += songs.size
            if (songs.isEmpty() || offset >= (total ?: 0)) return Result.success(ids)
        }
    }

    /** What was saved goes with the session of [user], see [AppContainer]. */
    private fun stopAndClear(user: Session?) {
        restored.cancel()
        savedQueue = SavedQueue()
        savedPoint = null
        // The server can have ended the session, and the same user signs in again.
        endListen(Listen.EndReason.STOPPED, user)
        queue.clear() // first, so stopping does not save a resume point
        player.stop()
        player.clearMediaItems()
        liked.clear()
        browseTree.clear()
        carTree.clear()
        lastSearch = null
    }

    /** Saves where playback is, and the queued songs when they changed. */
    private fun saveResumePoint() {
        val of = session ?: return
        if (!restored.isCompleted) return
        // When the last queued song is over and there was nothing else, that song stays saved, from its
        // start. With nothing saved, Android would end the app when a headset asks it to play.
        val over = player.mediaItemCount == 0 && !queue.isStarting
        val point = resumePoint() ?: savedPoint?.takeIf { over }?.copy(positionMs = 0)
        savedPoint = point?.takeUnless { over }
        val queued = SavedQueue(
            queue.queued.map { it.copy(song = it.song.withLike()) },
            queue.repeat,
            // Not known before what was saved plays or shows.
            if (over) savedQueue.similar else queue.similarSongs?.let { it.copy(songs = it.songs.map { song -> song.withLike() }) },
        )
        val changed = queued != savedQueue
        savedQueue = queued
        if (point == null && !changed) return
        scope.launch {
            // In this order: a song that is saved as playing is left out of the queue when that is read.
            if (point != null) container.resumeStore.save(point)
            if (changed && session?.owner == of.owner) container.resumeStore.saveQueue(queued)
        }
    }

    private fun Song.withLike() = copy(liked = isLiked(id) ?: liked)

    /** Null when it is not known. */
    private fun isLiked(trackId: String): Boolean? = container.outbox.choices.value.liked(trackId) ?: liked[trackId]

    private fun resumePoint(): ResumePoint? {
        val source = queue.source
        val item = player.currentMediaItem ?: return null
        val track = MediaIds.parseTrack(item.mediaId) ?: return null
        val queued = queue.playing
        if (source == null && queued == null) return null
        val list = when {
            source == null || source.isStation -> null
            queued != null -> queue.listPoint()
            track.isSimilar -> if (queue.isChanging) return null else null
            else -> track.row?.let(queue::listPoint) ?: return null
        }
        val meta = item.mediaMetadata
        val point = ResumePoint(
            // A song can play on in the station that was made of it. It is of another list or station then.
            stationId = source?.takeIf { it.isStation }?.let { if (queued == null && queue.isChanging) track.stationId ?: it.id else it.id },
            trackId = track.trackId,
            title = meta.title?.toString(),
            artist = meta.artist?.toString(),
            album = meta.albumTitle?.toString(),
            durationMs = meta.durationMs,
            positionMs = player.currentPosition.coerceAtLeast(0),
            artists = ItemExtras.artists(meta.extras),
            similar = ItemExtras.similar(meta.extras),
            releaseId = ItemExtras.releaseId(meta.extras),
            list = list,
            key = queued?.key,
            from = queued?.from,
            liked = (queued != null || track.isSimilar) && isLiked(track.trackId) == true,
        )
        return queue.withSimilar(point)
    }

    /** The saved track as a queue item, shown (and played first) when playback resumes. */
    private fun ResumePoint.toMediaItem(): MediaItem = song().toMediaItem(playedFrom)

    // --- The queue's player ----------------------------------------------------------------------

    private inner class QueuedPlayer : QueuePlayer {
        override val size get() = player.mediaItemCount
        override val index get() = player.currentMediaItemIndex
        override val wantsToPlay get() = player.playWhenReady
        override val ended get() = player.playbackState == Player.STATE_ENDED

        override fun trackAt(index: Int) =
            if (index in 0 until size) MediaIds.parseTrack(player.getMediaItemAt(index).mediaId) else null

        override fun set(songs: List<Song>, source: Source, index: Int) {
            player.setMediaItems(songs.map { it.toMediaItem(source) }, index, 0)
            player.prepare()
        }

        override fun add(at: Int, songs: List<Song>, source: Source) = player.addMediaItems(at, songs.map { it.toMediaItem(source) })
        override fun remove(index: Int) = player.removeMediaItem(index)
        override fun remove(from: Int, to: Int) = player.removeMediaItems(from, to)
        override fun move(from: Int, to: Int) = player.moveMediaItem(from, to)

        override fun repeatOne(on: Boolean) {
            player.repeatMode = if (on) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        }

        /** Every change can make another song the next one, which the player asks for at once. */
        override fun changed() = preloadDelay.current(currentTrack()?.trackId)

        override fun goTo(index: Int) {
            player.seekTo(index, 0)
            // What is only shown stays that way: nothing is streamed before the user wants to hear it.
            if (player.playWhenReady || player.playbackState != Player.STATE_IDLE) player.prepare()
        }

        override fun play() {
            // What was only shown, or had stopped.
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        }

        override fun pause() = player.pause()
        override fun stop() = player.stop()
        override fun clear() = player.clearMediaItems()

        override fun started() {
            playReporter.reset()
            val queued = queue.queued.mapTo(HashSet()) { it.song.id }
            liked.keys.retainAll(queued)
        }

        override fun newRound() = playReporter.reset()

        override fun loaded(songs: List<Song>) {
            songs.forEach { liked.putIfAbsent(it.id, it.liked) }
            // A song that was resumed: whether it is liked was not saved.
            val current = currentTrack()?.trackId
            if (songs.any { it.id == current }) publishState()
        }

        override fun endListen(reason: Listen.EndReason) {
            this@PlaybackService.endListen(reason)
        }

        override fun waiting() {
            waitingForNext = true
            // The player may still make a sound of the end of this song: that is not a listen.
            playReporter.song(null, null)
            if (queue.waitsForSimilar) waitLock.acquire(WAIT_LOCK_MS)
            sessionPlayer.refresh()
        }

        /** Similar songs came, or there are none: they are asked for once, also when the app is ended now. */
        override fun updated() {
            publishState()
            saveResumePoint()
        }

        override fun problem(message: String) {
            librarySession?.sendError(SessionError(SessionError.ERROR_UNKNOWN, message))
            publishState() // shuffle may be off again
        }
    }

    /**
     * The player as the notification, a headset, Android Auto and the app have it. It differs only at
     * the end of a list that similar songs can follow ([PlaybackQueue.goesOn]):
     *
     * - Next is there on the last song, which has no next item yet.
     * - While the player waits for them it is loading, and not at its end or stopped. So the service stays
     *   in the foreground, and the notification and the play button stay as they were.
     */
    private inner class SessionPlayer : ForwardingSimpleBasePlayer(player) {
        fun refresh() = invalidateState()

        override fun getState(): State {
            val state = super.getState()
            val waits = queue.waitsForSimilar && player.mediaItemCount > 0
            if (!waits && (player.hasNextMediaItem() || !queue.goesOn)) return state
            return state.buildUpon().apply {
                if (waits) setPlaybackState(Player.STATE_BUFFERING).setPlayerError(null)
                setAvailableCommands(state.availableCommands.buildUpon().addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM).build())
            }.build()
        }

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
            val next = seekCommand == Player.COMMAND_SEEK_TO_NEXT || seekCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
            if (mediaItemIndex != C.INDEX_UNSET || !next) return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
            queue.onNext()
            return Futures.immediateVoidFuture()
        }
    }

    private fun Song.toMediaItem(source: Source): MediaItem =
        MediaItem.Builder()
            .setMediaId(MediaIds.track(this, source))
            .setUri(MediaIds.trackUri(id))
            .setMediaMetadata(trackMetadata(title, artist, album, durationMs, ArtworkUris.track(id), artists, similar, liked, releaseId, source.takeIf { key != null || it.isSimilar }))
            .build()

    private fun trackMetadata(
        title: String?,
        artist: String?,
        album: String?,
        durationMs: Long?,
        artwork: String?,
        artists: List<CreditedArtist>?,
        similar: Boolean,
        liked: Boolean,
        releaseId: String?,
        from: Source?,
    ) =
        MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setAlbumTitle(album)
            .setArtworkUri(artwork?.toUri())
            .setDurationMs(durationMs)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .setExtras(ItemExtras.of(artists, similar, liked, releaseId, from))
            .build()

    private fun BrowseEntry.toMediaItem(): MediaItem =
        MediaItem.Builder()
            .setMediaId(mediaId)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setSubtitle(subtitle)
                    .setArtworkUri(artworkUri?.toUri())
                    .setIsBrowsable(browsable)
                    .setIsPlayable(playable)
                    .setMediaType(
                        when {
                            browsable -> MediaMetadata.MEDIA_TYPE_FOLDER_MIXED
                            MediaIds.parseStation(mediaId) != null -> MediaMetadata.MEDIA_TYPE_RADIO_STATION
                            MediaIds.parseList(mediaId)?.type == Source.RELEASE -> MediaMetadata.MEDIA_TYPE_ALBUM
                            else -> MediaMetadata.MEDIA_TYPE_PLAYLIST
                        },
                    )
                    .build(),
            )
            .build()

    // --- Like, ban, plays ------------------------------------------------------------------------

    private fun currentTrack(): MediaIds.TrackRef? =
        player.currentMediaItem?.mediaId?.let(MediaIds::parseTrack)

    private fun toggleLike() {
        val track = currentTrack() ?: return
        val s = session ?: return
        val now = isLiked(track.trackId) != true
        liked[track.trackId] = now
        container.outbox.add(s, Report.Switch(Report.What.LIKE, track.trackId, now))
        publishState()
    }

    /** Skips the current track at once. */
    private fun ban() {
        val track = currentTrack() ?: return
        val s = session ?: return
        container.outbox.add(s, Report.Switch(Report.What.BAN, track.trackId, on = true))
        queue.ban(track.trackId)
    }

    /** Takes the current track off its station and skips it at once. */
    private fun hide() {
        val track = currentTrack() ?: return
        val stationId = track.stationId ?: return
        val s = session ?: return
        container.outbox.add(s, Report.Switch(Report.What.HIDE, track.trackId, on = true, stationId))
        hidden(s, track.trackId, stationId)
    }

    /** A queue that was on its way when the user hid the song still has it, until the server knows. */
    private fun hidden(session: Session, trackId: String, stationId: String?) =
        queue.hide(trackId, stationId) { container.outbox.arrived(session, Report.Switch(Report.What.HIDE, trackId, on = true, stationId)) }

    /** What the server has now. What the user changed since goes over it, see [isLiked]. */
    private fun onAnswered(answer: Answered) {
        val switch = answer.report as? Report.Switch ?: return
        if (answer.owner != session?.owner) return
        val on = switch.on == answer.accepted
        when (switch.what) {
            Report.What.LIKE -> liked[switch.trackId] = on
            // One that was taken went out of the queue when the user did it.
            Report.What.BAN -> if (!answer.accepted) queue.setBanned(switch.trackId, container.outbox.choices.value.banned(switch.trackId) ?: on)
            Report.What.HIDE -> return
        }
        publishState()
    }

    private fun publishState() {
        val session = librarySession ?: return
        val trackId = currentTrack()?.trackId
        val isLiked = trackId != null && isLiked(trackId) == true
        session.setMediaButtonPreferences(buttons(isLiked))
        session.setSessionExtras(
            Bundle().apply {
                putString(Commands.EXTRA_TRACK_ID, trackId)
                putBoolean(Commands.EXTRA_LIKED, isLiked)
                putBoolean(Commands.EXTRA_SHUFFLED, queue.shuffled)
                putString(Commands.EXTRA_REPEAT, queue.repeat.name)
                putBoolean(Commands.EXTRA_OVER, queue.over)
                putString(Commands.EXTRA_SIMILAR, queue.similarName)
                putBoolean(Commands.EXTRA_NONE_SIMILAR, queue.noneSimilar)
                putBoolean(Commands.EXTRA_MORE, queue.hasMore)
                queue.away.takeIf { it.isNotEmpty() }?.let { putString(Commands.EXTRA_AWAY, QueueJson.encode(it)) }
                queue.shown?.let { putSource(it) }
            },
        )
        sessionPlayer.refresh()
    }

    private fun buttons(liked: Boolean): List<CommandButton> = listOf(
        CommandButton.Builder(if (liked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED)
            .setDisplayName(getString(if (liked) R.string.player_unlike else R.string.player_like))
            .setSessionCommand(Commands.LIKE)
            .setSlots(CommandButton.SLOT_BACK_SECONDARY)
            .build(),
        CommandButton.Builder(CommandButton.ICON_BLOCK)
            .setDisplayName(getString(R.string.player_ban))
            .setSessionCommand(Commands.BAN)
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build(),
    )

    private fun startProgressChecks() {
        progressJob?.cancel()
        progressJob = scope.launch {
            var checks = 0
            while (isActive) {
                checkPlayReported()
                queue.onProgress(playReporter.counts(player.currentPosition, durationMs()))
                // The app can be killed without a warning.
                if (++checks % SAVE_EVERY_CHECKS == 0) saveResumePoint()
                delay(PROGRESS_CHECK_MS)
            }
        }
    }

    private fun checkPlayReported() {
        val item = player.currentMediaItem ?: return
        val track = MediaIds.parseTrack(item.mediaId) ?: return
        if (!playReporter.shouldReport(currentPlay ?: return, player.currentPosition, durationMs())) return
        val s = session ?: return
        container.outbox.add(s, Report.Play(track.trackId, track.stationId))
        heard(counts = true)
    }

    /** A downloaded station remembers what had its turn, also without a connection. */
    private fun heard(counts: Boolean = false) {
        val track = currentTrack() ?: return
        container.downloads.heard((session ?: return).owner, track.stationId ?: return, track.trackId, counts)
    }

    /** These keep their file, whatever a downloaded station exchanges meanwhile. */
    private fun tellLine() = container.downloads.playerHas(
        (player.currentMediaItemIndex until player.mediaItemCount).mapNotNullTo(HashSet()) { MediaIds.parseTrack(player.getMediaItemAt(it).mediaId)?.trackId },
    )

    private fun durationMs() = player.duration.takeIf { it != C.TIME_UNSET } ?: player.currentMediaItem?.mediaMetadata?.durationMs ?: 0L

    /**
     * Reports the listen that ends here, if the song was heard. Only the first end of a listen counts,
     * so a caller that knows the reason better than the player's events calls this before it changes
     * the queue. The outbox has it from then on, so the service may be stopping.
     */
    private fun endListen(reason: Listen.EndReason, user: Session? = session): Listen? {
        val listen = playReporter.end(reason) ?: return null
        if (user != null) container.outbox.add(user, Report.Heard(listen))
        return listen
    }

    // --- Player and session callbacks ------------------------------------------------------------

    private inner class PlayerEvents : Player.Listener {
        private var wentBack = false

        /** Comes right before the transition when the player goes to another item. */
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            wentBack = newPosition.mediaItemIndex < oldPosition.mediaItemIndex
            if (reason != Player.DISCONTINUITY_REASON_SEEK) return
            queue.onSeek()
            if (newPosition.mediaItemIndex == oldPosition.mediaItemIndex) {
                if (waitingForNext) currentTrack().let { playReporter.song(it?.trackId, it?.from) }
                saveResumePoint()
            }
            waitingForNext = false
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (!timeline.isEmpty) headsetStart?.complete()
            tellLine()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val listen = endListen(endReason(reason, wentBack))
            waitingForNext = false
            lostDownload = null
            triedFile.clear()
            if (waitLock.isHeld) waitLock.release()
            val track = mediaItem?.mediaId?.let(MediaIds::parseTrack)
            currentPlay = mediaItem?.let { playKey(it.mediaId, player.currentMediaItemIndex) }
            val again = reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
            if (again) playReporter.reset()
            preloadDelay.current(track?.takeIf { it.row != null || it.key != null }?.trackId)
            playReporter.song(track?.trackId, track?.from)
            playReporter.sound(player.isPlaying) // a gapless change never stops playing
            // A file without sound would start over many times a second.
            if (again && (listen?.secondsHeard ?: 0.0) < MIN_REPEAT_S) queue.onUnplayable()
            if (player.isPlaying) heard()
            if (player.isPlaying) queue.onHeard() else queue.fill()
            tellLine()
            publishState()
            saveResumePoint()
        }

        override fun onEvents(player: Player, events: Player.Events) {
            // Only while it plays somebody wants to know when the server is back.
            container.reach.watch(this@PlaybackService, player.playWhenReady && player.mediaItemCount > 0)
        }

        /** The last item played out: there is no transition then. */
        override fun onPlaybackStateChanged(playbackState: Int) {
            leaveIfStuck()
            if (playbackState != Player.STATE_ENDED) return
            endListen(Listen.EndReason.FINISHED)
            queue.onEnded()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady || !queue.over) return
            queue.onPlay()
            publishState()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            playReporter.sound(isPlaying)
            if (isPlaying) {
                startProgressChecks()
                heard()
                queue.onHeard()
            } else {
                progressJob?.cancel()
                checkPlayReported()
                saveResumePoint()
            }
        }

        /** Downloads wait while a song that is streamed has little ahead. */
        override fun onIsLoadingChanged(isLoading: Boolean) {
            loadingJob?.cancel()
            container.downloads.playerNeedsNetwork(false)
            if (!isLoading) return
            loadingJob = scope.launch {
                while (isActive) {
                    val needs = player.playWhenReady && streaming.get() > 0 && player.totalBufferedDuration < MIN_BUFFER_MS
                    container.downloads.playerNeedsNetwork(needs)
                    delay(LOADING_CHECK_MS)
                }
            }
        }

        /**
         * A song whose download is lost goes on from the stream, at the same place. One that was streamed
         * and is here by now goes on from its file. True: the player tries again.
         */
        private fun triesAgain(error: PlaybackException): Boolean {
            val lost = error.cause as? DownloadLost
            if (lost != null) lostDownload = lost.trackId
            // Without the server only the current song counts: the next ones are all here.
            val near = listOfNotNull(currentTrack()?.trackId, player.nextMediaItemIndex.takeIf { container.reach.current == null }?.takeIf { it != C.INDEX_UNSET }?.let { MediaIds.parseTrack(player.getMediaItemAt(it).mediaId)?.trackId })
            val tries = lost?.streamFailed == false || (lost == null && error.cause is IOException && error.cause !is ParserException && near.any { it !in triedFile && container.downloads.has(it) })
            if (tries) {
                triedFile += near
                player.prepare()
            }
            return tries
        }

        /**
         * A track the server cannot serve (gone, or a file it cannot decode) is skipped, a few in a
         * row at most ([PlaybackQueue.onUnplayable]). Without the server, and after a 401, which ends the
         * session, the downloads go on. Other network errors and 429 (rate limited) are not skipped:
         * playback pauses, and the play button tries again.
         */
        override fun onPlayerError(error: PlaybackException) {
            val code = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            val skippable = (code != null && code in 400..499 && code != 401 && code != 429) ||
                error.errorCode in PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED..PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
            // Without its file and without a connection there is nothing to wait for.
            val isLost = (error.cause as? DownloadLost)?.streamFailed == true || (lostDownload != null && lostDownload == currentTrack()?.trackId)
            val isAway = container.reach.current != null && currentTrack()?.let { container.downloads.has(it.trackId) } == false
            when {
                session == null -> Unit
                triesAgain(error) -> Unit
                skippable -> queue.onUnplayable()
                isAway -> queue.onAway()
                isLost -> queue.onUnplayable(isLost = true)
                player.playWhenReady && code != 429 && error.cause is IOException -> goOnWhenKnown(code)
                player.playWhenReady -> queuedPlayer.problem(if (code == 429) "Playback stopped: too many requests. Try again in a minute." else "Playback stopped: could not load the song.")
            }
        }
    }

    /** A song could not be loaded, and it is not clear yet whether the server is there at all. */
    private fun goOnWhenKnown(code: Int?) {
        val item = player.currentMediaItem
        scope.launch {
            val why = container.reach.verdict()
            if (player.currentMediaItem != item || !player.playWhenReady || player.playbackState != Player.STATE_IDLE) return@launch
            if (why != null) queue.onAway() else if (code != 401) queuedPlayer.problem("Playback stopped: could not load the song.")
        }
    }

    /** See [ControllerAccess]: this app, its notification, car hosts and system-trusted controllers. */
    private fun isTrustedController(session: MediaSession, controller: MediaSession.ControllerInfo): Boolean =
        ControllerAccess.isTrusted(
            packageName = controller.packageName,
            ownPackage = packageName,
            systemTrusted = controller.isTrusted,
            carHost = session.isMediaNotificationController(controller) ||
                session.isAutoCompanionController(controller) ||
                session.isAutomotiveController(controller),
        )

    private fun isOwnApp(controller: MediaSession.ControllerInfo): Boolean =
        ControllerAccess.isOwnApp(controller.packageName, packageName, controller.isPackageNameVerified)

    private fun seesYourMusic(controller: MediaSession.ControllerInfo): Boolean =
        ControllerAccess.seesYourMusic(
            controller.packageName,
            packageName,
            // Media3 leaves out the check for the controls of a car before Android 13.
            nameVerified = controller.isPackageNameVerified ||
                controller.packageName in packageManager.getPackagesForUid(controller.uid).orEmpty(),
        )

    private inner class Callback : MediaLibrarySession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            if (isTrustedController(session, controller)) {
                val refused = ControllerAccess.refusedCommands(isOwnApp(controller))
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailablePlayerCommands(
                        MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon().apply { refused.forEach(::remove) }.build(),
                    )
                    .setAvailableSessionCommands(
                        MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                            .add(Commands.LIKE)
                            .add(Commands.BAN)
                            .add(Commands.HIDE)
                            .apply { if (isOwnApp(controller)) Commands.OWN_APP_ONLY.forEach(::add) }
                            .build(),
                    )
                    .build()
            }
            // Any other app: transport controls only. No library browsing, queue, like or ban.
            Log.i(TAG, "Media controller ${controller.packageName} gets transport controls only")
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(SessionCommands.Builder().build())
                .setAvailablePlayerCommands(ControllerAccess.transportPlayerCommands())
                .build()
        }

        /** The app's own page opens. Its notification is a controller of the app too, but has nothing to show then. */
        override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
            if (isOwnApp(controller) && !session.isMediaNotificationController(controller)) scope.launch { showSaved() }
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            // Media3 already drops commands a controller was not granted; check again.
            if (!isTrustedController(session, controller) || (customCommand in Commands.OWN_APP_ONLY && !isOwnApp(controller))) {
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
            }
            when (customCommand) {
                Commands.LIKE -> toggleLike()
                Commands.BAN -> ban()
                Commands.HIDE -> hide()
                Commands.PLAY_LIST -> return playList(args.getInt(Commands.ARG_TOKEN))
                Commands.START_STATION -> return startStation(args.getString(Commands.ARG_TRACK_ID), args.getString(Commands.ARG_ARTIST_ID))
                in Commands.OWN_APP_ONLY -> return scope.future {
                    restored.join()
                    if (this@PlaybackService.session != null) fromPage(customCommand, args)
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }
                else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /** What the user did on a page of the app. */
        private fun fromPage(command: SessionCommand, args: Bundle) {
            val trackId = args.getString(Commands.ARG_TRACK_ID).orEmpty()
            val key = args.getString(Commands.ARG_KEY).orEmpty()
            val on = args.getBoolean(Commands.ARG_ON)
            when (command) {
                Commands.BAN_CHANGED -> queue.setBanned(trackId, args.getBoolean(Commands.ARG_BANNED))
                Commands.HIDDEN -> this@PlaybackService.session?.let { hidden(it, trackId, args.getString(Commands.ARG_STATION_ID)) }
                Commands.LIKE_CHANGED -> liked[trackId] = on
                Commands.ENQUEUE -> QueueJson.decode(args.getString(Commands.ARG_SONG))?.let { queue.enqueue(it.song, it.from, first = on) }
                Commands.DEQUEUE -> queue.dequeue(key)
                Commands.MOVE -> queue.move(key, args.getString(Commands.ARG_BEFORE))
                Commands.CLEAR_QUEUE -> queue.clearQueued()
                Commands.SHUFFLE -> queue.shuffle(on)
                Commands.REPEAT -> Repeat.entries.find { it.name == args.getString(Commands.ARG_REPEAT) }?.let(queue::repeat)
            }
            publishState()
            saveResumePoint()
        }

        /** Not loaded: the result has the message for the page. Something else was started meanwhile: it is cancelled. */
        private fun playList(token: Int): ListenableFuture<SessionResult> = scope.future {
            restored.join()
            val start = ListStarts.take(token) ?: return@future SessionResult(SessionError.INFO_CANCELLED)
            val problem = queue.startList(start) ?: return@future SessionResult(SessionResult.RESULT_SUCCESS)
            readAgain(start.list.source.type)
            SessionResult(SessionError(SessionError.ERROR_UNKNOWN, problem))
        }

        /** Of a song, or of an artist. Pressed twice, or something else was started meanwhile: it is cancelled. */
        private fun startStation(songId: String?, artistId: String?): ListenableFuture<SessionResult> {
            val of = songId ?: artistId.orEmpty()
            if (newStation?.of == of) return Futures.immediateFuture(SessionResult(SessionError.INFO_CANCELLED))
            val start = NewStation(of).also { newStation = it }
            return scope.future {
                try {
                    restored.join()
                    val s = this@PlaybackService.session ?: return@future SessionResult(SessionError.INFO_CANCELLED)
                    var name = ""
                    val how = queue.startSongStation(songId.orEmpty()) {
                        val station = makeStation(s, songId, artistId).await().getOrThrow()
                        name = station.name
                        station.id to station.song?.id
                    }
                    publishState()
                    saveResumePoint()
                    SessionResult(
                        SessionResult.RESULT_SUCCESS,
                        Bundle().apply {
                            putString(Commands.ARG_STARTED, how.name)
                            putString(Commands.ARG_NAME, name)
                        },
                    )
                } catch (e: IOException) {
                    // The server says why a song cannot have a station.
                    val why = container.reach.current?.let { "${it.text} The station of ${if (songId != null) "a song" else "an artist"} needs your server." } ?: e.message.takeIf { (e as? ApiException)?.code in NO_STATION }
                    SessionResult(SessionError(SessionError.ERROR_UNKNOWN, why ?: "Could not start the station. Try again."))
                } finally {
                    if (newStation === start) newStation = null
                }
            }
        }

        /** In the app's scope: it is made all the same when something else is started, or the service ends. */
        private fun makeStation(s: Session, songId: String?, artistId: String?): Deferred<Result<Station>> = container.appScope.async(Dispatchers.Main) {
            val stations = container.stationRepository
            val made = if (songId != null) stations.createSongStation(s, songId) else stations.createArtistStation(s, artistId.orEmpty())
            made.onSuccess { station ->
                if (this@PlaybackService.session != s) return@onSuccess
                // Also when no page is open to hear of it.
                container.home.of(s).stationSaved(station)
                container.songStations.tryEmit(s to station)
                lastSearch = null
                browseTree.clear()
                if (STATIONS in browsed) browseChanged(STATIONS)
            }
        }

        /** A list could not be played: it may be gone, or have another id, and is still in the Library and in the car. */
        private fun readAgain(type: String) {
            val s = session ?: return
            when (type) {
                Source.RELEASE -> container.yourMusic.of(s).releases.refresh()
                Source.PERSONAL_PLAYLIST -> container.personalPlaylists.of(s).refresh()
                Source.ARTIST -> container.yourMusic.of(s).artists.refresh()
            }
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
            restored.join()
            val request = mediaItems.singleOrNull()
            val query = request?.requestMetadata?.searchQuery
            if (query != null && query.isBlank()) continueList()?.let { return@future it }
            if (!query.isNullOrBlank() && container.reach.current != null) return@future playDownload(query, seesYourMusic(controller))
            if (!query.isNullOrBlank()) {
                val daily = try {
                    dailyForVoice(query, seesYourMusic(controller))
                } catch (e: IOException) {
                    if (container.reach.current == null) throw e
                    return@future playDownload(query, seesYourMusic(controller))
                }
                if (daily != null) return@future play(daily)
            }
            request?.mediaId?.let(MediaIds::parseList)?.let { list ->
                if (!seesYourMusic(controller)) throw SecurityException("${controller.packageName} has stations only")
                return@future startList(list)
            }
            val station = request?.mediaId?.let(MediaIds::parseStation)
                ?: query?.let {
                    val found = try {
                        stationForVoice(it)
                    } catch (e: IOException) {
                        // The server went away with this request.
                        if (it.isBlank() || container.reach.current == null) throw e
                        return@future playDownload(it, seesYourMusic(controller))
                    }
                    found ?: throw IOException("No station matches \"$it\"")
                }
            if (station != null) {
                startStationNow(station)
            } else {
                queue.replaced()
                MediaSession.MediaItemsWithStartPosition(resolveTracks(mediaItems), startIndex, startPositionMs)
            }
        }

        /** Says why it cannot. Then what played before goes on. */
        private suspend fun startStationNow(id: String): MediaSession.MediaItemsWithStartPosition {
            val s = session ?: throw IOException("Not signed in")
            // Play what the station page shows; the server reshuffles on every fetch. Without the server only the downloads play.
            val shown = StationPreviews.take(s.server, id)?.map(QueueTrack::toSong)?.takeIf { container.reach.current == null }
            val source = Source.station(id)
            try {
                return MediaSession.MediaItemsWithStartPosition(queue.startStation(id, shown).map { it.toMediaItem(source) }, 0, C.TIME_UNSET)
            } catch (e: IOException) {
                val why = container.reach.current
                queuedPlayer.problem(if (why != null) "${why.text} This station is not on this phone." else e.message ?: getString(R.string.auto_load_failed))
                throw e
            }
        }

        /** What a voice request finds without the server. */
        private suspend fun playDownload(query: String, seesYourMusic: Boolean): MediaSession.MediaItemsWithStartPosition {
            val shelf = container.downloads.loaded()
            val request = DailyRequest.of(query)
            val daily = request?.let { carDownloads.named(shelf, query, seesYourMusic) ?: it.choose(carDownloads.daily(shelf))?.let { mix -> PlayedFrom(Source.STATION, mix.id) } }
            // Nothing else is "my daily mix".
            val searches = request == null || request.genre.isNotEmpty()
            val found = daily ?: if (searches) carDownloads.forVoice(shelf, container.downloadSearch.find(query), seesYourMusic) else null
            if (found == null) {
                val problem = getString(R.string.auto_nothing_found, query)
                queuedPlayer.problem(problem)
                throw IOException(problem)
            }
            return play(found)
        }

        private suspend fun play(found: PlayedFrom) = if (found.type == Source.STATION) startStationNow(found.id.orEmpty()) else startList(found)

        /** The daily station that a voice request means, or what the user gave exactly that name. Null: it is about something else. */
        private suspend fun dailyForVoice(query: String, seesYourMusic: Boolean): PlayedFrom? {
            val request = DailyRequest.of(query) ?: return null
            val s = session ?: throw IOException("Not signed in")
            named(s, query, seesYourMusic)?.let { return it }
            val home = container.home.of(s)
            if (!home.ready() && home.daily() == null) {
                // Without the server the downloads are looked through.
                val problem = getString(R.string.auto_load_failed)
                if (container.reach.verdict() == null) queuedPlayer.problem(problem)
                throw IOException(problem)
            }
            val daily = home.daily().orEmpty().map { DailyStation(it.id.orEmpty(), it.title, it.madeForYou?.type.orEmpty(), it.genre?.name) }
            request.choose(daily)?.let { return PlayedFrom(Source.STATION, it.id) }
            // There can be a station of the genre.
            if (request.genre.isNotEmpty()) return null
            val problem = getString(if (request.rediscover) R.string.auto_no_rediscover else R.string.auto_no_daily_mix)
            queuedPlayer.problem(problem)
            throw IOException(problem)
        }

        /** A station, a playlist or a saved release that the user can call by just this name. */
        private suspend fun named(s: Session, query: String, seesYourMusic: Boolean): PlayedFrom? = coroutineScope {
            suspend fun <T> soon(read: suspend () -> T): T? = withTimeoutOrNull(NAMES_MS) { read() }
            val stations = async { soon { container.stationRepository.stations(s).getOrNull() } }
            val playlists = container.personalPlaylists.of(s)
            val releases = container.yourMusic.of(s).releases
            if (seesYourMusic) listOf(async { if (playlists.all.value == null) soon { playlists.refresh().join() } }, async { if (releases.now() == null) soon { releases.refresh().join() } }).awaitAll()
            fun String.isIt() = DailyRequest.isNameOf(query, this)
            stations.await()?.find { it.madeForYou == null && it.name.isIt() }?.let { return@coroutineScope PlayedFrom(Source.STATION, it.id) }
            if (!seesYourMusic) return@coroutineScope null
            playlists.all.value?.find { it.songCount > 0 && it.name.isIt() }?.let { PlayedFrom(Source.PERSONAL_PLAYLIST, it.id) }
                ?: releases.now()?.find { it.title.isIt() }?.let { PlayedFrom(Source.RELEASE, it.id) }
        }

        /** Plays a list that a car shows from its first song, as its page in the app does. */
        private suspend fun startList(list: PlayedFrom): MediaSession.MediaItemsWithStartPosition {
            val s = session ?: throw IOException("Not signed in")
            try {
                val (songs, index) = queue.songsOf(sourceOf(s, list))
                val source = queue.source ?: throw IOException("Not signed in")
                return MediaSession.MediaItemsWithStartPosition(songs.map { it.toMediaItem(source) }, index, C.TIME_UNSET)
            } catch (e: IOException) {
                queuedPlayer.problem(
                    when {
                        e !is ApiException -> e.message.orEmpty()
                        container.reach.current != null -> getString(R.string.auto_not_here)
                        e.code == null -> getString(R.string.auto_load_failed)
                        e.code == 404 -> getString(R.string.auto_gone)
                        else -> e.message.orEmpty()
                    },
                )
                readAgain(list.type)
                throw e
            }
        }

        /** A list with its name, for "Playing from". A car can ask for one that it knows from before the app was ended. */
        private suspend fun sourceOf(s: Session, list: PlayedFrom): Source {
            val id = list.id.orEmpty()
            container.downloads.loaded().lists.values.find { it.source.type == list.type && it.source.id == list.id && it.source.name.isNotEmpty() }?.let { return it.source }
            val known = when (list.type) {
                Source.RELEASE -> container.yourMusic.of(s).releases.now()?.find { it.id == id }?.let { Source.release(id, it.title) }
                Source.PERSONAL_PLAYLIST -> container.personalPlaylists.of(s).all.value?.find { it.id == id }?.let { Source.personalPlaylist(id, it.name) }
                else -> Source.Liked
            }
            return known ?: container.apiFactory.forServer(s.server).source(list).getOrThrow()
        }

        /** "Play OwnWave" goes on with a list or a queued song, when that is what played last. */
        private suspend fun continueList(): MediaSession.MediaItemsWithStartPosition? {
            val point = container.resumeStore.load()?.takeIf { (it.list != null || it.key != null) && session != null } ?: return null
            queue.resume { point }
            return MediaSession.MediaItemsWithStartPosition(listOf(point.toMediaItem()), 0, point.startMs)
        }

        /**
         * Resumes the saved station or list at the saved track and position. Only that track is given
         * here, so it starts within the few seconds Android allows a service that was started for this,
         * and without a connection. The queue reads the rest while it plays. When the system only wants
         * to show what would resume ([isForPlayback] false), nothing is fetched at all.
         *
         * With nothing saved it plays the station that was heard last, as "play OwnWave" does.
         */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
            try {
                whatToResume(isForPlayback)
            } catch (e: Exception) {
                if (isForPlayback) headsetStart?.complete()
                throw e
            }
        }

        private suspend fun whatToResume(isForPlayback: Boolean): MediaSession.MediaItemsWithStartPosition {
            restored.join()
            val s = session ?: throw IOException("Not signed in")
            val load = suspend { container.resumeStore.load() }
            val point = if (isForPlayback) queue.resume(load) else load()
            if (point != null) return MediaSession.MediaItemsWithStartPosition(listOf(point.toMediaItem()), 0, point.startMs)
            val (id, songs) = (if (isForPlayback) queue.startLastStation(LAST_STATION_MS) { lastHeard(s) } else null)
                ?: throw UnsupportedOperationException("Nothing to resume")
            val source = Source.station(id)
            return MediaSession.MediaItemsWithStartPosition(songs.map { it.toMediaItem(source) }, 0, C.TIME_UNSET)
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(resolveTracks(mediaItems).toMutableList())

        /** The root, with hints for Auto: folders as lists, stations as a grid of covers, and search. */
        override fun onGetLibraryRoot(
            mediaSession: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            carTree.limit(browser, params?.extras?.getInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT))
            val extras = Bundle().apply {
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
                putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
                putBoolean(EXTRAS_KEY_SEARCH_SUPPORTED, true)
            }
            return Futures.immediateFuture(
                LibraryResult.ofItem(
                    MediaItem.Builder()
                        .setMediaId(MediaIds.ROOT)
                        .setMediaMetadata(MediaMetadata.Builder().setIsBrowsable(true).setIsPlayable(false).build())
                        .build(),
                    LibraryParams.Builder().setExtras(extras).build(),
                ),
            )
        }

        override fun onGetChildren(
            mediaSession: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            browsed += parentId
            val s = session ?: return@future signedOut(params)
            val server: suspend (String) -> Result<List<BrowseEntry>> = { node ->
                browseTree.children(node) { container.stationRepository.browse(s, it) }
            }
            val sees = seesYourMusic(browser)
            if (!sees && CarTree.isYourMusic(parentId)) return@future error(SessionError(SessionError.ERROR_PERMISSION_DENIED, "Stations only"), params)
            var entries = when {
                container.reach.current != null -> downloaded(parentId, sees, page, pageSize)
                sees -> carTree.children(parentId, browser, page, pageSize, server)
                else -> server(parentId).map { BrowseTree.page(it, page, pageSize) }
            }
            if (entries.isUnanswered()) entries = downloaded(parentId, sees, page, pageSize)
            when {
                // It is of a user who signed out meanwhile. The one who is there now asks again.
                session?.owner != s.owner -> signedOut(params)
                else -> entries.fold(onSuccess = { itemList(it, params) }, onFailure = { loadFailed(params) })
            }
        }

        /** Without this Media3 forgets who watches a node, and nobody hears of a change. */
        override fun onSubscribe(
            mediaSession: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            val known = BrowseTree.isNode(parentId) || (CarTree.isYourMusic(parentId) && seesYourMusic(browser))
            if (!known) return Futures.immediateFuture(error(SessionError(SessionError.ERROR_BAD_VALUE, "Unknown node"), params))
            // Browsers of the platform get the children with this, the others are told to ask for them.
            if (browser.controllerVersion != MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION) {
                mediaSession.notifyChildrenChanged(browser, parentId, Int.MAX_VALUE, params)
            }
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onSearch(
            mediaSession: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> = scope.future {
            if (session == null) return@future signedOut(params)
            lastSearch = null // a new search: stations may have been added since
            search(query, seesYourMusic(browser)).fold(
                onSuccess = {
                    mediaSession.notifySearchResultChanged(browser, query, it.size, params)
                    LibraryResult.ofVoid(params)
                },
                onFailure = { loadFailed(params) },
            )
        }

        override fun onGetSearchResult(
            mediaSession: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            if (session == null) return@future signedOut(params)
            search(query, seesYourMusic(browser)).fold(
                onSuccess = { itemList(BrowseTree.page(it, page, pageSize), params) },
                onFailure = { loadFailed(params) },
            )
        }
    }

    // --- Browse, search and voice ----------------------------------------------------------------

    /** Somebody looks at a car, or another browser: for a while it wants to know when the server is back, also when nothing plays. */
    private fun lookForServer() {
        lookingJob?.cancel()
        if (container.reach.current == null) return
        container.reach.watch(BROWSER, true)
        lookingJob = scope.launch {
            delay(CAR_LOOKS_MS)
            container.reach.watch(BROWSER, false)
        }
    }

    /** A page of what a car shows without the server. */
    private suspend fun downloaded(node: String, seesYourMusic: Boolean, page: Int, pageSize: Int): Result<List<BrowseEntry>> {
        lookForServer()
        val shelf = container.downloads.loaded()
        return Result.success(BrowseTree.page(withContext(Dispatchers.Default) { carDownloads.children(shelf, node, seesYourMusic) }, page, pageSize))
    }

    /** Station hits for [query], or the downloads without the server; the last search is reused while Auto pages through it. */
    private suspend fun search(query: String, seesYourMusic: Boolean): Result<List<BrowseEntry>> {
        val s = session ?: return Result.failure(IOException("Not signed in"))
        val here = suspend { Result.success(carDownloads.found(container.downloads.loaded(), container.downloadSearch.find(query), seesYourMusic)) }
        if (container.reach.current != null) return here()
        lastSearch?.let { (q, entries) -> if (q == query) return Result.success(entries) }
        val found = container.stationRepository.searchStations(s, query)
            .map { carTree.ofToday(BrowseTree.searchEntries(it)) }
            .onSuccess { if (session == s) lastSearch = query to it }
        return if (found.isUnanswered()) here() else found
    }

    /**
     * The station for a voice request. "Play techno on OwnWave" plays the best search hit; a bare
     * "play OwnWave" plays the last station, or else the most recently played one. When a list played
     * last, that goes on instead ([Callback.continueList]).
     */
    private suspend fun stationForVoice(query: String): String? {
        val s = session ?: throw IOException("Not signed in")
        if (query.isBlank()) {
            return container.resumeStore.load()?.stationId
                ?: lastHeard(s)
        }
        val hits = container.stationRepository.searchStations(s, query).getOrThrow()
        return BrowseTree.firstStation(hits)
    }

    /** The station that was played last, on any device. Without the server: of the downloads, on this phone. */
    private suspend fun lastHeard(session: Session): String? {
        if (container.reach.current == null) {
            val recent = container.stationRepository.recent(session)
            if (!recent.isUnanswered()) return recent.getOrNull()?.firstOrNull()?.stationId
        }
        return container.downloads.loaded().lastStation()
    }

    private fun itemList(entries: List<BrowseEntry>, params: LibraryParams?): LibraryResult<ImmutableList<MediaItem>> =
        LibraryResult.ofItemList(entries.map { it.toMediaItem() }, params)

    /** Auto shows the message on its screen. */
    private fun <V : Any> signedOut(params: LibraryParams?): LibraryResult<V> =
        error(SessionError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, getString(R.string.auto_sign_in)), params)

    private fun <V : Any> loadFailed(params: LibraryParams?): LibraryResult<V> =
        error(SessionError(SessionError.ERROR_UNKNOWN, getString(R.string.auto_load_failed)), params)

    private fun <V : Any> error(error: SessionError, params: LibraryParams?): LibraryResult<V> =
        if (params == null) LibraryResult.ofError<V>(error) else LibraryResult.ofError<V>(error, params)

    /** Items sent by a controller lose their URI; give OwnWave tracks theirs back and drop anything else. */
    private fun resolveTracks(items: List<MediaItem>): List<MediaItem> = items.mapNotNull { item ->
        val track = MediaIds.parseTrack(item.mediaId) ?: return@mapNotNull null
        item.buildUpon().setUri(MediaIds.trackUri(track.trackId)).build()
    }

    /**
     * ExoPlayer retries failed loads by default. A 4xx will not get better, and bursts of them get IPs
     * banned. While the server [isAway] nothing is sent, so a try costs nothing: it is made until the sound
     * that is loaded is over, and then the player hears of it at once.
     */
    private class Retries(private val isAway: () -> Boolean) : DefaultLoadErrorHandlingPolicy() {
        override fun getMinimumLoadableRetryCount(dataType: Int): Int = if (isAway()) 0 else super.getMinimumLoadableRetryCount(dataType)

        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            if (isAway() && generateSequence<Throwable>(loadErrorInfo.exception) { it.cause }.any { it is NotAsked }) return AWAY_RETRY_MS
            val code = (loadErrorInfo.exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            val isLost = (loadErrorInfo.exception as? DownloadLost)?.streamFailed == false
            return if (isLost || (code != null && code in 400..499)) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
        }
    }

    private companion object {
        // About 30 s to 2 min ahead: enough for tunnels in the car without fetching whole tracks on mobile data.
        const val MIN_BUFFER_MS = 30_000
        const val MAX_BUFFER_MS = 120_000
        const val START_BUFFER_MS = 2_500
        const val REBUFFER_MS = 5_000
        const val PROGRESS_CHECK_MS = 1_000L
        const val LOADING_CHECK_MS = 500L

        /** Without the server: how long a song may be without a sound, and how often it is tried while it has some. */
        const val STUCK_MS = 1_000L
        const val AWAY_RETRY_MS = 1_000L

        /** After it was asked for a folder, a car is looked at for about so long. */
        const val CAR_LOOKS_MS = 60_000L
        const val BROWSER = "browser"

        /** How long a headset waits for the last station, and after which nothing comes any more. */
        const val LAST_STATION_MS = 8_000L
        const val HEADSET_START_MS = 10_000L
        const val SAVE_EVERY_CHECKS = 10
        const val PRELOAD_CHECK_MS = 100L
        const val MIN_REPEAT_S = 0.5
        const val TAG = "PlaybackService"

        /** A voice request waits so long for the names of what the user has. */
        const val NAMES_MS = 3_000L

        /** A little longer than the queue waits for similar songs. */
        const val WAIT_LOCK_MS = 12_000L

        /** The answers that say why a song has no station. */
        val NO_STATION = setOf(400, 409)

        /** The node with all stations, see [BrowseTree]. */
        const val STATIONS = "stations"

        /** Tells Auto to show its search button (androidx.media's `BROWSER_SERVICE_EXTRAS_KEY_SEARCH_SUPPORTED`). */
        const val EXTRAS_KEY_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
    }
}
