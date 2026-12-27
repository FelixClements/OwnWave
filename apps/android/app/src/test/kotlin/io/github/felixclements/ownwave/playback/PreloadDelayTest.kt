package io.github.felixclements.ownwave.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class PreloadDelayTest {
    private var now = 0L
    private val delay = PreloadDelay(delayMs = 3_000) { now }

    @Test fun `the next song waits until the current one is on for a while`() {
        delay.current("a")
        assertEquals(0L, delay.waitMs("a"))
        assertEquals(3_000L, delay.waitMs("b"))
        now = 2_000
        assertEquals(1_000L, delay.waitMs("b"))
        now = 3_000
        assertEquals(0L, delay.waitMs("b"))
    }

    @Test fun `it goes on at once when it becomes the current one`() {
        delay.current("a")
        now = 1_000
        delay.current("b")
        assertEquals(0L, delay.waitMs("b"))
        assertEquals(3_000L, delay.waitMs("c"))
    }

    @Test fun `nothing waits for a station`() {
        delay.current("a")
        delay.current(null)
        assertEquals(0L, delay.waitMs("b"))
    }

    @Test fun `changes to the queue that follow each other quickly make the next song wait once more`() {
        delay.current(null) // a song of a station
        delay.current("a") // and now the queue changed
        assertEquals(3_000L, delay.waitMs("b"))
        now = 2_000
        delay.current("a")
        assertEquals(3_000L, delay.waitMs("c"))
        now = 5_000
        assertEquals(0L, delay.waitMs("c"))
    }
}
