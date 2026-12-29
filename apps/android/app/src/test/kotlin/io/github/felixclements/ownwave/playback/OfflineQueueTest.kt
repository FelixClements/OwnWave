package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.data.ResumePoint
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The connection goes and comes back while something plays (ADR 0014). */
class OfflineQueueTest : QueueHarness() {
    private val station = Source.station("s")
    private fun ids() = player.items.map { it.trackId }
    private fun upcoming() = ids().drop(player.index + 1)

    /** A station whose songs [here] are on the phone. */
    private fun station(count: Int, here: IntRange? = null) {
        stations["s"] = songs(0 until count)
        here?.let { range ->
            downloads[station] = songs(range)
            files += range.map { "t$it" }
        }
        startStation("s")
        player.queue.onHeard()
    }

    private fun hear(id: String) {
        assertEquals(id, player.current?.trackId)
        assertTrue(player.plays)
        player.playOut()
    }

    // --- A station -------------------------------------------------------------------------------

    @Test fun `a station goes on with its downloaded songs, without a try on the others`() {
        station(100, here = 40..59)
        goOffline()
        assertEquals("what plays goes on", "t0", player.current?.trackId)
        assertEquals((40..59).map { "t$it" }, upcoming())
        assertEquals(listOf("t0"), player.heard)
        hear("t0")
        hear("t40")
        hear("t41")
        assertEquals(emptyList<String>(), player.problems)
    }

    @Test fun `a station with few songs here plays them again and again`() {
        station(100, here = 0..3)
        goOffline()
        repeat(12) { hear("t${it % 4}") }
    }

    @Test fun `back online the station takes the songs of the server behind the next one, and the song goes on`() {
        station(200, here = 100..139)
        goOffline()
        hear("t0")
        hear("t100")
        player.queue.onHeard()
        // The plays wait, so the server has them last.
        stations["s"] = songs(1 until 100) + songs(140 until 200) + songs(101 until 140) + songs(100..101) + songs(0..0)
        val heard = player.heard.toList()
        goOnline()
        assertEquals("the song plays on", heard, player.heard)
        assertEquals("t101", player.current?.trackId)
        assertEquals(listOf("t102", "t1", "t2"), upcoming().take(3))
        assertEquals("nothing is asked twice", listOf("station s", "station s"), requests)
        assertEquals("nothing that was heard comes soon", emptyList<String>(), upcoming().take(100).filter { it in heard })
        assertEquals(upcoming(), upcoming().distinct())
    }

    @Test fun `when the server says no after all, the downloads stay in line`() {
        station(100, here = 40..59)
        goOffline()
        val line = ids()
        why = null
        player.queue.reachChanged()
        assertEquals(line, ids())
    }

    @Test fun `a station that is not here plays what is, and then stops and says why`() {
        station(100)
        files += "t2"
        goOffline()
        hear("t0")
        hear("t2")
        assertFalse(player.plays)
        assertEquals(1, player.problems.size)
        assertTrue(player.problems.single(), "No connection." in player.problems.single() && "on this phone" in player.problems.single())
    }

    @Test fun `it does not start by itself when the connection is back, and play goes on`() {
        station(100)
        goOffline()
        hear("t0")
        goOnline()
        assertFalse(player.plays)
        player.playAfterStop()
        assertTrue(player.plays)
        assertEquals("t1", player.current?.trackId)
    }

    @Test fun `a song that cannot be loaded gives way to the next one that is here, and does not count as a failure`() {
        station(100, here = 40..59)
        repeat(6) { player.next() }
        why = "No connection."
        online = false
        repeat(10) { player.cannotLoad() }
        assertEquals("t40", player.heard[7])
        assertTrue(player.plays)
        assertEquals(emptyList<String>(), player.problems)
    }

