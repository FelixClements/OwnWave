package io.github.felixclements.ownwave.ui.library

import io.github.felixclements.ownwave.api.models.FollowedArtist
import io.github.felixclements.ownwave.api.models.ReleasePage
import io.github.felixclements.ownwave.api.models.SavedRelease
import io.github.felixclements.ownwave.data.ApiException
import io.github.felixclements.ownwave.data.Change
import io.github.felixclements.ownwave.data.Switches
import io.github.felixclements.ownwave.data.YourMusicRequests
import io.github.felixclements.ownwave.data.applied
import io.github.felixclements.ownwave.data.whyNoAnswer
import io.github.felixclements.ownwave.ui.common.Format.quoted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant

/** Whether the server says that there is no such thing. */
internal val Throwable.isMissing get() = (this as? ApiException)?.code in setOf(400, 404)

private fun Throwable.why(missing: String) = when {
    isMissing -> missing
    (this as? ApiException)?.code == null -> whyNoAnswer()
    else -> message.orEmpty()
}

/**
 * The songs of a release and one of its artists, as its page had them. They tell where it is now when
 * a scan has made it again with another id.
 */
data class ReleaseTrace(val artistId: String?, val songIds: List<String>) {
    companion object {
        fun of(page: ReleasePage) =
            ReleaseTrace(page.songs.firstNotNullOfOrNull { it.artists?.firstOrNull()?.id }, page.songs.map { it.id })
    }
}

/**
 * The releases one user saved and the artists they follow, and the one place that changes that. It
 * outlives the screens: a change on its way goes on when the user leaves the page or turns the phone.
 * It ends with the session ([end]), and [scope] with it. Nothing of it is written down: when Android
 * ends the app in the middle, a request that was out is done or not, one that was still to follow is
 * not sent later, and what is true is read again. Used from the main thread, which [scope] runs on.
 */
class YourMusic(private val requests: YourMusicRequests, private val scope: CoroutineScope, say: (String) -> Unit) {
    val releases: KeptList<SavedRelease> = KeptList(
        scope,
        idOf = { it.id },
        read = { requests.releases().onSuccess(::remember) },
        send = { id, on -> save(id, on) },
        sayFailed = { item, on, e ->
            say("${if (on) "Could not save ${quoted(item.title)}" else "${quoted(item.title)} is still saved"}: ${e.why("it is not in the library any more")}")
        },
        renamed = { item, id -> item.copy(id = id) },
    )
    val artists: KeptList<FollowedArtist> = KeptList(
        scope,
        idOf = { it.id },
        read = requests::artists,
        send = requests::follow,
        sayFailed = { item, on, e ->
            say("${if (on) "Could not follow ${quoted(item.name)}" else "You still follow ${quoted(item.name)}"}: ${e.why("they are not in the library any more")}")
        },
    )

    private val traces = HashMap<String, ReleaseTrace>()

    /** When each release of a list was saved. A save keeps its date when the release gets another id. */
    private val savedAt = HashMap<String, Instant>()

    private fun remember(list: List<SavedRelease>) = list.forEach { savedAt[it.id] = it.savedAt.toInstant() }

    /** Reads the page of a release, and remembers what it takes to find it again. */
    suspend fun readRelease(id: String, read: suspend () -> Result<ReleasePage>): Result<ReleasePage> =
        releases.reading(id, { it.saved }, read).onSuccess { traces[id] = ReleaseTrace.of(it) }

    /** Saves a release or takes it off, also when it has moved since its page or list was read. */
    private suspend fun save(id: String, on: Boolean): Result<Unit> {
        val sent = requests.save(releases.idNow(id), on)
        val missing = sent.exceptionOrNull()?.isMissing == true
        val now = (if (missing) movedRelease(id).getOrNull() else null) ?: return sent
        return requests.save(now, on)
    }

    /**
     * Where a release is that is gone from its address: a scan makes it again, with another id, when
     * its files are tagged anew. Null when nothing tells. [trace]: when its page was read before
     * Android ended the app.
     */
    suspend fun movedRelease(id: String, trace: ReleaseTrace? = null): Result<String?> {
        releases.idNow(id).let { if (it != id) return Result.success(it) }
        val found = bySongs(id, traces[id] ?: trace).getOrElse { return Result.failure(it) }
            ?: byDate(id).getOrElse { return Result.failure(it) }
        if (found == null) return Result.success(null)
        releases.moved(id, found)
        if (releases.now()?.any { it.id == id } == true) releases.refresh()
        return Result.success(found)
    }

    private suspend fun bySongs(id: String, trace: ReleaseTrace?): Result<String?> {
        val artist = trace?.artistId ?: return Result.success(null)
        val files = trace.songIds.toSet()
        return requests.artist(artist).map { page ->
            page.releases.map { r -> r.id to r.songs.count { it.id in files } }
                .filter { (now, n) -> now != null && now != id && n > 0 }
                .maxByOrNull { it.second }?.first
        }.recoverCatching { if (it.isMissing) null else throw it }
    }

