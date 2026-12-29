package io.github.felixclements.ownwave.ui.downloads

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.felixclements.ownwave.downloads.Shelf

/**
 * Which songs are on the phone, for the rows of the lists. Each song that some row showed has a state of
 * its own, so a finished download draws one mark anew and not a list. For the main thread.
 */
class DownloadMarks(private var shelf: Shelf = Shelf()) {
    private val marks = HashMap<String, MutableState<Boolean>>()

    fun of(trackId: String): State<Boolean> = marks.getOrPut(trackId) { mutableStateOf(isHere(trackId)) }

    fun update(shelf: Shelf) {
        if (shelf.songs === this.shelf.songs) return
        this.shelf = shelf
        for ((id, mark) in marks) mark.value = isHere(id)
    }

    private fun isHere(trackId: String) = shelf.songs[trackId]?.file != null
}

val LocalDownloadMarks = staticCompositionLocalOf { DownloadMarks() }
