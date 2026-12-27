package io.github.felixclements.ownwave.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The songs of a list, in the order they play. */
class ListQueueTest {
    private fun song(id: String, row: String = id, banned: Boolean = false) = Song(id, "Song $id", banned = banned, row = row)
    private fun songs(range: IntRange) = range.map { song("t$it") }
    private fun page(songs: List<Song>, at: Int = 0, more: Boolean = false) = SongPage(songs, at, at + songs.size, more)

    private fun queue(vararg songs: Song, source: Source = Source.Liked, began: String? = null, seed: Long? = null, more: Boolean = false) =
        ListQueue(source, began, seed).apply { read(page(songs.toList(), more = more)) }

    private val ListQueue.rows get() = songs.map { it.row }

    @Test fun `keeps the order of its page and reads on behind it`() {
        val list = ListQueue(Source.Liked)
        assertTrue(list.more)
        list.read(page(songs(1..3), more = true))
        assertEquals(3, list.next)
        list.read(page(songs(4..5), at = 3))
        assertEquals(songs(1..5), list.songs)
        assertFalse(list.more)
    }

    @Test fun `a row that comes again, because the list changed meanwhile, is not there twice`() {
        val list = queue(*songs(1..3).toTypedArray(), more = true)
        list.read(page(songs(3..5), at = 3, more = true))
        assertEquals(listOf("t1", "t2", "t3", "t4", "t5"), list.rows)
        assertEquals(6, list.next)
        assertTrue(list.more)
    }

    @Test fun `a page without a new row ends the list, whatever the server says`() {
        val repeated = queue(*songs(1..3).toTypedArray(), more = true)
        repeated.read(page(songs(1..3), at = 3, more = true))
        assertFalse(repeated.more)
        val empty = queue(*songs(1..3).toTypedArray(), more = true)
        empty.read(page(emptyList(), at = 3, more = true))
        assertFalse(empty.more)
        val nothing = ListQueue(Source.Liked)
        nothing.read(page(emptyList(), more = true))
        assertFalse(nothing.more)
    }

    @Test fun `a page with only banned songs is not the end`() {
        val list = queue(song("t1"), more = true)
        list.read(page(listOf(song("t2", banned = true)), at = 1, more = true))
        assertEquals(listOf("t1"), list.rows)
        assertTrue(list.more)
    }

    @Test fun `leaves out banned songs, but not the one the user picked`() {
        val songs = arrayOf(song("t1", banned = true), song("t2"), song("t3", banned = true), song("t4"))
        assertEquals(listOf("t2", "t4"), queue(*songs).rows)
        assertEquals(listOf("t2", "t3", "t4"), queue(*songs, began = "t3").rows)
    }

    @Test fun `a playlist can have a song twice, and each row plays`() {
        val list = queue(song("a", "1"), song("b", "2"), song("a", "3"), source = Source.playlist("p", "P"))
        assertEquals(listOf("1", "2", "3"), list.rows)
        assertEquals(listOf("3"), list.after("2", 9).map { it.row })
    }

    @Test fun `recently played has each song once, and what follows the picked row comes first`() {
        // Played: a, b, a, c, b. Picked is the second play of a.
        val rows = arrayOf(song("a", "1"), song("b", "2"), song("a", "3"), song("c", "4"), song("b", "5"))
        assertEquals(listOf("1", "2", "4"), queue(*rows, source = Source.Recent).rows)
        assertEquals(listOf("3", "4", "5"), queue(*rows, source = Source.Recent, began = "3").rows)
        val list = queue(*rows, source = Source.Recent, more = true)
        list.read(page(listOf(song("c", "6"), song("d", "7")), at = 5))
        assertEquals(listOf("1", "2", "4", "7"), list.rows)
    }