    private suspend fun byDate(id: String): Result<String?> {
        val date = savedAt[id] ?: return Result.success(null)
        if (!releases.refresh().await()) return Result.failure(ApiException("Could not reach the server."))
        return Result.success(releases.now()?.singleOrNull { it.id != id && it.savedAt.toInstant() == date }?.id)
    }

    /** The user is gone: nothing more is sent, nobody hears of what was, and nothing is kept. */
    fun end() {
        releases.end()
        artists.end()
        scope.cancel()
        traces.clear()
        savedAt.clear()
    }
}

/** What the user turned on of one kind, newest first, with their changes in it before the server has them. */
class KeptList<T>(
    private val scope: CoroutineScope,
    private val idOf: (T) -> String,
    private val read: suspend () -> Result<List<T>>,
    send: suspend (id: String, on: Boolean) -> Result<Unit>,
    sayFailed: (T, Boolean, Throwable) -> Unit,
    private val renamed: (T, id: String) -> T = { item, _ -> item },
) {
    private val list = MutableStateFlow<List<T>?>(null)

    /** Whether each is on that somebody asked about, as of the last answer or change. */
    private val _known = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val known: StateFlow<Map<String, Boolean>> = _known.asStateFlow()

    private val _outdated = MutableSharedFlow<String>(extraBufferCapacity = 16)

    /** The id of an item whose page may be wrong: a change was refused, or it has another id now. */
    val outdated: SharedFlow<String> = _outdated.asSharedFlow()

    /** Ids that are not used any more, with those that took their place. */
    private val newIds = HashMap<String, String>()

    /** The last change of each item that the server has done, by number. An answer from before it lacks it. */
    private val made = LinkedHashMap<String, Pair<Int, Change<T>>>()
    private var changes = 0
    private var reads = 0
    private var shown = 0
    private var ended = false

    private val switches = Switches(
        scope,
        idOf,
        send = { item, on -> send(idOf(item), on) },
        done = { item, on ->
            val old = idOf(item)
            val id = idNow(old)
            val change = Change(if (id == old) item else renamed(item, id), on)
            made[id] = ++changes to change
            list.update { it?.let { all -> applied(all.filter { i -> id == old || idOf(i) != old }, listOf(change), idOf) } }
            _known.update { it + (id to on) }
            if (id != old) _outdated.tryEmit(old)
            // For its place and its date.
            if (list.value != null) refresh()
        },
        failed = { item, on, e ->
            _outdated.tryEmit(idOf(item))
            val now = refresh()
            if ((e as? ApiException)?.code != null) {
                sayFailed(item, on, e)
            } else {
                // Without an answer it may have been done.
                scope.launch { if (!now.await() || (_known.value[idNow(idOf(item))] ?: false) != on) sayFailed(item, on, e) }
            }
        },
    )

    /** The changes that the server has not answered yet, by id. */
    val waiting: StateFlow<Map<String, Change<T>>> = switches.waiting

    /** The list; null until it was read. */
    val all: Flow<List<T>?> = combine(list, waiting, ::with)
    fun now(): List<T>? = with(list.value, waiting.value)

    private fun with(list: List<T>?, waiting: Map<String, Change<T>>) = list?.let { applied(it, waiting.values, idOf) }

    /** Whether an item is on. [was]: what its page says, for when nothing newer is known. */
    fun isOn(id: String, was: Boolean?): Boolean {
        val now = idNow(id)
        return (waiting.value[id] ?: waiting.value[now])?.on ?: _known.value[now] ?: was ?: false
    }

    fun set(item: T, on: Boolean) = switches.set(item, on)

    /** Reads the list. Says whether that worked; when it did not, what was there stays. */
    fun refresh(): Deferred<Boolean> {
        if (ended) return CompletableDeferred(false)
        val number = ++reads
        val before = changes
        return scope.async {
            val answer = read().getOrElse { return@async false }
            // A later one was faster.
            if (number < shown) return@async true
            shown = number
            val since = made.values.filter { it.first > before }.map { it.second }
            val now = applied(answer, since, idOf)
            list.value = now
            _known.update { known -> known.mapValues { false } + now.associate { idOf(it) to true } }
            true
        }
    }

    /** Reads the page of an item. It says too whether the item is on, unless it was asked before a change. */
    suspend fun <P> reading(id: String, isOn: (P) -> Boolean?, read: suspend () -> Result<P>): Result<P> {
        val before = changes
        return read().onSuccess { page ->
            val on = made[id]?.takeIf { it.first > before }?.second?.on ?: isOn(page)
            if (!ended && on != null) _known.update { it + (id to on) }
        }
    }

    /** The id that an item has by now. */
    fun idNow(id: String): String {
        var now = id
        repeat(newIds.size) { now = newIds[now] ?: return now }
        return now
    }

    internal fun moved(old: String, new: String) {
        if (idNow(new) != old) newIds[old] = new
    }

    internal fun end() {
        ended = true
        switches.end()
        list.value = null
        _known.value = emptyMap()
        newIds.clear()
        made.clear()
    }
}
