package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.downloads.Downloads.Local
import io.github.felixclements.ownwave.downloads.Kept
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/** Whether a song plays from its download. */
class FileOrStreamTest {
    private val local = Local("a", File("a.1"), Kept("a.1", 10, "v", "high", 1))
    private val gone = IOException("gone")

    private class Fake(var here: Local?, val isWhole: Boolean = true) : DownloadedFiles {
        val broken = mutableListOf<String>()
        override fun of(trackId: String) = here?.takeIf { it.trackId == trackId }
        override fun isWhole(local: Local) = isWhole
        override fun broken(local: Local) {
            broken += local.trackId
            here = null
        }
    }

    @Test fun `a downloaded song plays from its file, and another is streamed`() {
        assertSame(local, FileOrStream(Fake(local)).of("a"))
        assertNull(FileOrStream(Fake(local)).of("b"))
        assertNull(FileOrStream(Fake(local)).of(null))
    }

    @Test fun `a jump stays with what the song began with`() {
        // Downloaded while it streams: the same place in the file is another place in the song.
        val downloads = Fake(null)
        val stream = FileOrStream(downloads)
        assertNull(stream.of("a"))
        downloads.here = local
        assertNull(stream.of("a"))
        assertSame("the next time it plays from the file", local, FileOrStream(downloads).of("a"))

        val file = FileOrStream(downloads)
        file.of("a")
        downloads.here = null
        assertSame(local, file.of("a"))
    }

    @Test fun `a damaged file is told, and streamed`() {
        val downloads = Fake(local, isWhole = false)
        val choice = FileOrStream(downloads)
        assertNull(choice.of("a"))
        assertEquals(listOf("a"), downloads.broken)
        val error = choice.noStream(gone) as DownloadLost
        assertTrue(error.streamFailed)
        assertNull(choice.of("a"))
        assertEquals("told once", listOf("a"), downloads.broken)
    }

    @Test fun `a file that cannot be read any more is told, and the player tries again`() {
        val downloads = Fake(local)
        val choice = FileOrStream(downloads)
        choice.of("a")
        val error = choice.lost(local, gone) as DownloadLost
        assertEquals("a" to false, error.trackId to error.streamFailed)
        assertEquals(listOf("a"), downloads.broken)
        assertNull(FileOrStream(downloads).of("a"))
    }

    @Test fun `a song that was never downloaded fails as before`() {
        val choice = FileOrStream(Fake(null))
        choice.of("a")
        assertSame(gone, choice.noStream(gone))
    }
}
