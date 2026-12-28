package io.github.felixclements.ownwave.playback

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A list that is over waits at its first song. Then Play on its page starts what the page shows, and
 * the play button of the player starts the old list again (ADR 0010).
 */
class ListOverTest : QueueHarness() {
    private val mix = Source.personalPlaylist("m1", "Mix")

    private fun playOut(list: SongList, from: String? = null) {
        start(list, from)
        while (player.plays) player.playOut()
    }

    @Test fun `a list is over when its last song has played, and not before`() = runTest {
        start(liked(2))
        assertFalse(queue.over)
        player.playOut()
        assertFalse(queue.over)
        player.playOut()
        assertTrue(queue.over)
        assertEquals("t0", player.current?.trackId)
        assertFalse(player.wantsToPlay)
    }

    @Test fun `the play button starts the old list again`() = runTest {
        playOut(liked(2))
        player.heard.clear()
        player.pressPlay()
        assertFalse(queue.over)
        player.playOut()
        assertEquals(listOf("t1"), player.heard)
        // Paused in the middle is not over.
        player.pause()
        assertFalse(queue.over)
    }

    @Test fun `a list that was paused before its first sound is over no more`() = runTest {
        playOut(liked(2))
        player.pressPlay()
        player.pause()
        assertFalse(queue.over)
    }

    @Test fun `going to another song, or starting something else, ends it`() = runTest {
        playOut(liked(3))
        player.next()
        assertFalse(queue.over)
        playOut(liked(3))
        start(list(mix, songs(0..2)))
        assertFalse(queue.over)
        playOut(liked(3))
        startStation("s".also { stations[it] = songs(0..2) })
        assertFalse(queue.over)
    }

    @Test fun `it is still over with a song queued behind it`() = runTest {
        playOut(liked(2))
        queue.enqueue(Song("q", "Q"), Source.Liked)
        assertTrue(queue.over)
    }

    @Test fun `it is still over after the app was ended`() = runTest {
        playOut(liked(3), from = "t1")
        val point = savedPoint()
        assertTrue(point.list!!.over)
        with(restarted()) {
            show(point)
            assertTrue(queue.over)
            assertTrue(savedPoint().list!!.over)
            player.pressPlay()
            assertFalse(queue.over)
            assertFalse(savedPoint().list!!.over)
            repeat(2) { player.playOut() }
            assertEquals(listOf("t0", "t1", "t2"), player.heard)
        }
    }

    @Test fun `a headset that resumes one starts the list again`() = runTest {
        playOut(liked(3))
        val point = savedPoint()
        with(restarted()) {
            resume(point)
            assertFalse(queue.over)
            assertFalse(savedPoint().list!!.over)
            repeat(2) { player.playOut() }
            assertEquals(listOf("t0", "t1", "t2"), player.heard)
            player.playOut()
            assertTrue(queue.over)
        }
    }

    @Test fun `one that is resumed without a connection saves that it plays again`() = runTest {
        playOut(liked(3))
        val point = savedPoint()
        with(restarted()) {
            online = false
            show(point)
            assertTrue(savedPoint().list!!.over)
            player.pressPlay()
            assertFalse(savedPoint().list!!.over)
        }
    }

    @Test fun `a list that was resumed in its middle is over too, once its start is read`() = runTest {
        list(Source.Liked, songs(0 until 300))
        start(SongList(Source.Liked, SongPage(songs(0 until 200), 0, 200, more = true)), from = "t199")
        val point = savedPoint()
        with(restarted()) {
            resume(point)
            while (player.plays) player.playOut()
            assertTrue(queue.over)
            assertEquals("t0", player.current?.trackId)
        }
    }

    @Test fun `a station and a queued song alone are never over`() = runTest {
        stations["s"] = songs(0..3)
        startStation("s")
        repeat(10) { player.playOut() }
        assertFalse(queue.over)
        with(QueueHarness()) {
            queue.enqueue(Song("q", "Q"), Source.Liked)
            player.pressPlay()
            player.playOut()
            assertFalse(queue.over)
        }
    }
}
