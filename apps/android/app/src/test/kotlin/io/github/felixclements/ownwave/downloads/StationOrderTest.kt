package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.playback.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which songs a downloaded station keeps, and how it plays them without the server. */
class StationOrderTest {
    private fun played(at: Long) = Turn(at, played = true)
    private fun skipped(at: Long) = Turn(at, played = false)
    private val ten = List(10) { "k$it" }
    private val answer = List(200) { "n$it" }

    // --- The refresh -----------------------------------------------------------------------------

    @Test fun `nothing was played, so nothing is exchanged, whatever the server says now`() {
        assertEquals(ten, StationOrder.fresh(ten, emptyMap(), answer, most = 10))
        assertEquals(ten, StationOrder.fresh(ten, emptyMap(), answer + ten.shuffled(), most = 10))
    }

    @Test fun `new songs come in place of those that were played, and the others stay in their order`() {
        val turns = mapOf("k0" to played(1), "k4" to played(2))
        assertEquals(listOf("k1", "k2", "k3", "k5", "k6", "k7", "k8", "k9", "n0", "n1"), StationOrder.fresh(ten, turns, answer, most = 10))
    }

    @Test fun `a song that was only skipped stays`() {
        assertEquals(ten, StationOrder.fresh(ten, mapOf("k0" to skipped(1)), answer, most = 10))
    }

    @Test fun `a played song does not come back as a new one, also when the server does not know of the play yet`() {
        val turns = mapOf("k0" to played(1))
        assertEquals(ten.drop(1) + "n0", StationOrder.fresh(ten, turns, listOf("k0") + answer, most = 10))
    }

    @Test fun `a station with fewer songs than the number keeps the played ones, the last played at the end`() {
        val turns = mapOf("k3" to played(5), "k1" to played(9), "k2" to played(1))
        val now = StationOrder.fresh(ten, turns, ten.shuffled(), most = 100)
        assertEquals(listOf("k0", "k4", "k5", "k6", "k7", "k8", "k9", "k2", "k3", "k1"), now)
    }

    @Test fun `songs that left the station go, played or not, and others take their place`() {
        val turns = mapOf("k1" to played(1))
        assertEquals(ten.drop(2) + listOf("n0", "n1"), StationOrder.fresh(ten, turns, answer, most = 10) { it != "k0" && it != "k1" })
    }

    @Test fun `a smaller number takes the played ones first, the last played before the others`() {
        val turns = mapOf("k0" to played(1), "k1" to played(2), "k5" to played(3))
        assertEquals(listOf("k2", "k3", "k4", "k6", "k7", "k8", "k9", "k0"), StationOrder.fresh(ten, turns, emptyList(), most = 8))
        assertEquals(listOf("k2", "k3", "k4", "k6", "k7"), StationOrder.fresh(ten, turns, emptyList(), most = 5))
    }

    // --- Without the server ----------------------------------------------------------------------

    private fun by(artist: String, vararg ids: String) = ids.map { Song(it, "Song $it", artist) }
    private fun ids(songs: List<Song>) = songs.map { it.id }
    private val apart = List(8) { Song("s$it", "Song $it", "Artist $it") }

    @Test fun `unheard songs come first in the saved order, and then those heard longest ago`() {
        val turns = mapOf("s0" to played(30), "s1" to skipped(10), "s6" to played(20))
        assertEquals(listOf("s2", "s3", "s4", "s5", "s7", "s1", "s6", "s0"), ids(StationOrder.offline(apart, turns)))
    }

    @Test fun `each song comes once before one comes again`() {
        val turns = HashMap<String, Turn>()
        val heard = List(24) { n -> StationOrder.offline(apart, turns).first().id.also { turns[it] = played(n + 1L) } }
        heard.chunked(8).forEach { assertEquals(apart.map { it.id }.toSet(), it.toSet()) }
    }

    @Test fun `songs of one artist are kept three others apart where that is possible`() {
        val songs = by("A", "a1", "a2", "a3") + by("B", "b1", "b2") + by("C", "c1", "c2") + by("D", "d1", "d2") + by("E", "e1", "e2")
        val order = StationOrder.offline(songs, emptyMap())
        assertEquals(songs.toSet(), order.toSet())
        assertEquals("it still begins with the first one", "a1", order.first().id)
        order.windowed(4).forEach { four -> assertEquals(ids(order).toString(), 4, four.map { it.artist }.distinct().size) }
    }

    @Test fun `the distance holds after the songs that were heard last`() {
        val songs = by("A", "a1", "a2") + by("B", "b1") + by("C", "c1") + by("D", "d1") + by("E", "e1")
        val order = StationOrder.offline(songs, mapOf("a1" to played(5)))
        assertTrue(ids(order).toString(), order.indexOfFirst { it.id == "a2" } >= 3)
    }

    @Test fun `a station of one artist, or half of one, does not end with all of theirs`() {
        val one = by("A", "a1", "a2", "a3")
        assertEquals(ids(one), ids(StationOrder.offline(one, emptyMap())))
        val half = (1..10).flatMap { by("A", "a$it") + by("S$it", "s$it") }
        val order = StationOrder.offline(half, half.take(3).associate { it.id to played(1) })
        order.take(17).windowed(2).forEach { (a, b) -> assertTrue(ids(order).toString(), a.artist != "A" || b.artist != "A") }
    }
}