    @Test fun `gives a part around a row, and more on both sides`() {
        val list = queue(*songs(0..999).toTypedArray())
        val (part, index) = list.around("t500", before = 50, after = 100)
        assertEquals(songs(450..600), part)
        assertEquals(50, index)
        assertEquals(songs(601..610), list.after("t600", 10))
        assertEquals(songs(440..449), list.before("t450", 10))
        assertEquals(songs(0..2), list.before("t3", 10))
        assertEquals(emptyList<Song>(), list.after("t999", 10))
        assertEquals(songs(0..100) to 0, list.around(null, before = 50, after = 100))
        assertEquals(songs(0..5) to 2, list.around("t2", before = 50, after = 3))
    }

    @Test fun `a removed song is gone from every row`() {
        val list = queue(song("a", "1"), song("b", "2"), song("a", "3"))
        list.remove("a")
        assertEquals(listOf("2"), list.rows)
    }

    // --- Shuffle -------------------------------------------------------------------------------

    @Test fun `shuffled it has all songs in another order, the same one for the same seed`() {
        val songs = songs(0..299).toTypedArray()
        val list = queue(*songs, seed = 7)
        assertEquals(songs.toSet(), list.songs.toSet())
        assertEquals(300, list.songs.size)
        assertNotEquals(songs.toList(), list.songs)
        assertEquals(list.songs, queue(*songs, seed = 7).songs)
        assertNotEquals(list.songs, queue(*songs, seed = 8).songs)
    }

    @Test fun `every song is first about as often as any other`() {
        val songs = songs(1..5).toTypedArray()
        val firsts = (1L..5000L).groupingBy { queue(*songs, seed = it).rows.first() }.eachCount()
        firsts.forEach { (row, n) -> assertTrue("$row was first $n times", n in 850..1150) }
        // Also with a random part in the middle: not only rotations or swaps of one order.
        assertEquals(120, (1L..5000L).map { queue(*songs, seed = it).rows }.toSet().size)
    }

    @Test fun `a shuffled list has nothing to go on with before all of it is read`() {
        val list = queue(*songs(0..199).toTypedArray(), seed = 1, more = true)
        assertEquals(emptyList<Song>(), list.after(list.rows.first(), 10))
        list.read(page(songs(200..299), at = 200))
        assertEquals(10, list.after(list.rows.first(), 10).size)
    }

    @Test fun `a shuffled list that changed keeps the order of the songs it still has`() {
        val before = queue(*songs(0..49).toTypedArray(), seed = 3)
        val after = queue(*(songs(1..20) + songs(30..60)).toTypedArray(), seed = 3)
        val both = before.rows.toSet() intersect after.rows.toSet()
        assertEquals(before.rows.filter { it in both }, after.rows.filter { it in both })
    }

    // --- A song that was saved --------------------------------------------------------------------

    @Test fun `a saved song that is gone from the list is put back where it was`() {
        val list = ListQueue(Source.Liked, from = 10).apply { read(page(songs(10..19), at = 10)) }
        assertEquals(12, list.placeOf("t12"))
        list.keep(song("gone"), place = 13)
        assertEquals("t13", list.after("gone", 1).single().row)
        assertEquals("t12", list.before("gone", 1).single().row)
        // Not in the next round, unless it is all there is.
        list.restart()
        assertFalse("gone" in list.rows)
        val only = ListQueue(Source.search("x")).apply { read(page(emptyList())) }
        only.keep(song("s"), 0)
        only.restart()
        assertEquals(listOf("s"), only.rows)
    }

    @Test fun `a saved song that is still there is not added again`() {
        val list = queue(*songs(0..5).toTypedArray())
        list.keep(song("t3"), place = 0)
        assertEquals(songs(0..5), list.songs)
        list.restart()
        assertEquals(songs(0..5), list.songs)
    }

    @Test fun `in a shuffled list a song that is gone keeps its turn`() {
        val whole = queue(*songs(0..49).toTypedArray(), seed = 9)
        val following = whole.after("t20", 50)
        val without = queue(*songs(0..49).filter { it.id != "t20" }.toTypedArray(), seed = 9)
        without.keep(song("t20"), 20)
        assertEquals(following, without.after("t20", 50))
    }

