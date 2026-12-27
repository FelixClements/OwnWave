package io.github.felixclements.ownwave.ui.library

import androidx.compose.runtime.getValue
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

    /** Rows taken off while a page loads: it was asked for with the old place. */
    private var removed = 0

    /** After a failure only [retry] asks again, or it would never stop. */
    fun loadMore() {
        if (busy || !page.more || error != null) return
        busy = true
        removed = 0
        scope.launch {
            load(page.next)
                .onSuccess {
                    // A list that changed between two pages repeats a row.
                    val songs = (page.songs + it.songs).distinctBy { song -> song.row }
                    show(SongPage(songs, 0, it.next - removed, it.more && it.songs.isNotEmpty()))
                }
                .onFailure { error = it.message ?: "Could not load the songs." }
            busy = false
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
}
