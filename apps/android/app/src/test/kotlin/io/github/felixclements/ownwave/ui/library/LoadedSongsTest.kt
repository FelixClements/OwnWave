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
import org.junit.Assert.assertTrue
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

    @Test fun `a page that was left far down is loaded to there before it shows`() {
        val songs = loaded()
        assertFalse(songs.restoring)
        val slow = CompletableDeferred<Unit>().also { gate = it }
        songs.loadTo(150)
        assertTrue(songs.restoring)
        slow.complete(Unit)
        assertEquals(listOf(0, 100), asked)
        assertFalse(songs.restoring)
        // It has fewer songs by now.
        loaded().run {
            loadTo(400)
            assertFalse(restoring)
            assertEquals(250, page.songs.size)
        }
    }

    @Test fun `without the network the button goes on with it`() {
        online = false
        val songs = loaded()
        songs.loadTo(150)
        assertEquals("offline", songs.error)
        assertTrue(songs.restoring)
        online = true
        songs.retry()
        assertFalse(songs.restoring)
        assertEquals(200, songs.page.songs.size)
    }

    @Test fun `it is read again with what was there still showing`() {
        val songs = loaded()
        repeat(2) { songs.loadMore() }
        server.add(0, Song("new", "New"))
        server.removeAll { it.id == "t7" }
        val slow = CompletableDeferred<Unit>().also { gate = it }
        songs.readAgain()
        assertEquals((0..199).map { "t$it" }, songs.ids)
        // The end of the list came in sight meanwhile.
        songs.loadMore()
        slow.complete(Unit)
        assertEquals(server.map { it.id }, songs.ids)
        assertFalse(songs.page.more)
        assertEquals(songs.page, kept)
    }

    @Test fun `an answer from before a row was taken off does not bring it back`() {
        val songs = loaded()
        songs.loadMore()
        val slow = CompletableDeferred<Unit>().also { gate = it }
        songs.readAgain()
        songs.remove("t3")
        slow.complete(Unit)
        assertFalse("t3" in songs.ids)
    }

    @Test fun `when it cannot be read again, what was there stays`() {
        val songs = loaded()
        songs.loadMore()
        online = false
        songs.readAgain()
        assertEquals(100, songs.page.songs.size)
        assertNull(songs.error)
    }

    @Test fun `a list that was empty is read again too`() {
        val all = server.toList()
        server.clear()
        val songs = loaded()
        songs.readAgain()
        assertEquals(emptyList<Int>(), asked)
        songs.loadMore()
        assertFalse(songs.page.more)
        server += all.take(2)
        songs.readAgain()
        assertEquals(listOf("t0", "t1"), songs.ids)
    }
}
