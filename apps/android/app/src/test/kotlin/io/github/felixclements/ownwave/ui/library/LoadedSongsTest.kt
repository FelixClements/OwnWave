package io.github.felixclements.ownwave.ui.library

import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class LoadedSongsTest {
    private val server = (0..249).map { Song("t$it", "Song $it") }.toMutableList()
    private val asked = mutableListOf<Int>()
    private var online = true
    private var gate: CompletableDeferred<Unit>? = null
    private var kept: SongPage? = null

    private fun loaded(cached: SongPage? = null) = LoadedSongs(CoroutineScope(UnconfinedTestDispatcher()), cached, { kept = it }) { offset ->
        asked += offset
        val rows = server.drop(offset).take(100)
        gate?.await()
        if (online) Result.success(SongPage(rows, offset, offset + rows.size, offset + rows.size < server.size)) else Result.failure(IOException("offline"))
    }

    private val LoadedSongs.ids get() = page.songs.map { it.id }

    @Test fun `loads page after page to the end, and then no more`() {
        val songs = loaded()
        repeat(5) { songs.loadMore() }
        assertEquals(listOf(0, 100, 200), asked)
        assertEquals((0..249).map { "t$it" }, songs.ids)
        assertFalse(songs.page.more)
        assertEquals(songs.page, kept)
        assertEquals(songs.page, loaded(kept).page)
    }

    @Test fun `a row that comes again is there once`() {
        val songs = loaded()
        songs.loadMore()
        server.add(0, Song("new", "New"))
        songs.loadMore()
        assertEquals((0..198).map { "t$it" }, songs.ids)
    }

    @Test fun `a failure waits for the button`() {
        val songs = loaded()
        songs.loadMore()
        online = false
        repeat(3) { songs.loadMore() }
        assertEquals(listOf(0, 100), asked)
        assertEquals("offline", songs.error)
        online = true
        songs.retry()
        assertNull(songs.error)
        assertEquals(200, songs.page.songs.size)
    }

    @Test fun `no song is left out after a row was removed, also while a page loads`() {
        val songs = loaded()
        songs.loadMore()
        server.removeAt(3)
        songs.remove("t3")
        val slow = CompletableDeferred<Unit>().also { gate = it }
        songs.loadMore()
        server.removeAt(4)
        songs.remove("t5")
        slow.complete(Unit)
        gate = null
        songs.loadMore()
        assertEquals((0..249).filter { it != 3 && it != 5 }.map { "t$it" }, songs.ids)
    }
}
