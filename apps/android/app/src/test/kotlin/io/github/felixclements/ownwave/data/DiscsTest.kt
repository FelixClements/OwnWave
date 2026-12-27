package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.Track
import org.junit.Assert.assertEquals
import org.junit.Test

/** The cases of `discs.test.ts`: the same release has the same discs on the web. */
class DiscsTest {
    private fun songs(vararg all: Pair<Int?, Int?>) =
        all.mapIndexed { i, (disc, track) -> Track(id = "$i", title = "$i", discNumber = disc, trackNumber = track) }

    /** Each disc as "number: row numbers". */
    private fun shown(songs: List<Track>) = discsOf(songs).map { d -> "${d.number}: ${d.songs.joinToString(" ") { "${it.n}" }}" }
    private fun shown(vararg all: Pair<Int?, Int?>) = shown(songs(*all))

    @Test fun `are the groups the songs come in`() {
        assertEquals(listOf("1: 1 2", "2: 1 2 3"), shown(1 to 1, 1 to 2, 2 to 1, 2 to 2, 2 to 3))
    }

    @Test fun `are one when no song has a number`() {
        assertEquals(listOf("1: 1 2"), shown(null to 1, null to 2))
    }

    @Test fun `put a song without a number on the first, wherever it comes`() {
        val all = songs(1 to 1, 2 to 1, null to 3)
        assertEquals(listOf("1: 1 3", "2: 1"), shown(all))
        assertEquals(listOf("0", "2", "1"), discsOf(all).flatMap { d -> d.songs.map { it.track.id } })
        assertEquals(listOf("1: 1", "2: 1"), shown(null to 1, 2 to 1))
        assertEquals(listOf("1: 1", "2: 1"), shown(2 to 1, null to 1))
    }

    @Test fun `show the track numbers, also when songs are missing`() {
        assertEquals(listOf("1: 2 5 11"), shown(null to 2, null to 5, null to 11))
    }

    @Test fun `count instead when a number is missing or there twice`() {
        assertEquals(listOf("1: 1 2 3"), shown(null to 3, null to 4, null to null))
        assertEquals(listOf("1: 1 2 3"), shown(null to null, null to 1, null to 2))
        assertEquals(listOf("1: 1 2 3 4"), shown(null to 1, null to 1, null to 2, null to 2))
        // Each disc by itself.
        assertEquals(listOf("1: 4 5", "2: 1 2"), shown(1 to 4, 1 to 5, 2 to null, 2 to null))
    }

    @Test fun `are none for no songs`() {
        assertEquals(emptyList<String>(), shown())
    }
}
