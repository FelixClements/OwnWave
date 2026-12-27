package io.github.felixclements.ownwave.playback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A headset asks to play and nothing is saved: the station that was heard last, if it comes in time. */
class LastStationTest : QueueHarness() {
    private fun TestScope.startLast(last: suspend () -> String?): Deferred<Pair<String, List<Song>>?> =
        async { queue.startLastStation(LIMIT, last) }

    @Test fun `starts the last station`() = runTest {
        stations["s"] = songs(0..9, "s")
        val (id, songs) = startLast { "s" }.await()!!
        assertEquals("s", id)
        assertEquals((0..9).map { "s$it" }, songs.map { it.id })
        assertEquals(Source.station("s"), queue.source)
        assertFalse(queue.isStarting)
    }

    @Test fun `starts nothing without one`() = runTest {
        assertNull(startLast { null }.await())
        assertNull(queue.source)
        assertFalse(queue.isStarting)
        assertEquals(emptyList<String>(), requests)
    }

    @Test fun `gives up on a server that is slow to name it, or to send its songs`() = runTest {
        stations["s"] = songs(0..9, "s")
        assertNull(startLast { awaitCancellation() }.await())
        assertEquals(LIMIT, currentTime)
        gate = CompletableDeferred()
        assertNull(startLast { "s" }.await())
        assertEquals(2 * LIMIT, currentTime)
        assertNull(queue.source)
        assertFalse(queue.isStarting)
    }

    @Test fun `a server that fails starts nothing`() = runTest {
        online = false
        assertTrue(runCatching { queue.startLastStation(LIMIT) { "s" } }.isFailure)
        assertNull(queue.source)
        assertFalse(queue.isStarting)
    }

    @Test fun `does not replace what was started meanwhile`() = runTest {
        stations["s"] = songs(0..9, "s")
        val late = CompletableDeferred<Unit>().also { gate = it }
        val last = startLast { "s" }
        runCurrent()
        assertTrue(queue.isStarting)
        gate = null
        start(liked(5)).await()
        late.complete(Unit)
        runCurrent()
        assertTrue(last.isCancelled)
        assertEquals(Source.Liked, queue.source)
        assertEquals((0..4).map { "t$it" }, player.rows)
    }

    private companion object {
        const val LIMIT = 8_000L
    }
}