    @Test fun `knows whether it has the start of the list`() {
        assertTrue(queue(song("a")).fromTop)
        assertFalse(ListQueue(Source.Liked, from = 10).apply { read(page(songs(10..19), at = 10)) }.fromTop)
        // An artist's page comes whole, wherever it was asked for.
        assertTrue(ListQueue(Source.artist("a", "A"), from = 10).apply { read(page(songs(0..19))) }.fromTop)
        assertNull(queue(song("a")).placeOf("b"))
    }

    // --- Shuffle that is switched while the list plays ------------------------------------------

    @Test fun `shuffled after a row, what comes before it stays, and each song is there once`() {
        val list = queue(*songs(0..99).toTypedArray()).shuffled(5, "t40")
        assertEquals(songs(0..40), list.songs.take(41))
        assertNotEquals(songs(41..99), list.songs.drop(41))
        assertEquals(songs(41..99).toSet(), list.songs.drop(41).toSet())
        assertEquals(ListQueue.Mark("t40", 40), list.mixed)
        assertEquals(songs(0..99), list.inOrder().songs)
        assertNull(list.inOrder().seed)
    }

    @Test fun `the seed and the row give the same order back, also when the list changed`() {
        val before = queue(*songs(0..99).toTypedArray()).shuffled(5, "t40")
        fun again(songs: List<Song>, mark: ListQueue.Mark? = before.mixed) =
            ListQueue(Source.Liked, seed = 5, mixed = mark).apply { read(page(songs)) }
        assertEquals(before.songs, again(songs(0..99)).songs)
        // Three new ones before it, and one after it that is gone.
        val changed = again(songs(200..202) + songs(0..99).filter { it.id != "t60" })
        assertEquals(before.rows.drop(41).filter { it != "t60" }, changed.after("t40", 200).map { it.row })
        // The row itself is gone: the song that is in its place now still comes.
        val without = again(songs(0..99).filter { it.id != "t40" })
        without.keep(song("t40"), 40)
        assertEquals(before.rows.drop(41), without.after("t40", 200).map { it.row })
        // Shuffled before the first song played: all of it.
        assertEquals(songs(0..99).toSet(), again(songs(0..99), ListQueue.Mark("", -1)).songs.toSet())
        assertNotEquals(songs(0..1), again(songs(0..99), ListQueue.Mark("", -1)).songs.take(2))
    }

    @Test fun `starting over it goes back to its first song and mixes the rest`() {
        val list = queue(*songs(0..99).toTypedArray()).shuffled(5, "t40")
        list.restart()
        assertEquals("t0", list.rows.first())
        assertNotEquals(songs(1..40), list.songs.drop(1).take(40))
        assertEquals(songs(0..99).toSet(), list.songs.toSet())
    }

    @Test fun `each round of a shuffled list has an order of its own, and one that is not stays as it is`() {
        val list = queue(*songs(0..99).toTypedArray(), seed = 5)
        assertNotEquals(list.songs, list.again(6).songs)
        assertEquals(list.songs.toSet(), list.again(6).songs.toSet())
        val ordered = queue(*songs(0..9).toTypedArray()).apply { keep(song("gone"), 3) }
        assertEquals(songs(0..9), ordered.again(null).songs)
        assertTrue("gone" in ordered.rows)
    }

    // --- Where the list goes on after a queued song ---------------------------------------------

    @Test fun `without a row it begins at its first song`() {
        val list = queue(*songs(0..9).toTypedArray())
        assertEquals(songs(0..2), list.after(null, 3))
        assertEquals(emptyList<Song>(), list.after("gone", 3))
    }

    @Test fun `finds the row before one that is gone`() {
        val list = queue(song("a", "1"), song("b", "2"), song("a", "3"), song("a", "4"), song("c", "5"))
        assertEquals("4", list.rowAt("4", 0))
        assertEquals("2", list.rowBefore("4", "a"))
        assertNull(list.rowBefore("1", "a"))
        list.remove("a")
        assertEquals("2", list.rowAt("4", 3))
        assertNull(list.rowAt("1", 0))
        assertEquals("5", list.rowAt("9", 9))
    }
}
