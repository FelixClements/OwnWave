package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.AddToPersonalPlaylist200Response
import io.github.felixclements.ownwave.api.models.GetPersonalPlaylist200Response
import io.github.felixclements.ownwave.api.models.PersonalPlaylist
import io.github.felixclements.ownwave.api.models.PersonalPlaylistEntry
import io.github.felixclements.ownwave.api.models.RemoveFromPersonalPlaylist200Response
import io.github.felixclements.ownwave.playback.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min

/** The server takes at most this many songs in one change. */
private const val MAX_CHANGE = 1000

/** A playlist that keeps changing while it is read is started again this often. */
private const val TRIES = 3

/** Behind the entry with this id, or in front. Without either: at the end. */
data class Place(val after: String? = null, val first: Boolean = false)

/** Songs that were removed, and their old place. */
data class Run(val trackIds: List<String>, val place: Place)

class AddResult(
    /** The ids of the new entries. */
    val added: List<String>,
    val alreadyThere: List<String>,
    /** Not in the library any more. */
    val missing: List<String>,
    /** The rest was refused, after this much was added. */
    val stopped: ChangeError? = null,
)

/** Why a change did not happen, in words for the user. [again]: trying it once more may help. */
class ChangeError(override val message: String, val again: Boolean) : Exception(message)

/** What is asked of the server for one playlist. */
interface PlaylistRequests {
    suspend fun read(offset: Int, limit: Int): Result<GetPersonalPlaylist200Response>
    suspend fun add(trackIds: List<String>, place: Place, allowDuplicates: Boolean): Result<AddToPersonalPlaylist200Response>
    suspend fun remove(entryIds: List<String>): Result<RemoveFromPersonalPlaylist200Response>
    suspend fun move(entryId: String, place: Place): Result<PersonalPlaylist>
    suspend fun rename(name: String): Result<PersonalPlaylist>
    suspend fun delete(): Result<Unit>
}

/** What a page shows. The songs are those from the start as far as they are loaded, each with its entry as [Song.row]. */
class PlaylistView(
    val playlist: PersonalPlaylist? = null,
    val songs: List<Song> = emptyList(),
    val more: Boolean = false,
    /** The next page is on its way, or could not be read. */
    val reading: Boolean = false,
    val readFailed: Boolean = false,
    /** It was deleted, here or on another device. */
    val gone: Boolean = false,
    /** Why it could not be read at all. */
    val error: String? = null,
)

/** It shows on a playlist, but the server has not said yes to it, so nothing can be done with it. */
val Song.isPending: Boolean get() = row.startsWith(PENDING)

/** The ids of entries are UUIDs. */
private const val PENDING = "new "

/**
 * One personal playlist: what the server has of it, and the changes on top of that which it has not
 * answered yet. The web player has the same rules (apps/web/src/lib/playlist-changes.ts).
 *
 * Everything asked of the server takes turns, reading too. So the answer to a change is about the
 * order the user saw, a page belongs to the entries that are loaded, and a late answer never puts back
 * an older order. What shows is always what the server had last, with the waiting changes made to it.
 * One that is refused is left out, and the others stay.
 *
 * Another device can change the playlist too. Its version tells: it is compared before the first of
 * some changes, with each page, and with the one that the server had before each change. When it
 * differs, the playlist is read again before anything else is asked.
 *
 * Used from one thread. [tell] gets the playlist after each answer, or null when it is gone.
 */
