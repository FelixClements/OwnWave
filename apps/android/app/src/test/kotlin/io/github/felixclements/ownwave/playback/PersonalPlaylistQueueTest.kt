package io.github.felixclements.ownwave.playback

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A personal playlist plays by its entries: the same song can be on it twice. */
class PersonalPlaylistQueueTest : QueueHarness() {
    private val mix = Source.personalPlaylist("m1", "Mix")

    private fun entries(vararg tracks: String) = tracks.mapIndexed { i, id -> Song(id, "Song $id", row = "e${i + 1}") }

    @Test fun `plays from the entry that was pressed, and not from the first one with the song`() = runTest {
        start(list(mix, entries("a", "b", "a", "c")), from = "e3")
        player.playOut()
        assertEquals(listOf("e3", "e4"), player.heard)
        assertEquals(PlayedFrom("personal_playlist", "m1"), player.current!!.from)
    }

    @Test fun `resumes at the second of two entries with one song, also when others came in front`() = runTest {
        start(list(mix, entries("a", "b", "a", "c")), from = "e3")
        val point = savedPoint()
        assertEquals("e3", point.list?.row)
        with(restarted()) {
            lists[mix] = (listOf(Song("x", "X", row = "other")) + entries("a", "b", "a", "c")).toMutableList()
            resume(point)
            assertEquals(mix, queue.source)
            assertEquals("e3", player.current?.row)
            player.previous()
            assertEquals("e2", player.current?.row)
            repeat(2) { player.next() }
            assertEquals("e4", player.current?.row)
        }
    }

    @Test fun `resumes when the entry was removed on another device`() = runTest {
        start(list(mix, entries("a", "b", "c", "d")), from = "e2")
        val point = savedPoint()
        with(restarted()) {
            lists.getValue(mix).removeAt(1)
            resume(point)
            player.playOut()
            player.playOut()
            assertEquals(listOf("e2", "e3", "e4"), player.heard)
        }
    }

    @Test fun `a resumed playlist that was deleted on another device plays its song, and does no harm`() = runTest {
        start(list(mix, entries("a", "b")), from = "e1")
        val point = savedPoint()
        with(restarted()) {
            lists.getValue(mix).clear() // what a deleted one reads as, see SongLists
            resume(point)
            assertEquals("a", player.current?.trackId)
            player.playOut()
            assertTrue(queue.over)
            assertEquals("a", player.current?.trackId)
            assertEquals(emptyList<String>(), player.problems)
        }
    }

    @Test fun `what plays keeps the order it was started with`() = runTest {
        start(list(mix, entries("a", "b", "c")))
        lists[mix] = entries("a", "b", "c").reversed().toMutableList()
        repeat(2) { player.playOut() }
        assertEquals(listOf("e1", "e2", "e3"), player.heard)
    }

    @Test fun `a long one is played whole, and shuffled whole`() = runTest {
        val all = List(2_500) { Song("t${it % 2_000}", "Song", row = "e$it") }
        start(list(mix, all, loaded = 200), shuffle = true)
        repeat(2_499) { player.playOut() }
        assertEquals(all.map { it.row }.toSet(), player.heard.toSet())
        assertEquals(2_500, player.heard.size)
    }
}
