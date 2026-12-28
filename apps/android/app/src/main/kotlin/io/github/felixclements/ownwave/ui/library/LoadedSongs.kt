package io.github.felixclements.ownwave.ui.library

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.felixclements.ownwave.playback.SongPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The rows of a list that a page has loaded so far, from its first one on. */
class LoadedSongs(
    private val scope: CoroutineScope,
    cached: SongPage?,
    private val keep: (SongPage) -> Unit = {},
    private val load: suspend (offset: Int) -> Result<SongPage>,
) {
    var page by mutableStateOf(cached ?: SongPage(emptyList(), at = 0, next = 0, more = true))
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var busy = false

    /** The end of the list came in sight while [busy] with [readAgain]. */
    private var asked = false

    /** The rows it takes to find the place where the page was left. */
    private var wanted by mutableIntStateOf(0)
    val restoring get() = page.more && page.songs.size < wanted

    /** Rows taken off while a page loads: it was asked for with the old place. */
    private var removed = 0

    /** After a failure only [retry] asks again, or it would never stop. */
    fun loadMore() {
        asked = busy
        if (busy || !page.more || error != null) return
        busy = true
        removed = 0
        scope.launch {
            load(page.next)
                .onSuccess {
                    val all = page + it
                    show(all.copy(next = all.next - removed))
                }
                .onFailure { error = it.message ?: "Could not load the songs." }
            busy = false
            if (restoring) loadMore()
        }
    }

    /** Loads page after page until [rows] of them are there. */
    fun loadTo(rows: Int) {
        wanted = rows
        if (restoring) loadMore()
    }

    /**
     * Reads what is there once more: songs were liked, banned or played on another device. The rows
     * show meanwhile, and stay when this fails. A very long list is left as it is.
     */
    fun readAgain() {
        val rows = page.next
        if (busy || rows > AGAIN || (rows == 0 && page.more)) return
        busy = true
        removed = 0
        asked = false
        scope.launch {
            var now = SongPage(emptyList(), at = 0, next = 0, more = true)
            var failed = false
            do {
                load(now.next).onSuccess { now += it }.onFailure { failed = true }
            } while (!failed && now.more && now.next < rows)
            // One from before a row was taken off could have it still.
            if (!failed && removed == 0) {
                error = null
                show(now)
            }
            busy = false
            if (asked) loadMore()
        }
    }

    fun retry() {
        error = null
        loadMore()
    }

    /** A row the user took off the list, on the server too: so what follows it moved up. */
    fun remove(row: String) {
        val songs = page.songs.filter { it.row != row }
        val gone = page.songs.size - songs.size
        removed += gone
        show(page.copy(songs = songs, next = page.next - gone))
        if (songs.isEmpty()) loadMore()
    }

    private fun show(next: SongPage) {
        page = next
        keep(next)
    }

    private operator fun SongPage.plus(more: SongPage): SongPage {
        // A list that changed between two pages repeats a row.
        val all = (songs + more.songs).distinctBy { it.row }
        return SongPage(all, 0, more.next, more.more && more.songs.isNotEmpty())
    }

    private companion object {
        /** The most rows that are read again. */
        const val AGAIN = 1000
    }
}
