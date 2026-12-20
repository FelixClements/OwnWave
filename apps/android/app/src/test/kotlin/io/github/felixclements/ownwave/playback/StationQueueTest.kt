package io.github.felixclements.ownwave.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StationQueueTest {
    private val queue = StationQueue(recentLimit = 3, refillWhenLeft = 3)

    private fun StationQueue.next(fetched: List<String>, queued: List<String>, currentIndex: Int) = next(fetched, { it }, queued, currentIndex)

    @Test fun `refills when three or fewer items are left`() {
        assertFalse(queue.needsRefill(currentIndex = 0, itemCount = 10))
        assertFalse(queue.needsRefill(currentIndex = 6, itemCount = 10))
        assertTrue(queue.needsRefill(currentIndex = 7, itemCount = 10))
        assertTrue(queue.needsRefill(currentIndex = 9, itemCount = 10))
        assertTrue(queue.needsRefill(currentIndex = -1, itemCount = 0))
    }

    @Test fun `next skips tracks still to come and recently played, keeps server order`() {
        assertEquals(listOf("c", "d"), queue.next(listOf("a", "b", "c", "d", "c"), queued = listOf("a", "b"), currentIndex = 0))
    }

    @Test fun `only the last recentLimit plays count as recent`() {
        assertEquals(listOf("a", "f"), queue.next(listOf("a", "b", "c", "d", "e", "f"), queued = listOf("a", "b", "c", "d", "e"), currentIndex = 4))
    }

    @Test fun `an empty player takes the whole page`() {
        assertEquals(listOf("a", "b"), queue.next(listOf("a", "b"), queued = emptyList(), currentIndex = -1))
        assertTrue(queue.next(emptyList(), queued = listOf("a"), currentIndex = 0).isEmpty())
    }

    @Test fun `a small station goes round again, longest ago first whatever the server's order`() {
        assertEquals(listOf("a", "b", "c"), queue.next(listOf("c", "b", "a"), queued = listOf("a", "b", "c"), currentIndex = 1))
    }

    // --- Whole stations, with the limits the app uses -------------------------------------------

    /** A song of an artist station: "a…" is the artist's, "s…" a similar one. */
    private fun song(own: Boolean, n: Int) = (if (own) "a" else "s") + n

    /**
     * What a listener hears. The server answers like `orderArtistQueue`: the artist's songs and the
     * similar ones take turns, the artist first, each kind longest ago first. [counted] tells which
     * plays it knows of: a song skipped at once is not one.
     */
    private fun listen(own: Int, similar: Int, plays: Int, counted: (Int) -> Boolean = { true }): List<String> {
        val station = StationQueue()
        val songs = List(own) { song(true, it) } + List(similar) { song(false, it) }
        val lastHeard = HashMap<String, Int>()
        fun page(): List<String> {
            val (a, s) = songs.sortedBy { lastHeard[it] ?: -1 }.partition { it.startsWith("a") }
            return (0 until maxOf(a.size, s.size)).flatMap { listOfNotNull(a.getOrNull(it), s.getOrNull(it)) }
        }
        val queued = page().toMutableList()
        for (i in 0 until plays) {
            assertTrue("the station stopped after $i songs", i < queued.size)
            if (station.needsRefill(i, queued.size)) queued += station.next(page(), queued, i)
            if (counted(i)) lastHeard[queued[i]] = i
        }
        return queued.take(plays)
    }

    /** The fewest other songs between two plays of one. */
    private fun closest(heard: List<String>): Int {
        val last = HashMap<String, Int>()
        return heard.withIndex().minOf { (i, id) -> last.put(id, i)?.let { i - it - 1 } ?: Int.MAX_VALUE }
    }

    /** The most of the artist's songs in a row. */
    private fun inARow(heard: List<String>): Int {
        var run = 0
        return heard.maxOf { run = if (it.startsWith("a")) run + 1 else 0; run }
    }

    @Test fun `stations of any size keep playing, each song after all the others or 50 of them`() {
        for (size in listOf(1, 2, 3, 4, 10, 40, 50, 51, 52, 53, 54, 60, 120)) {
            for (counted in listOf<(Int) -> Boolean>({ true }, { false }, { it % 3 == 0 })) {
                val heard = listen(own = size, similar = 0, plays = 500, counted)
                assertTrue("$size songs: one came back after ${closest(heard)}", closest(heard) >= minOf(50, size - 1))
            }
        }
    }

    @Test fun `a small artist station does not bunch up the artist where a new round starts`() {
        for ((own, similar) in listOf(1 to 2, 2 to 2, 5 to 5, 1 to 20, 3 to 37, 10 to 30, 20 to 20)) {
            val heard = listen(own, similar, plays = 500)
            assertEquals("$own own and $similar similar songs", 1, inARow(heard))
            assertEquals("$own own and $similar similar songs", own + similar - 1, closest(heard))
        }
    }
}
