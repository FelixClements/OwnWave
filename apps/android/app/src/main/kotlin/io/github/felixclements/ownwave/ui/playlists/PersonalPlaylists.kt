package io.github.felixclements.ownwave.ui.playlists

import io.github.felixclements.ownwave.api.models.PersonalPlaylist
import io.github.felixclements.ownwave.data.AddResult
import io.github.felixclements.ownwave.data.ApiException
import io.github.felixclements.ownwave.data.ChangeError
import io.github.felixclements.ownwave.data.PersonalPlaylistsRequests
import io.github.felixclements.ownwave.data.Place
import io.github.felixclements.ownwave.data.PlaylistChanges
import io.github.felixclements.ownwave.data.whyNoAnswer
import io.github.felixclements.ownwave.data.words
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.ui.common.Format.number
import io.github.felixclements.ownwave.ui.common.Format.plural
import io.github.felixclements.ownwave.ui.common.Format.quoted
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Songs to put on a playlist, and what to call them: a song or a release. */
class ToAdd(val name: String, val songs: List<Song>)

/** What came of something the user did with a playlist, and what they can do about it: "Undo". */
class PlaylistMessage(val text: String, val action: String? = null, internal val onAction: () -> Unit = {})

/**
 * What one user does with their own playlists. It outlives the screens: a change on its way goes on
 * when the user leaves the page or turns the phone, and Undo works from everywhere. It ends with the
 * session ([end]), and [scope] with it. Used from the main thread, which [scope] runs on.
 */