    @Test fun `on and off every few seconds costs no song`() {
        station(100, here = 0..99)
        repeat(20) {
            goOffline()
            goOnline()
        }
        assertEquals(listOf("t0"), player.heard)
        assertEquals("t1", upcoming().first())
        assertEquals(upcoming(), upcoming().distinct())
        assertEquals(emptyList<String>(), player.problems)
    }

    @Test fun `a request that hangs when the connection goes is not waited for`() {
        station(5, here = 40..59)
        gate = CompletableDeferred()
        player.goTo(3) // asks for more
        goOffline()
        assertEquals("t40", upcoming().first { it.startsWith("t4") && it != "t4" })
    }

    // --- A list ----------------------------------------------------------------------------------

    @Test fun `a list skips what is not here, and has it again when the connection is back`() {
        files += listOf("t0", "t3", "t5", "t6")
        start(liked(10))
        player.queue.onHeard()
        goOffline()
        assertEquals(listOf("t3", "t5", "t6"), upcoming())
        hear("t0")
        player.queue.onHeard()
        val heard = player.heard.toList()
        goOnline()
        assertEquals(heard, player.heard)
        assertEquals(listOf("t4", "t5", "t6", "t7", "t8", "t9"), upcoming())
        player.previous()
        assertEquals("t0", player.current?.trackId)
    }

    @Test fun `a long list with few songs here tries only those`() {
        val all = songs(0 until 3_000)
        val here = (0 until 3_000 step 75).map { "t$it" }
        files += here
        downloads[Source.Liked] = all
        goOffline()
        start(SongList(Source.Liked, SongPage(emptyList(), at = 0, next = 0, more = true)))
        assertEquals(here, ids())
        here.forEach { hear(it) }
        assertEquals(here, player.heard.take(40))
        assertEquals(emptyList<String>(), requests)
    }

    @Test fun `a list that began online reads on from its download, without a gap or a song twice`() {
        val all = songs(0 until 500)
        val list = liked(500, loaded = 200)
        // On the phone the rows have other names, and a song came since.
        downloads[Source.Liked] = listOf(Song("new", "New")) + all.map { it.copy(row = "r-${it.id}") }
        files += all.map { it.id } - "t203" + "new"
        start(list, from = "t195")
        goOffline()
        repeat(12) { player.playOut() }
        assertEquals(((195..202) + (204..208)).map { "t$it" }, player.items.subList(player.index - 12, player.index + 1).map { it.trackId })
        assertEquals(emptyList<String>(), player.problems)
    }

    @Test fun `when the rest of a list is not here it stops where it is and says why`() {
        files += listOf("t0", "t1")
        start(liked(10))
        player.queue.onHeard()
        goOffline()
        hear("t0")
        hear("t1")
        assertFalse(player.plays)
        assertEquals("not back to the start", "t1", player.current?.trackId)
        assertTrue(player.problems.single(), "No connection." in player.problems.single())
        goOnline()
        player.playAfterStop()
        assertEquals("t2", player.current?.trackId)
        assertTrue(player.plays)
    }

    @Test fun `a list that is all here ends as always`() {
        files += (0..2).map { "t$it" }
        start(liked(3))
        goOffline()
        repeat(3) { hear("t$it") }
        assertTrue(player.queue.over)
        assertEquals("t0", player.current?.trackId)
        assertEquals(emptyList<String>(), player.problems)
    }

    @Test fun `repeat all goes round with what is here, and one song alone repeats`() {
        files += listOf("t1", "t4")
        start(liked(6))
        player.queue.repeat(Repeat.ALL)
        player.queue.onHeard()
        goOffline()
        hear("t0")
        repeat(3) {
            hear("t1")
            hear("t4")
        }
        files -= listOf("t1", "t4")
        player.queue.reachChanged()
        repeat(2) { if (player.plays) player.cannotLoad() }
        assertFalse(player.plays)
    }