class PlaylistChanges(
    private val requests: PlaylistRequests,
    private val scope: CoroutineScope,
    private val tell: (PersonalPlaylist?) -> Unit = {},
) {
    private class Loaded(
        val playlist: PersonalPlaylist,
        val songs: List<Song>,
        /** The songs are not those of this version: something happened that was not read yet. */
        val behind: Boolean = false,
    ) {
        val whole get() = songs.size >= playlist.songCount
    }

    private class Answer<T>(
        /** The playlist of each answer. */
        val playlists: List<PersonalPlaylist>,
        val result: T,
        /** How what was loaded has changed. */
        val songs: (List<Song>, whole: Boolean) -> List<Song> = { now, _ -> now },
    )

    private class Change<T>(
        /** The entry it moves. A later move of it takes the place of one that still waits. */
        val moves: String?,
        /** Doing it twice is not the same as doing it once. */
        val twice: Boolean,
        /** What shows until the server has answered. */
        var show: (Loaded) -> Loaded,
        var send: suspend () -> Answer<T>,
    ) {
        val done = CompletableDeferred<T>()
    }

    /** What the server had at its last answer. */
    private var loaded: Loaded? = null
    private val waiting = ArrayDeque<Change<*>>()
    private var sending: Change<*>? = null
    private var running = false
    private var ended = false

    /** What to read when it is its turn. */
    private var toOpen = false
    private var toCheck = false
    private var toReadOn = false
    private var readFailed = false
    private var gone = false
    private var error: String? = null

    /** The real ids of entries that were shown before the server made them. */
    private val ids = HashMap<String, String>()
    private var made = 0

    private val _view = MutableStateFlow(PlaylistView())
    val view: StateFlow<PlaylistView> = _view.asStateFlow()

    /** Reads the playlist for a page. If it was read before, asks whether it has changed. */
    fun open() {
        if (loaded != null) toCheck = true else toOpen = true
        error = null
        changed()
        run()
    }

    fun loadMore() {
        val loaded = loaded ?: return
        if (loaded.whole || toReadOn) return
        toReadOn = true
        readFailed = false
        changed()
        run()
    }

    /**
     * Adds songs. Those that are on it already are left out and reported, unless [again]. Only then it is
     * known what will be added, and shows at once.
     */
    fun add(tracks: List<Song>, place: Place = Place(), again: Boolean = false): Deferred<AddResult> {
        // Only what a song is, not where it was found.
        val songs = tracks.map { it.copy(row = "$PENDING${++made}", similar = false, round = 0, key = null) }
        return change(
            twice = again,
            show = { now -> if (again) Loaded(now.playlist.counting(songs, 1), now.songs.with(songs, real(place), now.whole) ?: now.songs) else now },
        ) {
            val to = real(place)
            val answers = mutableListOf<PersonalPlaylist>()
            val added = mutableListOf<Pair<String, String>>()
            val alreadyThere = mutableListOf<String>()
            val missing = mutableListOf<String>()
            var stopped: ChangeError? = null
            var next = to
            for (part in tracks.chunked(MAX_CHANGE)) {
                val answer = requests.add(part.map { it.id }, next, again).getOrElse {
                    if (answers.isEmpty()) throw it
                    // The part before it is on the playlist: the user has to know, and can undo it.
                    stopped = reason(it, same = null)
                    toCheck = true
                    null
                } ?: break
                answers += answer.playlist
                answer.added.mapTo(added) { it.id to it.trackId }
                alreadyThere += answer.alreadyThere
                missing += answer.missing
                answer.added.lastOrNull()?.let { next = Place(after = it.id) }
            }
            // The server leaves some out, but keeps the order.
            val asked = songs.iterator()
            val entries = added.map { (id, trackId) ->
                val song = asked.asSequence().first { it.id == trackId }
                ids[song.row] = id
                song.copy(row = id)
            }
            Answer(answers, AddResult(added.map { it.first }, alreadyThere, missing, stopped)) { now, whole -> now.with(entries, to, whole) ?: now }
        }
    }

    /** Removes entries. The answer is what [add] needs to put them back. */
    fun remove(rows: List<String>): Deferred<List<Run>> {
        val gone = rows.toSet()
        return change(
            show = { now -> now.songs.partition { it.row in gone }.let { (out, left) -> Loaded(now.playlist.counting(out, -1), left) } },
        ) {
            val answers = rows.chunked(MAX_CHANGE).map { requests.remove(it).getOrThrow() }
            Answer(
                answers.map { it.playlist },
                answers.flatMap { it.removed }.map { Run(it.trackIds, Place(it.after, it.first == true)) },
            ) { now, _ -> now.filter { it.row !in gone } }
        }
    }

    /** Moves an entry behind another one, or to the front. */
    fun move(row: String, place: Place): Deferred<Unit> {
        fun moved(songs: List<Song>): List<Song> {
            val song = songs.find { it.row == row } ?: return songs
            val to = real(place)
            if (!to.first && songs.none { it.row == to.after }) return songs
            return (songs - song).with(listOf(song), to, whole = true)!!
        }
        return change(moves = row, show = { Loaded(it.playlist, moved(it.songs)) }) {
            Answer(listOf(requests.move(row, real(place)).getOrThrow()), Unit) { now, _ -> moved(now) }
        }
    }

    fun rename(name: String): Deferred<Unit> =
        change(show = { Loaded(it.playlist.copy(name = name), it.songs) }) { Answer(listOf(requests.rename(name).getOrThrow()), Unit) }

    /** Deletes the playlist. That another device did so already is fine. */
    fun delete(): Deferred<Unit> = change(show = { it }) {
        requests.delete().onFailure { if (it.status != 404) throw it }
        isGone()
        Answer(emptyList(), Unit)
    }

    /** The user is gone: nothing more is sent, and nobody hears of what was. */
    fun dispose() {
        ended = true
        waiting.forEach { it.done.cancel() }
        waiting.clear()
        loaded = null
        _view.value = PlaylistView()
    }

    private fun real(place: Place) = place.copy(after = place.after?.let { ids[it] ?: it })

    private fun changed() {
        if (ended) return
        val last = loaded
        val now = last?.let { waiting.fold(it) { shown, change -> change.show(shown) } }
        _view.value = PlaylistView(
            playlist = now?.playlist,
            songs = now?.songs.orEmpty(),
            more = last != null && !last.whole,
            reading = toReadOn,
            readFailed = readFailed,
            gone = gone,
            error = error,
        )
    }

    private fun <T> change(moves: String? = null, twice: Boolean = false, show: (Loaded) -> Loaded, send: suspend () -> Answer<T>): Deferred<T> {
        val last = waiting.lastOrNull()
        if (moves != null && last != null && last !== sending && last.moves == moves) {
            @Suppress("UNCHECKED_CAST") // Both are moves.
            (last as Change<T>).let {
                it.show = show
                it.send = send
                changed()
                return it.done
            }
        }
        val change = Change(moves, twice, show, send)
        if (ended) return change.done.apply { cancel() }
        waiting += change
        // Another device may have changed it since the last answer.
        if (!running && loaded != null) toCheck = true
        changed()
        run()
        return change.done
    }

    /** Does one thing after the other until there is nothing left to do. */
    private fun run() {
        if (running || ended) return
        running = true
        scope.launch {
            while (!ended) {
                when {
                    toOpen -> start()
                    toCheck -> check()
                    waiting.isNotEmpty() -> send(waiting.first())
                    toReadOn -> readOn()
                    else -> break
                }
                changed()
            }
            running = false
        }
    }

    private suspend fun <T> send(change: Change<T>) {
        sending = change
        try {
            val answer = change.send()
            if (ended) return
            waiting.removeFirst()
            val playlist = answer.playlists.lastOrNull()
            val last = loaded
            if (last != null && playlist != null) {
                // Each answer has to go on from the version before it, or something else came in between.
                val before = listOf(last.playlist) + answer.playlists
                val follows = answer.playlists.withIndex().all { (i, it) -> it.previousVersion == null || it.previousVersion == before[i].version }
                val behind = last.behind || !follows
                loaded = Loaded(playlist, answer.songs(last.songs, last.whole), behind)
                if (behind) toCheck = true
            }
            if (playlist != null) tell(playlist)
            change.done.complete(answer.result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (ended) return
            val status = e.status
            val lost = status == 0 || (status >= 500 && status != 503)
            // What shows stays until it is known what the server has.
            val same = if (status == 400) null else check()
            if (ended) return
            waiting.removeFirst()
            val why = reason(e, same, change)
            change.done.completeExceptionally(why)
            // The next ones would meet the same, and were made to an order that never was.
            if (lost || status == 503 || gone) {
                waiting.forEach { it.done.completeExceptionally(why) }
                waiting.clear()
            }
        } finally {
            sending = null
        }
    }

    /** [same]: whether the server has the playlist as it was before, if that is known. */
    private fun reason(e: Throwable, same: Boolean?, change: Change<*>? = null): ChangeError {
        val status = e.status
        val text = e.message ?: "something went wrong"
        if (gone || (status == 404 && loaded == null)) {
            isGone()
            return ChangeError("this playlist no longer exists", again = false)
        }
        return when {
            status == 409 && change?.moves != null -> ChangeError("another device changed this playlist. It shows what is on it now", again = false)
            status == 404 -> ChangeError("this song is no longer on the playlist", again = false)
            status == 503 -> ChangeError(text, again = true)
            status in 1..499 -> ChangeError(text, again = false)
            same == false -> ChangeError("the server gave no answer. The playlist shows what is on it now", again = false)
            else -> ChangeError(if (status == 0) "the server cannot be reached" else text, again = same ?: (change?.twice != true))
        }
    }

    private fun isGone() {
        if (gone) return
        gone = true
        loaded = null
        toOpen = false
        toCheck = false
        toReadOn = false
        tell(null)
    }

    /** Reads the playlist again if its version is another one. Says whether it was the same, or null when that is not known. */
    private suspend fun check(): Boolean? {
        toCheck = false
        val last = loaded ?: return null
        try {
            if (last.behind) {
                read(last.songs.size)
                return null
            }
            val playlist = requests.read(0, 1).getOrThrow().playlist
            if (ended) return null
            val same = playlist.version == last.playlist.version
            if (same) loaded = Loaded(playlist, last.songs) else read(last.songs.size) // the name can be new
            return same
        } catch (e: ApiException) {
            if (e.status == 404 && !ended) isGone()
            return null // the next page or change finds out
        }
    }

    private suspend fun start() {
        toOpen = false
        try {
            read(MAX_PAGE)
        } catch (e: ApiException) {
            if (ended) return
            if (e.status == 404 || e.status == 400) isGone() else error = e.message
        }
    }

    private suspend fun readOn() {
        val last = loaded ?: return
        try {
            val page = if (last.behind) null else requests.read(last.songs.size, MAX_PAGE).getOrThrow()
            if (ended) return
            if (page == null || page.playlist.version != last.playlist.version) {
                read(last.songs.size + MAX_PAGE)
            } else {
                loaded = Loaded(page.playlist, last.songs + page.songs())
            }
        } catch (e: ApiException) {
            if (e.status == 404 && !ended) isGone()
            readFailed = true
        }
        toReadOn = false
    }

    /** Reads at least [count] songs from the start, all of one version. */
    private suspend fun read(count: Int) {
        for (tries in 1..TRIES) {
            val start = requests.read(0, MAX_PAGE).getOrThrow()
            val playlist = start.playlist
            val songs = start.songs().toMutableList()
            var same = true
            while (same && songs.size < min(count, playlist.songCount)) {
                val page = requests.read(songs.size, MAX_PAGE).getOrThrow()
                same = page.playlist.version == playlist.version && page.propertyEntries.isNotEmpty()
                if (same) songs += page.songs()
            }
            if (ended) return
            // It keeps changing: what is there belongs together, and the page asks for more.
            if (same || tries == TRIES) {
                loaded = Loaded(playlist, songs)
                gone = false
                tell(playlist)
                return
            }
        }
    }
}

/** 0 when the server gave no answer. */
private val Throwable.status: Int get() = (this as? ApiException)?.code ?: 0

/** The entries of a page, as songs. */
fun GetPersonalPlaylist200Response.songs(): List<Song> = propertyEntries.map(PersonalPlaylistEntry::toSong)

fun PersonalPlaylistEntry.toSong(): Song = track.toSong().copy(row = id)

/** The songs with others put at a place, or null when that is not in the part that is loaded. */
private fun List<Song>.with(put: List<Song>, place: Place, whole: Boolean): List<Song>? {
    val behind = if (place.first) 0 else indexOfFirst { it.row == place.after } + 1
    // Like the server: behind an entry that is gone is the end.
    val at = if (place.first || behind > 0) behind else if (whole) size else return null
    return subList(0, at) + put + subList(at, size)
}

/** The playlist with these songs more (1) or less (-1). */
private fun PersonalPlaylist.counting(songs: List<Song>, by: Int): PersonalPlaylist = copy(
    songCount = songCount + by * songs.size,
    durationSeconds = max(0.0, durationSeconds + by * songs.sumOf { it.durationMs ?: 0 } / 1000.0),
)
