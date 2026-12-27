package io.github.felixclements.ownwave

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import io.github.felixclements.ownwave.auth.AccountRepository
import io.github.felixclements.ownwave.auth.AuthInterceptor
import io.github.felixclements.ownwave.auth.DeviceRepository
import io.github.felixclements.ownwave.auth.SessionStore
import io.github.felixclements.ownwave.auth.TokenCipher
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.data.ApiFactory
import io.github.felixclements.ownwave.data.PlaybackRepository
import io.github.felixclements.ownwave.data.RecentSearches
import io.github.felixclements.ownwave.data.ResumeStore
import io.github.felixclements.ownwave.data.SettingsStore
import io.github.felixclements.ownwave.data.StationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Cache
import okhttp3.OkHttpClient
import java.io.File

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

    /** What was played, queued and searched belongs to the user who did, so it goes with the session. */
    val sessionStore: SessionStore = SessionStore(context.sessionDataStore, TokenCipher(), appScope) {
        resumeStore.clear()
        recentSearches.clear()
    }

    /**
     * Shared by Retrofit, Coil, ExoPlayer and the artwork provider.
     * Redirects are not followed: a redirect means a login gate, not OwnWave.
     */
    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .cache(Cache(File(context.cacheDir, "http"), 50L * 1024 * 1024))
        .addInterceptor(
            AuthInterceptor(session = { sessionStore.current }) { dead ->
                appScope.launch { sessionStore.clear(dead) }
            },
        )
        .build()

    val apiFactory = ApiFactory(httpClient)
    private val apis = apiFactory

    val accountRepository = AccountRepository(apis, allowHttp = BuildConfig.DEBUG)
    val deviceRepository = DeviceRepository(apis)
    val stationRepository = StationRepository(apis)
    val playbackRepository = PlaybackRepository(apis)

    /** Set by the player: its last report has to go out while the token still works. */
    var beforeSignOut: suspend (Session) -> Unit = {}

    /**
     * Revokes the device token when the server is reachable, then forgets the session. The player stops
     * itself. In the app's scope: the screen that asks can close at any time.
     */
    fun signOut(session: Session) {
        appScope.launch {
            beforeSignOut(session)
            accountRepository.logout(session)
            sessionStore.clear(session)
        }
    }
}
