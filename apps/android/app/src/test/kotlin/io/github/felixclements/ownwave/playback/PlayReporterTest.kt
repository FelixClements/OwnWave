package io.github.felixclements.ownwave.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayReporterTest {
    private val reporter = PlayReporter()

    @Test fun `long track counts after 30 seconds`() {
        assertFalse(reporter.shouldReport("a", positionMs = 29_999, durationMs = 240_000))
        assertTrue(reporter.shouldReport("a", positionMs = 30_000, durationMs = 240_000))
    }

    @Test fun `short track counts after half its length`() {
        assertFalse(reporter.shouldReport("a", positionMs = 9_999, durationMs = 20_000))
        assertTrue(reporter.shouldReport("a", positionMs = 10_000, durationMs = 20_000))
    }

    @Test fun `unknown duration uses 30 seconds`() {
        assertFalse(reporter.shouldReport("a", positionMs = 20_000, durationMs = 0))
        assertTrue(reporter.shouldReport("a", positionMs = 30_000, durationMs = 0))
    }

    @Test fun `each item is reported once`() {
        assertTrue(reporter.shouldReport("a", 31_000, 240_000))
        assertFalse(reporter.shouldReport("a", 60_000, 240_000))
        assertTrue(reporter.shouldReport("b", 31_000, 240_000))
    }

    @Test fun `reset lets the same item count again`() {
        assertTrue(reporter.shouldReport("a", 31_000, 240_000))
        reporter.reset()
        assertTrue(reporter.shouldReport("a", 31_000, 240_000))
    }

    @Test fun `a song of a list counts once, also when songs are added before it`() {
        val liked = MediaIds.track(Song("t", "T"), Source.Liked)
        assertEquals(playKey(liked, 3), playKey(liked, 53))
        val twice = Source.playlist("p", "P")
        assertNotEquals(playKey(MediaIds.track(Song("t", "T", row = "1"), twice), 0), playKey(MediaIds.track(Song("t", "T", row = "2"), twice), 0))
    }

    @Test fun `a track of a station counts again further on in the queue`() {
        val track = MediaIds.track("t", "s")
        assertNotEquals(playKey(track, 3), playKey(track, 53))
    }

    @Test fun `a song that is queued twice counts twice, wherever it is in the queue`() {
        for (source in listOf(Source.Liked, Source.station("s"))) {
            val (one, two) = listOf("k1", "k2").map { MediaIds.track(Song("t", "T", key = it), source) }
            assertEquals(playKey(one, 3), playKey(one, 53))
            assertNotEquals(playKey(one, 3), playKey(two, 3))
        }
        val list = Song("t", "T")
        assertNotEquals(playKey(MediaIds.track(list, Source.Liked), 3), playKey(MediaIds.track(list.copy(round = 1), Source.Liked), 3))
    }
}
