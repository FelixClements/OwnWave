package io.github.felixclements.ownwave.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.compose.LifecycleStartEffect
import io.github.felixclements.ownwave.api.models.ArtistPage
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.data.ApiException
import io.github.felixclements.ownwave.data.ApiFactory
import io.github.felixclements.ownwave.data.HomeFeed
import io.github.felixclements.ownwave.data.StationRepository
import io.github.felixclements.ownwave.reach.NotAsked
import io.github.felixclements.ownwave.ui.offline.LocalWhy
import java.net.URLEncoder
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * What every signed-in screen needs: the session, its APIs, and a small cache. Mutations call
 * [invalidate], and every query on screen refetches (like the web's react-query invalidations, only coarser).
 */
class AppData(
    val session: Session,
    val apis: ApiFactory.Apis,
    val stations: StationRepository,
    /** Hears of each station that was changed or deleted here. */
    private val stationChanged: (id: String) -> Unit = {},
    /** Tries at once whether the server is back. */
    val hurry: () -> Unit = {},
    private val home: HomeFeed? = null,
) {
    internal val version = MutableStateFlow(0)
    internal val cache = ConcurrentHashMap<String, Any>()

    fun invalidate() = version.update { it + 1 }

    /** Puts a created or changed station in the cached answers, so no page shows the old one while it refetches. */
    @Suppress("UNCHECKED_CAST")
    fun stationSaved(s: Station) {
        stationChanged(s.id)
        home?.stationSaved(s)
        cache["station:${s.id}"] = s
        cache.computeIfPresent("stations") { _, v ->
            val list = v as List<Station>
            if (list.any { it.id == s.id }) list.map { if (it.id == s.id) s else it } else list + s
        }
        s.artist?.let { a -> cache.computeIfPresent("artist:${a.id}") { _, page -> (page as ArtistPage).copy(station = s) } }
    }

    /** Takes a deleted station out of the cached answers. */
    @Suppress("UNCHECKED_CAST")
    fun stationDeleted(id: String) {
        stationChanged(id)
        home?.stationDeleted(id)
        cache.remove("station:$id")
        cache.remove("queue:$id")
        cache.computeIfPresent("stations") { _, list -> (list as List<Station>).filter { it.id != id } }
        cache.replaceAll { _, v -> if (v is ArtistPage && v.station?.id == id) v.copy(station = null) else v }
    }

    /** The user has the playlists with these [ids]: a station of another one was deleted with it. */
    fun playlistsAre(ids: Set<String>) {
        home?.playlistsAre(ids)
        val stations = cache.values.flatMap { (it as? List<*> ?: listOf(it)).filterIsInstance<Station>() }
        stations.filter { station -> station.personalPlaylist?.let { it.id !in ids } == true }.forEach { stationDeleted(it.id) }
    }

    private fun url(path: String) = session.server.newBuilder().addPathSegments(path).build().toString()

    fun stationCover(station: Station) = stationCover(station.id, station.madeForYou?.date)

    /** A daily station has another cover every [day], and Coil keeps one by its address. */
    fun stationCover(id: String, day: LocalDate? = home?.dayOf(id)) = url("api/stations/$id/cover") + day?.let { "?day=$it" }.orEmpty()
    fun trackCover(id: String) = url("api/tracks/$id/cover")

    /** With the [version] in the address, a change of the playlist gives it another cover. */
    fun personalPlaylistCover(id: String, version: String?) =
        url("api/personal-playlists/$id/cover") + version?.let { "?v=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()
    fun playlistCover(id: String) = url("api/playlists/$id/cover")
    fun artistCover(id: String) = url("api/artists/$id/cover")
    fun releaseCover(id: String) = url("api/releases/$id/cover")
}

val LocalAppData = staticCompositionLocalOf<AppData> { error("No AppData") }

class Query<T>(
    val data: T?,
    val error: String?,
    /** A fetch is running (also while showing cached data). */
    val fetching: Boolean,
    val refresh: () -> Unit,
    /** The HTTP status of [error], when the server answered. */
    val errorCode: Int? = null,
) {
    /** Nothing to show yet. */
    val loading get() = data == null && error == null && fetching
}

/**
 * Fetches [key] when first shown, after [refresh], and after any mutation. Shows the cached value
 * meanwhile. With [pollMs], fetches again after that delay for as long as it returns non-null.
 */
@Suppress("UNCHECKED_CAST")
@Composable
fun <T : Any> rememberQuery(
    key: String,
    enabled: Boolean = true,
    pollMs: (T) -> Long? = { null },
    /** Fetches again when the user comes back to the app: another device can have changed it. */
    live: Boolean = false,
    fetch: suspend AppData.() -> Result<T>,
): Query<T> {
    val app = LocalAppData.current
    val version by app.version.collectAsState()
    var data by remember(key) { mutableStateOf(app.cache[key] as T?) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var errorCode by remember(key) { mutableStateOf<Int?>(null) }
    var fetching by remember(key) { mutableStateOf(enabled) }
    /** The version and the press of "Try again" that the data is of. */
    var read by remember(key) { mutableStateOf<Pair<Int, Int>?>(null) }
    val why = LocalWhy.current.value
    var nonce by remember(key) { mutableIntStateOf(0) }
    val currentFetch by rememberUpdatedState(fetch)
    val currentPoll by rememberUpdatedState(pollMs)

    LaunchedEffect(key, version, nonce, enabled, why == null) {
        if (!enabled || why != null) {
            fetching = false
            return@LaunchedEffect
        }
        while (true) {
            // Once the server is back, only what was not read before.
            if (read != version to nonce) {
                fetching = true
                val result = app.currentFetch()
                if (result.exceptionOrNull()?.cause is NotAsked) {
                    // The server went away while it was asked. This ends here, unless it was back at once.
                    delay(1_000)
                    continue
                }
                fetching = false
                result.onSuccess {
                    app.cache[key] = it
                    data = it
                    error = null
                    errorCode = null
                    read = version to nonce
                }.onFailure {
                    error = it.message ?: "Something went wrong."
                    errorCode = (it as? ApiException)?.code
                    read = null
                }
            }
            val wait = data?.takeIf { read != null }?.let(currentPoll) ?: break
            delay(wait)
            read = null
        }
    }
    if (live) {
        var left by remember(key) { mutableStateOf(false) }
        LifecycleStartEffect(key) {
            if (left) nonce++
            onStopOrDispose { left = true }
        }
    }
    val again = {
        if (why != null) app.hurry()
        nonce++
        Unit
    }
    // Between the moment that the server is back and the first request there is nothing to say yet.
    val waits = enabled && why == null && read == null && error == null
    return Query(data, if (why != null && data == null) why.text else error, fetching || waits, again, errorCode)
}

class Mutation(
    val pending: Boolean,
    val error: String?,
    /** What the running or last call was about, e.g. a row id, to show its spinner. */
    val tag: Any?,
    private val start: (Any?, suspend AppData.() -> Result<*>, (Any?) -> Unit) -> Unit,
    val reset: () -> Unit,
) {
    /** Runs [block]; on success every query refetches, then [onSuccess] gets the result. */
    @Suppress("UNCHECKED_CAST")
    fun <R> run(tag: Any? = null, onSuccess: (R) -> Unit = {}, block: suspend AppData.() -> Result<R>) =
        start(tag, block) { onSuccess(it as R) }
}

@Composable
fun rememberMutation(invalidate: Boolean = true): Mutation {
    val app = LocalAppData.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var tag by remember { mutableStateOf<Any?>(null) }
    return Mutation(
        pending = pending,
        error = error,
        tag = tag,
        start = { t, block, onSuccess ->
            if (!pending) {
                pending = true
                error = null
                tag = t
                scope.launch {
                    val result = app.block()
                    pending = false
                    result.onSuccess {
                        if (invalidate) app.invalidate()
                        onSuccess(it)
                    }.onFailure { error = it.message ?: "Something went wrong." }
                }
            }
        },
        reset = { error = null },
    )
}