class PersonalPlaylists(
    private val requests: PersonalPlaylistsRequests,
    private val scope: CoroutineScope,
    /** Hears each answer about one of them. Null: it is gone. */
    private val changed: (id: String, now: PersonalPlaylist?) -> Unit = { _, _ -> },
) {
    private val changes = HashMap<String, PlaylistChanges>()
    private var ended = false

    private val _all = MutableStateFlow<List<PersonalPlaylist>?>(null)

    /** The playlists, the last used first. Null until they were read. */
    val all: StateFlow<List<PersonalPlaylist>?> = _all.asStateFlow()

    /** Counts what [tell] did, so a list that was read before it does not undo it. */
    private var told = 0

    private val _message = MutableStateFlow<PlaylistMessage?>(null)
    val message: StateFlow<PlaylistMessage?> = _message.asStateFlow()

    private val _adding = MutableStateFlow<AddingToPlaylist?>(null)

    /** The one "Add to playlist" that can be open. */
    val adding: StateFlow<AddingToPlaylist?> = _adding.asStateFlow()

    private val _renamed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** A playlist came, went or got another name: a search finds something else now. */
    val renamed: SharedFlow<Unit> = _renamed.asSharedFlow()

    /** Reads the list of playlists. Says whether that worked. */
    fun refresh(): Deferred<Boolean> = scope.async {
        repeat(3) {
            val before = told
            val list = requests.list().getOrElse { return@async false }
            if (told == before) {
                _all.value = list
                return@async true
            }
        }
        true
    }

    /** The one place that changes this playlist. */
    fun changesOf(id: String): PlaylistChanges = changes.getOrPut(id) {
        PlaylistChanges(requests.of(id), scope) { tell(id, it) }.also { if (ended) it.dispose() }
    }

    /** The list of playlists follows each answer about one of them. */
    private fun tell(id: String, now: PersonalPlaylist?) {
        told++
        changed(id, now)
        val before = _all.value
        _all.update { list ->
            val others = list?.filter { it.id != id }
            if (now == null) others else others?.plus(now)?.sortedByDescending { it.lastUsedAt }
        }
        if (before != null && before.find { it.id == id }?.name != now?.name) _renamed.tryEmit(Unit)
    }

    /** Fails with a [ChangeError], as all below. */
    fun create(name: String): Deferred<PersonalPlaylist> = scope.async {
        val made = requests.create(name).getOrElse {
            refresh() // when only the answer was lost, it is there
            throw ChangeError(if ((it as? ApiException)?.code == null) it.whyNoAnswer() else it.message.orEmpty(), again = false)
        }
        made.also { tell(it.id, it) }
    }

    fun rename(id: String, name: String): Deferred<Unit> = changesOf(id).rename(name)

    fun delete(id: String): Deferred<Unit> {
        val name = nameOf(id)
        return changesOf(id).delete().also { scope.launch { if (runCatching { it.await() }.isSuccess) say("Deleted ${quoted(name)}") } }
    }

    fun move(id: String, song: Song, place: Place): Deferred<Unit> =
        changesOf(id).move(song.row, place).also { sayIfRefused("Not moved", it) }

    /** Takes a song off a playlist, with Undo. */
    fun remove(id: String, song: Song) {
        val list = changesOf(id)
        val from = quoted(nameOf(id))
        val removal = list.remove(listOf(song.row))
        sayIfRefused("Not removed", removal)
        scope.launch {
            val runs = runCatching { removal.await() }.getOrNull()?.toMutableList()
            if (runs.isNullOrEmpty()) return@launch // another device was first
            offerUndo("Removed ${quoted(song.title)} from $from") {
                // What is back stays back when a later one fails.
                while (runs.isNotEmpty()) {
                    val run = runs.first()
                    val back = list.add(run.trackIds.map { song.copy(id = it) }, run.place, again = true).await()
                    if (back.missing.isNotEmpty()) throw ChangeError("${quoted(song.title)} is not in the library any more", again = false)
                    runs.removeAt(0)
                }
                "${quoted(song.title)} is on $from again"
            }
        }
    }

    /** Asks which playlist, and adds them. */
    fun addToPlaylist(what: ToAdd) {
        if (ended || what.songs.isEmpty()) return
        _adding.value = AddingToPlaylist(what, this, scope)
    }

    internal fun close(dialog: AddingToPlaylist) {
        _adding.compareAndSet(dialog, null)
    }

    /** "Added 9 songs to “Mix”. 3 were on it already", with Undo. */
    internal fun sayAdded(playlist: PersonalPlaylist, what: ToAdd, result: AddResult) {
        val name = quoted(playlist.name)
        val added = plural(result.added.size, "song")
        val single = what.songs.size == 1
        fun were(n: Int, what: String) = if (n == 0) null else "${number(n)} ${if (n == 1) "was" else "were"} $what"
        val text = listOfNotNull(
            if (single) "Added to $name" else "Added $added to $name",
            were(result.alreadyThere.size, "on it already"),
            were(result.missing.size, "not in the library any more"),
            result.stopped?.let { "The rest was not added: ${it.message}" },
        )
        offerUndo(text.joinToString(". ")) {
            changesOf(playlist.id).remove(result.added).await()
            if (single) "Removed from $name again" else "Removed $added from $name again"
        }
    }

    /**
     * Says what happened, with Undo. It works from any page, once. When it fails and trying again may
     * help, the message offers that.
     */
    private fun offerUndo(text: String, action: String = "Undo", undo: suspend () -> String) {
        say(
            text,
            action,
        ) {
            scope.launch {
                try {
                    say(undo())
                } catch (e: ChangeError) {
                    val failed = "Not undone: ${e.message}"
                    if (e.again) offerUndo(failed, "Try again", undo) else say(failed)
                }
            }
        }
    }

    /** For a change nobody waits for any more, as when its window was closed. */
    fun sayIfRefused(what: String, change: Deferred<*>) {
        scope.launch {
            try {
                change.await()
            } catch (e: ChangeError) {
                say("$what: ${e.message}")
            }
        }
    }

    internal fun say(text: String, action: String? = null, onAction: () -> Unit = {}) {
        if (!ended) _message.value = PlaylistMessage(text, action, onAction)
    }

    /** Does what [message] offers, once. */
    fun act(message: PlaylistMessage) {
        if (_message.compareAndSet(message, null)) message.onAction()
    }

    /** It was there long enough. */
    fun dismiss(message: PlaylistMessage) {
        _message.compareAndSet(message, null)
    }

    /** The user is gone: nothing more is sent, nobody hears of what was, and nothing is kept. */
    fun end() {
        ended = true
        changes.values.forEach { it.dispose() }
        scope.cancel()
        _message.value = null
        _adding.value = null
        _all.value = null
    }

    private fun nameOf(id: String) =
        changes[id]?.view?.value?.playlist?.name ?: _all.value?.find { it.id == id }?.name.orEmpty()
}

