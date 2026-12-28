package io.github.felixclements.ownwave.ui.playlists

import io.github.felixclements.ownwave.data.Place
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.ui.player.moved
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReorderTest {
    /** Rows 40 to 44 are on the screen. */
    private val slots = List(5) { Slot(40 + it, top = 100 * it - 30, height = 100) }

    @Test fun `a dragged row takes the place its middle is over`() {
        assertEquals(40, slots.indexAt(69f))
        assertEquals(41, slots.indexAt(70f))
        assertEquals(43, slots.indexAt(300f))
    }

    @Test fun `beyond the rows on the screen it takes the first or the last of them`() {
        assertEquals(40, slots.indexAt(-500f))
        assertEquals(44, slots.indexAt(5000f))
        assertNull(emptyList<Slot>().indexAt(10f))
    }

    @Test fun `the server is told what the song comes after, wherever it moves`() {
        val songs = listOf("a", "b", "c", "d").map { Song(it, it, row = "e-$it") }
        for (from in songs.indices) for (to in songs.indices) {
            if (from == to) continue
            val wanted = songs.moved(from, to)
            val rest = songs - songs[from]
            val place = songs.placeFor(from, to)
            val at = if (place.first) 0 else rest.indexOfFirst { it.row == place.after } + 1
            assertTrue("$from to $to", place == Place(first = true) || at > 0)
            assertEquals("$from to $to", wanted, rest.take(at) + songs[from] + rest.drop(at))
        }
    }

    @Test fun `it scrolls near the edges only, and faster further in`() {
        fun at(y: Float) = scrollStep(y, top = 50f, bottom = 1000f, edge = 100f, slow = 2f, fast = 20f)
        assertEquals(0f, at(150f))
        assertEquals(0f, at(900f))
        assertTrue(at(145f) in -3f..-2f)
        assertEquals(-20f, at(50f))
        assertEquals(-20f, at(-300f)) // under the top bar, or off the screen
        assertEquals(20f, at(1000f))
        assertTrue(at(950f) > at(905f))
    }
}
