package io.github.felixclements.ownwave.ui.downloads

import io.github.felixclements.ownwave.downloads.DownloadChange
import io.github.felixclements.ownwave.downloads.DownloadedSong
import io.github.felixclements.ownwave.downloads.Kept
import io.github.felixclements.ownwave.downloads.Shelf
import io.github.felixclements.ownwave.downloads.song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class DownloadMarksTest {
    private fun here(id: String) = DownloadedSong(song(id), Kept("$id.1", 10, "v", "high", 1))

    @Test fun `a finished download changes the mark of its song and of no other`() {
        val waits = Shelf() + DownloadChange(songs = listOf(DownloadedSong(song("a")), DownloadedSong(song("b"))))
        val marks = DownloadMarks(waits)
        val states = listOf("a", "b", "c").map(marks::of)
        assertEquals(listOf(false, false, false), states.map { it.value })
        val done = waits + DownloadChange(songs = listOf(here("a")))
        marks.update(done)
        assertEquals(listOf(true, false, false), states.map { it.value })
        assertSame("a row that comes back gets the same one", states[0], marks.of("a"))
        assertEquals("one that no row showed before", true, DownloadMarks(done).of("a").value)
        marks.update(done + DownloadChange(goneSongs = listOf("a")))
        assertEquals(false, states[0].value)
        marks.update(Shelf())
        assertEquals("another user", listOf(false, false, false), states.map { it.value })
    }
}