/** Those whose name has this text, however it is written. */
fun List<PersonalPlaylist>.named(text: String): List<PersonalPlaylist> {
    val typed = text.trim().lowercase()
    val wanted = words(text).joinToString(" ").ifEmpty { typed }
    return filter { wanted in words(it.name).joinToString(" ") || typed in it.name.lowercase() }
}

/**
 * "Add to playlist": which one, or a new one. It stays open until the server has answered, so what
 * goes wrong can be read and tried again here. Closed before that, a message says what came of it.
 */
class AddingToPlaylist(val what: ToAdd, private val playlists: PersonalPlaylists, private val scope: CoroutineScope) {
    enum class Step { CHOOSE, NAME, ASK }

    data class State(
        /** The playlists were read again, or cannot be. What was read before can have another order, and must not change under the user's finger. */
        val ready: Boolean = false,
        val naming: Boolean = false,
        /** All songs are on this one already. */
        val there: PersonalPlaylist? = null,
        /** The playlist the server is asked about, or [NEW]. */
        val busy: String? = null,
        val error: String? = null,
    ) {
        fun step(all: List<PersonalPlaylist>?): Step = when {
            there != null -> Step.ASK
            naming || (ready && all?.isEmpty() == true) -> Step.NAME
            else -> Step.CHOOSE
        }
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val isOpen get() = playlists.adding.value === this
    private val single = what.songs.size == 1

    /** "“Deep” is on “Mix” already." */
    val question: String
        get() {
            val name = quoted(state.value.there?.name.orEmpty())
            return if (single) "${quoted(what.name)} is on $name already." else "All ${plural(what.songs.size, "song")} of ${quoted(what.name)} are on $name already."
        }

    init {
        scope.launch {
            val read = playlists.refresh().await()
            _state.update { it.copy(ready = true, error = it.error ?: if (read) null else "Could not load your playlists") }
        }
    }

    /** Opens or leaves the field for the name of a new one. */
    fun name(on: Boolean) = _state.update { if (it.busy != null) it else it.copy(naming = on, error = null) }

    fun choose(playlist: PersonalPlaylist) = start(playlist.id) { add(playlist) }

    fun addAgain() {
        val playlist = state.value.there ?: return
        start(playlist.id) { add(playlist, again = true) }
    }

    fun make(name: String) = start(NEW) {
        try {
            add(playlists.create(name.trim()).await(), made = true)
        } catch (e: ChangeError) {
            failed(e.message)
        }
    }

    fun close() = playlists.close(this)

    private fun start(busy: String, block: suspend () -> Unit) {
        if (state.value.busy != null) return
        _state.update { it.copy(busy = busy, error = null) }
        scope.launch {
            block()
            _state.update { it.copy(busy = null) }
        }
    }

    private fun failed(text: String) {
        if (isOpen) _state.update { it.copy(error = text) } else playlists.say(text)
    }

    private suspend fun add(playlist: PersonalPlaylist, again: Boolean = false, made: Boolean = false) {
        try {
            val result = playlists.changesOf(playlist.id).add(what.songs, again = again).await()
            when {
                result.added.isNotEmpty() -> {
                    close()
                    playlists.sayAdded(playlist, what, result)
                }
                result.alreadyThere.isEmpty() -> failed("Not added: ${if (single) "the song is" else "these songs are"} not in the library any more")
                isOpen -> _state.update { it.copy(there = playlist) }
                else -> playlists.say("Not added: ${quoted(what.name)} is on ${quoted(playlist.name)} already")
            }
        } catch (e: ChangeError) {
            // The new playlist stays: it is the first in the list now, ready for another try.
            _state.update { it.copy(naming = false, there = null) }
            failed(if (made) "${quoted(playlist.name)} was made, but nothing was added: ${e.message}" else "Not added: ${e.message}")
        }
    }

    companion object {
        const val NEW = "new"
    }
}
