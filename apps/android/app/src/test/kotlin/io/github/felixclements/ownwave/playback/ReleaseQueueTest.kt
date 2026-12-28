package io.github.felixclements.ownwave.playback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** A release plays like any whole list. Its songs come disc by disc (SongListsTest), whatever the page has loaded. */
class ReleaseQueueTest : QueueHarness() {
    private val release = Source.release("r", "Double Harbour")
    private val discs = songs(1..4, "one") + songs(1..4, "two")

    /** As on a card, which knows no songs. */
    private val notLoaded = SongList(release, SongPage(emptyList(), at = 0, next = 0, more = true))

    @Test fun `plays over the end of a disc, and waits at the first song after the last`() = runTest {
        start(list(release, discs), from = "one4")
        assertEquals("one4", player.current?.trackId)
        repeat(5) { player.playOut() }
        assertEquals(listOf("one4", "two1", "two2", "two3", "two4", "one1"), player.heard)
        assertFalse(player.wantsToPlay)
    }

    @Test fun `resumes a release after the app was ended, in the order of the page`() = runTest {
        start(list(release, discs), from = "one4")
        val point = savedPoint()
        with(restarted()) {
            resume(point)
            assertEquals(release, queue.source)
            repeat(4) { player.playOut() }
            assertEquals(listOf("one4", "two1", "two2", "two3", "two4"), player.heard)
        }
    }

    @Test fun `a release started from its card does not replace what was started while it loaded`() = runTest {
        list(release, discs)
        val late = CompletableDeferred<Unit>().also { gate = it }
        start(notLoaded)
        gate = null
        start(liked(3))
        late.complete(Unit)
        assertEquals(Source.Liked, queue.source)
        assertEquals("t0", player.current?.trackId)
    }

    @Test fun `a release that is gone keeps what plays`() = runTest {
        start(liked(3))
        online = false
        start(notLoaded)
        assertEquals(Source.Liked, queue.source)
        assertEquals("t0", player.current?.trackId)
    }

    /** The service finds a release that a scan made again, and says where it is now. */
    @Test fun `a release with another id by now plays under that one`() = runTest {
        list(release, discs)
        moved = Source.release("r9", "Double Harbour")
        start(notLoaded)
        assertEquals("one1", player.current?.trackId)
        assertEquals("r9", queue.source?.id)
        assertEquals(PlayedFrom("release", "r9"), player.current!!.from)
        assertEquals("r9", savedPoint().list?.source?.id)
    }
}