    @Test fun `shuffle mixes what is here, and keeps what is not`() {
        files += (0 until 100 step 2).map { "t$it" }
        start(liked(100))
        goOffline()
        player.queue.shuffle(true)
        assertEquals(files - "t0", upcoming().toSet())
        goOnline()
        assertEquals((1 until 100).map { "t$it" }.toSet(), upcoming().toSet())
    }

    @Test fun `a list starts at a song that is here, or says that there is none`() {
        files += "t4"
        goOffline()
        start(liked(6))
        assertEquals("t4", player.current?.trackId)
        files.clear()
        val problem = start(liked(6)).getCompleted()
        assertTrue(problem, problem!!.contains("on this phone"))
        assertEquals("what played goes on", "t4", player.current?.trackId)
    }

    // --- What the user queued, and similar songs --------------------------------------------------

    @Test fun `queued songs that are not here wait, and can be moved and taken out`() {
        files += listOf("t0", "t1", "t2", "q2")
        start(liked(3))
        listOf("q1", "q2", "q3").forEach { player.queue.enqueue(Song(it, it), Source.Liked) }
        goOffline()
        assertEquals(listOf("q2", "t1", "t2"), upcoming())
        assertEquals(listOf("q1", "q3"), player.queue.away.map { it.song.id })
        player.queue.dequeue(player.queue.away.last().key)
        hear("t0")
        hear("q2")
        assertEquals(listOf("q1"), player.queue.queued.map { it.song.id })
        goOnline()
        assertEquals(listOf("q1", "t2"), upcoming())
        assertEquals(emptyList<Queued>(), player.queue.away)
    }

    @Test fun `a queued song that could not be loaded is still to come`() {
        files += (0..2).map { "t$it" }
        start(liked(3))
        player.queue.enqueue(Song("q", "q"), Source.Liked)
        why = "No connection."
        player.next()
        assertEquals("q", player.current?.trackId)
        player.cannotLoad()
        assertEquals("t1", player.current?.trackId)
        assertEquals(listOf("q"), player.queue.away.map { it.song.id })
        goOnline()
        assertEquals(listOf("q", "t2"), upcoming())
    }

    @Test fun `similar songs after a list need the server, and are asked for again when it is back`() {
        files += (0..1).map { "t$it" }
        queue.setPlayOn(true)
        start(liked(2))
        goOffline()
        similarOnline = false
        hear("t0")
        player.queue.onHeard()
        player.queue.onProgress(counts = true)
        similarOnline = true
        similar += songs(0..5, "s")
        goOnline()
        player.queue.onProgress(counts = true)
        assertEquals((0..5).map { "s$it" }, upcoming())
    }

    // --- After a restart -------------------------------------------------------------------------

    @Test fun `a resumed list has its downloaded songs around the one that played`() {
        val all = songs(0 until 300)
        downloads[Source.Liked] = all.map { it.copy(row = "r-${it.id}") }
        files += all.map { it.id }.filterIndexed { i, _ -> i % 3 == 0 }
        start(liked(300), from = "t150")
        val point: ResumePoint = savedPoint(positionMs = 30_000)
        val next = restarted().also { it.why = "No connection."; it.online = false }
        next.resume(point)
        assertEquals("t150", next.player.current?.trackId)
        assertEquals("t153", next.player.items[next.player.index + 1].trackId)
        assertEquals("t147", next.player.items[next.player.index - 1].trackId)
        assertEquals(1, next.player.items.count { it.trackId == "t150" })
    }

    @Test fun `a resumed song that is not here gives way to the next one that is`() {
        val all = songs(0 until 20)
        downloads[Source.Liked] = all
        files += listOf("t0", "t12")
        start(liked(20), from = "t10")
        val next = restarted().also { it.why = "No connection."; it.online = false }
        next.resume(savedPoint())
        with(next) { player.cannotLoad() }
        assertEquals("t12", next.player.current?.trackId)
        assertTrue(next.player.plays)
        assertNull(next.player.problems.firstOrNull())
    }
}
