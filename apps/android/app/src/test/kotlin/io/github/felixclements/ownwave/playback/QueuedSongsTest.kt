package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.api.models.Listen.EndReason
import io.github.felixclements.ownwave.data.ListPoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The songs the user queued, shuffle and repeat (decisions 2 to 9 and 13 to 21 of ADR 0010). */
class QueuedSongsTest : QueueHarness() {
    /** The current song and what comes after it. A queued song has a `+`. */
    private val QueueHarness.line get() = player.items.drop(player.index).map { it.name }
    private val MediaIds.TrackRef.name get() = if (key != null) "+$trackId" else trackId
    private val QueueHarness.queued get() = queue.queued.map { it.song.id }
    private val QueueHarness.current get() = player.current!!.name

    private fun QueueHarness.add(vararg ids: String, from: Source = Source.Liked) = ids.forEach { queue.enqueue(Song(it, it), from) }
    private fun QueueHarness.playNext(id: String, from: Source = Source.Liked) = queue.enqueue(Song(id, id), from, first = true)
    private fun QueueHarness.key(id: String) = queue.queued.first { it.song.id == id }.key

    /** The songs that play until [count] have, the current one included. */
    private fun QueueHarness.plays(count: Int): List<String> = buildList {
        add(current)
        repeat(count - 1) {
            player.playOut()
            add(current)
        }
    }

    // --- Order ------------------------------------------------------------------------------------

    @Test fun `queued songs play before the list goes on, in the order they were added`() = runTest {
        start(liked(6), from = "t1")
        add("a", "b")
        playNext("c")
        assertEquals(listOf("c", "a", "b"), queued)
        assertEquals(listOf("t1", "+c", "+a", "+b", "t2", "t3"), plays(6))
        assertEquals(emptyList<String>(), queued)
    }

    @Test fun `a list plays all of its songs, also those queued from it`() = runTest {
        start(liked(5))
        add("t1", "t1")
        assertEquals(listOf("t0", "+t1", "+t1", "t1", "t2", "t3", "t4"), plays(7))
    }

    @Test fun `next goes to the queued song, and it is played then`() = runTest {
        start(liked(5))
        add("a", "b")
        player.next()
        assertEquals("+a", current)
        assertEquals(listOf("b"), queued)
        player.next()
        player.next()
        assertEquals("t1", current)
        assertEquals(emptyList<String>(), queued)
    }

    @Test fun `queued songs play before the next page, and the list goes on where it was`() = runTest {
        start(liked(300, loaded = 100), from = "t99")
        add("a")
        assertEquals("+a", plays(2).last())
        assertEquals((100..299).map { "t$it" }, plays(201).drop(1))
    }

    @Test fun `queued songs also play when the next page is late or fails`() = runTest {
        gate = CompletableDeferred()
        start(liked(105, loaded = 100), from = "t99")
        player.playOut()
        assertEquals(1, player.waits)
        // It waits for the page, so this one goes on at once.
        add("a")
        assertEquals("+a", current)
        assertTrue(player.plays)
        gate!!.complete(Unit)
        assertEquals(listOf("+a", "t100", "t101"), plays(3))

        online = false
        start(liked(105, loaded = 100), from = "t99")
        add("b")
        player.playOut()
        player.playOut()
        assertFalse(player.wantsToPlay)
        assertEquals("+b", current)
        assertEquals(1, player.problems.size)
        online = true
        player.playAfterStop()
        assertEquals("t100", current)
    }

    @Test fun `the list ends after the queued songs`() = runTest {
        start(liked(3), from = "t2")
        add("a", "b")
        assertEquals(listOf("t2", "+a", "+b"), plays(3))
        assertTrue(player.wantsToPlay)
        player.playOut()
        assertEquals("t0", current)
        assertFalse(player.wantsToPlay)
        // The way back leads through the list only.
        assertEquals(listOf("t0", "t1", "t2"), player.items.map { it.name })
        // One that is queued now comes after the song that waits.
        add("c")
        assertEquals("t0", current)
        assertEquals(listOf("t0", "+c", "t1"), plays(3))
    }

    // --- Taking out, moving, clearing -------------------------------------------------------------

    @Test fun `takes out the entry it means, also when the song is there more than once`() = runTest {
        start(liked(5), from = "t1")
        add("t2", "a", "t2", "t1")
        val second = queue.queued[2].key
        queue.dequeue(second)
        assertEquals(listOf("t1", "+t2", "+a", "+t1", "t2", "t3", "t4"), line)
        queue.dequeue(second) // twice
        queue.dequeue("nothing")
        assertEquals(listOf("t2", "a", "t1"), queued)
        // One that plays by now cannot be taken out.
        val playing = queue.queued[0].key
        player.playOut()
        queue.dequeue(playing)
        assertEquals("+t2", current)
        assertEquals(emptyList<EndReason>(), player.ends)
    }

    @Test fun `moves an entry before another one, or to the end`() = runTest {
        start(liked(3))
        add("a", "b", "c", "d")
        queue.move(key("d"), before = key("b"))
        assertEquals(listOf("t0", "+a", "+d", "+b", "+c", "t1", "t2"), line)
        queue.move(key("a"), before = null)
        assertEquals(listOf("d", "b", "c", "a"), queued)
        queue.move(key("a"), before = key("d"))
        queue.move(key("a"), before = key("a"))
        assertEquals(listOf("t0", "+a", "+d", "+b", "+c", "t1", "t2"), line)
        assertEquals(listOf("t0", "+a", "+d", "+b", "+c", "t1", "t2"), plays(7))
    }

    @Test fun `a move that names a song that plays by now, or is gone`() = runTest {
        start(liked(3))
        add("a", "b", "c", "d")
        val keys = queue.queued.associate { it.song.id to it.key }
        player.playOut() // a plays
        queue.move(keys.getValue("d"), before = keys["a"])
        assertEquals(listOf("d", "b", "c"), queued)
        queue.move(keys.getValue("a"), before = keys["c"])
        assertEquals(listOf("d", "b", "c"), queued)
        queue.dequeue(keys.getValue("b"))
        queue.move(keys.getValue("d"), before = keys["b"])
        assertEquals(listOf("d", "c"), queued)
        assertEquals(listOf("+a", "+d", "+c", "t1", "t2"), line)
    }

    @Test fun `clearing takes out what is still to come, not what plays`() = runTest {
        start(liked(3))
        add("a", "b", "c")
        player.playOut()
        queue.clearQueued()
        assertEquals(listOf("+a", "t1", "t2"), plays(3))
        assertEquals(emptyList<EndReason>(), player.ends)
    }

    @Test fun `a change does not touch the song that is next already, and puts off loading another`() = runTest {
        start(liked(3))
        add("a")
        val changes = player.changes
        add("b", "c", "d")
        queue.move(key("d"), before = key("b"))
        queue.dequeue(key("c"))
        assertEquals(changes + 5, player.changes)
        assertEquals(listOf("t0"), player.heard)
        assertEquals(listOf("t0", "+a", "+d", "+b", "t1", "t2"), line)
    }

    // --- Going back ---------------------------------------------------------------------------------

    @Test fun `going back from a queued song puts it first in the queue again`() = runTest {
        start(liked(5), from = "t1")
        add("a", "b", "c")
        player.playOut()
        player.playOut()
        assertEquals("+b", current)
        player.previous()
        assertEquals("+a", current)
        assertEquals(listOf("b", "c"), queued)
        player.previous()
        assertEquals("t1", current)
        assertEquals(listOf("a", "b", "c"), queued)
        assertEquals(listOf("t1", "+a", "+b", "+c", "t2"), plays(5))
        // Also over a song of the list that came after it.
        player.previous()
        player.previous()
        player.previous()
        assertEquals("+a", current)
        assertEquals(listOf("+a", "+b", "+c", "t2", "t3", "t4"), line)
        player.previous()
        player.previous()
        assertEquals("t0", current)
        assertEquals(listOf("t0", "+a", "+b", "+c", "t1", "t2", "t3", "t4"), plays(8))
    }

    @Test fun `a song that is taken out after going back stays out`() = runTest {
        start(liked(3))
        add("a", "b")
        player.playOut()
        player.previous()
        queue.dequeue(key("a"))
        assertEquals(listOf("t0", "+b", "t1", "t2"), line)
        queue.clearQueued()
        assertEquals(listOf("t0", "t1", "t2"), plays(3))
    }

    @Test fun `jumping ahead, as Android Auto can, leaves the queued songs that were passed over next`() = runTest {
        start(liked(5))
        add("a", "b")
        player.goTo(4) // t2
        assertEquals("t2", current)
        assertEquals(listOf("t2", "+a", "+b", "t3", "t4"), line)
        player.goTo(player.index + 2) // b
        assertEquals(listOf("+b", "+a", "t3", "t4"), line)
    }

    // --- An empty player --------------------------------------------------------------------------

    @Test fun `in an empty player a queued song is shown and waits`() = runTest {
        player.play() // left from what played before
        add("a", "b")
        assertEquals(listOf("+a", "+b"), line)
        assertEquals(listOf("b"), queued)
        assertFalse(player.wantsToPlay)
        assertTrue(player.stopped)
        assertNull(queue.source)
        assertEquals("k0", queue.playing!!.key)
        player.goTo(0)
        player.play()
        assertEquals(listOf("+a", "+b"), plays(2))
        player.playOut()
        assertEquals(0, player.size)
        assertFalse(player.wantsToPlay)
        assertNull(queue.playing)
    }

    @Test fun `a source that starts before it has played puts it behind the song that was clicked`() = runTest {
        add("a", "b")
        start(liked(4), from = "t1")
        assertEquals(listOf("t1", "+a", "+b", "t2", "t3"), plays(5))
    }

    @Test fun `a source keeps the queued songs, but not one that has played`() = runTest {
        stations["s"] = songs(0..9, "s")
        start(liked(4))
        add("a", "b", "c")
        player.playOut()
        queue.onHeard()
        startStation("s")
        assertEquals(listOf("s0", "+b", "+c", "s1"), plays(4))
        add("d")
        start(liked(4), from = "t2")
        assertEquals(listOf("t2", "+d", "t3"), plays(3))
    }

    @Test fun `songs queued while a source loads play once, after its first song`() = runTest {
        stations["s"] = songs(0..9, "s")
        val late = CompletableDeferred<Unit>().also { gate = it }
        start(list(Source.allTracks(), songs(0..300), loaded = 0))
        add("a", "b")
        gate = null
        late.complete(Unit)
        assertEquals(listOf("t0", "+a", "+b", "t1"), plays(4))
        // Between the answer of the station and the moment the player has it.
        val songs = scopeAsync { queue.startStation("s") }
        add("c")
        playNext("d")
        assertEquals(listOf("d", "c"), queued)
        player.set(songs, Source.station("s"), 0)
        assertEquals(listOf("s0", "+d", "+c", "s1"), plays(4))
    }

    // --- Stations ---------------------------------------------------------------------------------

    @Test fun `a song queued while a station refills plays exactly once, as the next song`() = runTest {
        stations["s"] = songs(0..4, "s")
        startStation("s")
        repeat(2) { player.playOut() }
        stations["s"] = songs(0..30, "s")
        val late = CompletableDeferred<Unit>().also { gate = it }
        player.playOut() // s3: asks for more
        add("s20")
        gate = null
        late.complete(Unit)
        val played = plays(20)
        assertEquals(listOf("s3", "+s20", "s4"), played.take(3))
        assertEquals(1, played.count { it.endsWith("s20") })
    }

    @Test fun `the refill may also come while the queued song plays, or after it`() = runTest {
        for (songsBefore in 1..3) {
            with(restarted()) {
                stations["s"] = songs(0..4, "s")
                startStation("s")
                repeat(2) { player.playOut() }
                val late = CompletableDeferred<Unit>().also { gate = it }
                player.playOut()
                playNext("s20")
                stations["s"] = songs(0..30, "s")
                repeat(songsBefore) { player.playOut() }
                gate = null
                late.complete(Unit)
                repeat(20) { player.playOut() }
                assertEquals(1, player.heard.count { it == "s20" })
                assertEquals("s20", player.heard[4])
                assertTrue(player.plays)
            }
        }
    }

    @Test fun `a station that ran dry goes on with the queued song, then with itself`() = runTest {
        stations["s"] = songs(0..0, "s")
        val late = CompletableDeferred<Unit>()
        startStation("s")
        repeat(1) { player.playOut() }
        gate = late
        repeat(player.size) { player.playOut() }
        add("a")
        assertEquals("+a", current)
        assertTrue(player.plays)
        gate = null
        late.complete(Unit)
        player.playOut()
        assertEquals("s0", current)
        assertTrue(player.plays)
    }

    @Test fun `a station leaves out what it still had of a queued song, when that plays`() = runTest {
        stations["s"] = songs(0..9, "s")
        startStation("s")
        add("s5")
        assertEquals(listOf("s0", "+s5", "s1", "s2", "s3", "s4", "s6", "s7"), plays(8))
        // The new round comes before that song had enough others after it.
        assertEquals(1, player.heard.count { it == "s5" })
    }

    @Test fun `queued songs do not keep a station from asking for more`() = runTest {
        stations["s"] = songs(0..3, "s")
        startStation("s")
        add("a", "b", "c", "d", "e")
        requests.clear()
        player.goTo(player.size - 3) // s1, of three
        assertEquals("s1", current)
        assertEquals(listOf("station s"), requests)
        assertEquals(listOf("s1", "+a", "+b", "+c", "+d", "+e", "s2"), plays(7))
    }

    @Test fun `a station that cannot be refilled stops and says so, and play asks again`() = runTest {
        stations["s"] = songs(0..2, "s")
        online = false
        scopeAsync { online = true; queue.startStation("s") }.let { online = false; player.set(it, Source.station("s"), 0) }
        player.play()
        repeat(3) { player.playOut() }
        assertFalse(player.wantsToPlay)
        assertEquals(1, player.problems.size)
        online = true
        stations["s"] = songs(0..9, "s")
        player.playAfterStop()
        assertEquals("s3", current)
        assertTrue(player.plays)
    }

    // --- What a song was played from -------------------------------------------------------------

    @Test fun `a queued song counts for what it was queued from, whatever plays`() = runTest {
        stations["s"] = songs(0..9, "s")
        start(liked(3))
        add("a", from = Source.station("r"))
        add("b", from = Source.playlist("p", "P"))
        player.playOut()
        assertEquals(PlayedFrom("station", "r"), player.current!!.from)
        assertEquals("r", player.current!!.stationId)
        assertEquals(Source.Liked, queue.source)
        assertEquals(Source.station("r"), queue.playing!!.from)
        queue.onHeard()
        startStation("s")
        player.playOut()
        assertEquals(PlayedFrom("playlist", "p"), player.current!!.from)
        assertNull(player.current!!.stationId)
        player.playOut()
        assertEquals(PlayedFrom("station", "s"), player.current!!.from)
        assertNull(queue.playing)
    }

    @Test fun `not on this station takes out that station's songs, not the same song from elsewhere`() = runTest {
        stations["s"] = songs(0..9, "s")
        startStation("s")
        add("s1", "s2", from = Source.Liked)
        add("s2", from = Source.station("s"))
        var sent = 0
        queue.hide("s2", "s") { sent++ }
        assertEquals(1, sent)
        assertEquals(listOf("s0", "+s1", "+s2", "s1", "s3"), line.take(5))
        // A song of a station that was queued into a list.
        start(liked(3))
        queue.clearQueued()
        add("s7", from = Source.station("s"))
        player.playOut()
        queue.hide("s7", "s") { sent++ }
        assertEquals("t1", current)
        assertEquals(2, sent)
        assertEquals(EndReason.REMOVED, player.ends.last())
        queue.hide("t1", "s") { sent++ } // from the list, so it stays
        assertEquals("t1", current)
    }

    @Test fun `a song that is being hidden stays out of the refill`() = runTest {
        stations["s"] = songs(0..3, "s")
        startStation("s")
        val hidden = CompletableDeferred<Unit>()
        stations["s"] = songs(0..9, "s")
        queue.hide("s7", "s") { hidden.await() }
        repeat(20) { player.playOut() }
        assertFalse("s7" in player.heard)
        assertTrue("s8" in player.heard)
    }

    // --- Bans and songs that cannot be played ------------------------------------------------------

    @Test fun `banning a song takes it out of the queue and the source`() = runTest {
        start(liked(5))
        add("t2", "a", "t2")
        queue.setBanned("t2", true)
        assertEquals(listOf("t0", "+a", "t1", "t3", "t4"), line)
        assertEquals(emptyList<EndReason>(), player.ends)
        player.playOut()
        queue.ban("a")
        assertEquals("t1", current)
        assertEquals(listOf(EndReason.REMOVED), player.ends)
        // A song that was played before it does not stay either.
        assertEquals(listOf("t0", "t1", "t3", "t4"), player.items.map { it.name })
    }

    @Test fun `banning the playing song goes on with the queued one`() = runTest {
        start(liked(3), from = "t2")
        add("a", "b")
        queue.ban("t2")
        assertEquals(listOf("+a", "+b"), line)
        assertTrue(player.plays)
        player.playOut()
        player.playOut()
        assertEquals("t0", current)
        assertFalse(player.wantsToPlay)
        // Also when it is all the source had.
        start(SongList.whole(Source.search("x"), songs(7..7)))
        add("c")
        queue.ban("t7")
        assertEquals("+c", current)
        assertNull(queue.source)
        queue.ban("c")
        assertEquals(0, player.size)
    }

    @Test fun `banning the last song of the page that is here goes on with the next page`() = runTest {
        val late = CompletableDeferred<Unit>().also { gate = it }
        start(liked(105, loaded = 100), from = "t99")
        queue.ban("t99")
        assertFalse(player.plays) // not a sound more of it
        late.complete(Unit)
        assertEquals("t100", current)
        assertTrue(player.plays)
        assertFalse("t99" in player.rows)
        assertEquals("t98", player.rows[player.index - 1])
    }

    @Test fun `banning what the list was at while a queued song plays goes on after it`() = runTest {
        start(liked(6), from = "t2")
        add("a")
        player.playOut()
        queue.setBanned("t2", true)
        assertEquals(listOf("+a", "t3", "t4", "t5"), plays(4))
        start(liked(3))
        add("b")
        player.playOut()
        queue.setBanned("t0", true)
        assertEquals(listOf("+b", "t1"), plays(2))
    }

    @Test fun `a queued song that cannot be played is passed over, three in a row stop`() = runTest {
        start(liked(5))
        add("a", "b", "c")
        player.playOut()
        queue.onUnplayable()
        assertEquals("+b", current)
        queue.onUnplayable()
        queue.onUnplayable()
        assertEquals("+c", current)
        assertFalse(player.wantsToPlay)
        assertEquals(1, player.problems.size)
        // Alone in the player: it is empty again, and says why.
        with(restarted()) {
            add("x")
            queue.onUnplayable() // waits paused: left alone
            assertEquals("+x", current)
            player.play()
            queue.onUnplayable()
            assertEquals(0, player.size)
            assertEquals(1, player.problems.size)
        }
    }

    @Test fun `a station that cannot play says so once`() = runTest {
        stations["s"] = songs(0..19, "s")
        startStation("s")
        repeat(6) { queue.onUnplayable() }
        assertFalse(player.wantsToPlay)
        assertEquals(1, player.problems.size)
        // With a station of one song there is nothing else to try.
        stations["r"] = songs(0..0, "r")
        startStation("r")
        repeat(6) { if (player.wantsToPlay) queue.onUnplayable() }
        assertFalse(player.wantsToPlay)
        assertEquals(2, player.problems.size)
    }

    // --- Shuffle ------------------------------------------------------------------------------------

    @Test fun `shuffle mixes what is still to come, also what was not loaded, and keeps the queued songs next`() = runTest {
        start(liked(500, loaded = 100), from = "t10")
        add("a", "b")
        player.playOut()
        queue.shuffle(true)
        assertTrue(queue.shuffled)
        assertEquals("+a", current)
        assertEquals(1, player.heard.count { it == "a" })
        val rest = plays(491)
        assertEquals("+b", rest[1])
        assertEquals((11..499).map { "t$it" }.toSet(), rest.drop(2).toSet())
        assertEquals(489, rest.drop(2).size)
        assertNotEquals((11..499).map { "t$it" }, rest.drop(2))
        assertTrue(rest.take(60).any { it.startsWith("t") && it.drop(1).toInt() > 300 })
        player.playOut()
        assertFalse(player.wantsToPlay)
        assertEquals("t0", current)
    }

    @Test fun `switched off it goes on in the list's order after the current song, and back too`() = runTest {
        start(liked(300), shuffle = true)
        repeat(20) { player.playOut() }
        add("a", "b")
        val at = current.drop(1).toInt()
        queue.shuffle(false)
        assertFalse(queue.shuffled)
        assertEquals("t$at", current)
        val rest = 299 - at
        assertEquals(listOf("t$at", "+a", "+b") + (at + 1..299).map { "t$it" }, plays(rest + 3))
        repeat(rest + 2) { player.previous() }
        assertEquals("t$at", current)
        if (at > 0) {
            player.previous()
            assertEquals("t${at - 1}", current)
        }
    }

    @Test fun `switched off while a queued song plays, going back still leads to the one before it`() = runTest {
        start(liked(50), shuffle = true)
        repeat(5) { player.playOut() }
        val at = current.drop(1).toInt()
        add("a", "b")
        repeat(2) { player.playOut() }
        queue.shuffle(false)
        player.previous()
        assertEquals("+a", current)
        player.previous()
        assertEquals("t$at", current)
        assertEquals(listOf("t$at", "+a", "+b") + (at + 1..49).map { "t$it" }, line)
    }

    @Test fun `while the rest of the list is read the list goes on, and is mixed after the song that plays then`() = runTest {
        start(liked(300, loaded = 100))
        val late = CompletableDeferred<Unit>().also { gate = it }
        queue.shuffle(true)
        assertTrue(queue.shuffled)
        assertEquals(listOf("t0", "t1", "t2"), plays(3))
        gate = null
        late.complete(Unit)
        val rest = plays(298)
        assertEquals((2..299).map { "t$it" }.toSet(), rest.toSet())
        assertNotEquals((2..299).map { "t$it" }, rest)
        // Off again before it was read.
        start(liked(300, loaded = 100))
        val later = CompletableDeferred<Unit>().also { gate = it }
        queue.shuffle(true)
        queue.shuffle(false)
        gate = null
        later.complete(Unit)
        assertFalse(queue.shuffled)
        assertEquals((0..299).map { "t$it" }, plays(300))
    }

    @Test fun `a list that cannot be read to its end stays in order, and says so`() = runTest {
        start(liked(300, loaded = 100))
        online = false
        queue.shuffle(true)
        assertFalse(queue.shuffled)
        assertEquals(1, player.problems.size)
        assertTrue(player.plays)
        online = true
        assertEquals((0..299).map { "t$it" }, plays(300))
    }

    @Test fun `a station has no shuffle, and a list that is started in order switches it off`() = runTest {
        stations["s"] = songs(0..9, "s")
        startStation("s")
        queue.shuffle(true)
        assertFalse(queue.shuffled)
        assertEquals((0..5).map { "s$it" }, plays(6))
        start(liked(5), shuffle = true)
        assertTrue(queue.shuffled)
        start(liked(5))
        assertFalse(queue.shuffled)
        assertEquals((0..4).map { "t$it" }, plays(5))
    }

    // --- Repeat ----------------------------------------------------------------------------------

    @Test fun `repeat all starts again after the last song, with the part that was not loaded`() = runTest {
        start(liked(250, loaded = 242), from = "t240")
        queue.repeat(Repeat.ALL)
        assertEquals((240..249).map { "t$it" } + (0..249).map { "t$it" } + listOf("t0", "t1"), plays(262))
        assertTrue(player.plays)
        // The way back leads into the round before.
        repeat(2) { player.previous() }
        assertEquals("t249", current)
    }

    @Test fun `each round counts again, and queued songs play once`() = runTest {
        start(liked(3))
        queue.repeat(Repeat.ALL)
        add("a")
        assertEquals(listOf("t0", "+a", "t1", "t2", "t0", "t1", "t2", "t0"), plays(8))
        val keys = player.items.map { playKey(MediaIds.track(Song(it.trackId, "", row = it.row ?: "", round = it.round, key = it.key), Source.Liked), 0) }
        assertEquals(keys.size, keys.toSet().size)
        assertTrue(player.size < 20)
    }

    @Test fun `a shuffled list gets a new order each round, and no song twice in a row`() = runTest {
        start(liked(40), shuffle = true)
        queue.repeat(Repeat.ALL)
        val first = plays(40)
        player.playOut()
        val second = plays(40)
        assertEquals(first.toSet(), second.toSet())
        assertNotEquals(first, second)
        assertNotEquals(first.last(), second.first())
    }

    @Test fun `repeat that is switched off lets the list end`() = runTest {
        start(liked(3))
        queue.repeat(Repeat.ALL)
        repeat(4) { player.playOut() }
        assertEquals("t1", current)
        queue.repeat(Repeat.OFF)
        assertEquals(listOf("t1", "t2"), line)
        repeat(2) { player.playOut() }
        assertEquals("t0", current)
        assertFalse(player.wantsToPlay)
    }

    @Test fun `repeat all after resuming in the middle begins at the real start`() = runTest {
        start(liked(1000), from = "t990")
        val point = savedPoint()
        with(restarted()) {
            queue.repeat(Repeat.ALL)
            resume(point)
            assertEquals((990..999).map { "t$it" } + (0..250).map { "t$it" }, plays(261))
        }
    }

    @Test fun `repeat stays for the next source, and does nothing on a station`() = runTest {
        stations["s"] = songs(0..4, "s")
        queue.repeat(Repeat.ALL)
        startStation("s")
        assertEquals((0..4).map { "s$it" } + "s0", plays(6))
        start(liked(2))
        assertEquals(listOf("t0", "t1", "t0"), plays(3))
        assertEquals(Repeat.ALL, queue.repeat)
        queue.repeat(Repeat.ONE)
        startStation("s")
        assertTrue(player.repeatsOne)
        assertEquals(listOf("s0", "s0", "s0"), plays(3))
    }

    @Test fun `repeat one repeats a song that ends, next goes on, and a queued song plays once until then`() = runTest {
        start(liked(3))
        queue.repeat(Repeat.ONE)
        add("a")
        assertEquals(listOf("t0", "t0"), plays(2))
        player.next()
        assertEquals(listOf("+a", "+a"), plays(2))
        player.next()
        assertEquals("t1", current)
        queue.repeat(Repeat.OFF)
        assertFalse(player.repeatsOne)
        assertEquals(listOf("t1", "t2"), plays(2))
    }

    @Test fun `a song that cannot be played does not loop`() = runTest {
        for (repeat in listOf(Repeat.ONE, Repeat.ALL)) {
            with(restarted()) {
                queue.repeat(repeat)
                start(liked(1))
                repeat(5) { queue.onUnplayable() }
                assertFalse(player.wantsToPlay)
                assertEquals(1, player.problems.size)
                start(liked(3))
                queue.onUnplayable()
                assertEquals("t1", current)
            }
        }
    }

    // --- Two things at once ----------------------------------------------------------------------

    @Test fun `changes while a page loads all count`() = runTest {
        val late = CompletableDeferred<Unit>()
        start(liked(300, loaded = 100), from = "t97")
        // It asked for the next page when it started, and has it.
        start(liked(300, loaded = 100), from = "t90")
        gate = late
        repeat(7) { player.playOut() }
        add("a", "b", "c")
        queue.move(key("c"), before = key("a"))
        queue.dequeue(key("b"))
        queue.shuffle(true)
        gate = null
        late.complete(Unit)
        val rest = plays(205)
        assertEquals(listOf("t97", "+c", "+a"), rest.take(3))
        assertEquals((98..299).map { "t$it" }.toSet(), rest.drop(3).toSet())
        assertTrue(queue.shuffled)
    }

    // --- Resuming --------------------------------------------------------------------------------

    @Test fun `resumes with a queued song, then the others, then the list from where it stood`() = runTest {
        start(liked(1000), from = "t600")
        add("a", "b", "t601")
        player.playOut()
        val point = savedPoint()
        val saved = queue.queued
        assertEquals(ListPoint(Source.Liked, "t600", 600, began = "t600"), point.list)
        assertEquals(listOf("b", "t601"), saved.map { it.song.id })
        with(restarted()) {
            val late = CompletableDeferred<Unit>().also { gate = it }
            queue.restore(saved, Repeat.OFF)
            resume(point)
            assertEquals(listOf("+a", "+b", "+t601"), line)
            assertEquals(PlayedFrom("liked"), player.current!!.from)
            // Nothing is lost when it is saved again before the list is here.
            assertEquals(point, savedPoint())
            late.complete(Unit)
            assertEquals(listOf("+a", "+b", "+t601", "t601", "t602"), line.take(5))
            player.previous()
            assertEquals("t600", current)
            assertEquals(listOf("a", "b", "t601"), queued)
        }
        // The queued ones are over before the list is here.
        with(restarted()) {
            val late = CompletableDeferred<Unit>().also { gate = it }
            queue.restore(saved, Repeat.OFF)
            resume(point)
            repeat(3) { player.playOut() }
            assertEquals(1, player.waits)
            late.complete(Unit)
            assertEquals("t601", current)
            assertTrue(player.plays)
        }
    }

    @Test fun `resumes a queued song although the list's own song is gone, or never was`() = runTest {
        start(liked(100), from = "t50")
        add("a")
        player.playOut()
        val point = savedPoint()
        with(restarted()) {
            lists[Source.Liked] = songs(0..99).filter { it.id != "t50" }.toMutableList()
            resume(point)
            assertEquals(listOf("+a", "t51", "t52"), plays(3))
        }
        queue.onHeard()
        start(liked(3))
        add("b")
        player.playOut()
        queue.setBanned("t0", true)
        val before = savedPoint()
        assertEquals(-1, before.list!!.place)
        with(restarted()) {
            lists[Source.Liked] = songs(1..2).toMutableList()
            resume(before)
            assertEquals(listOf("+b", "t1", "t2"), plays(3))
        }
    }

    @Test fun `resumes a queued song on a station, and one without a source`() = runTest {
        stations["s"] = songs(0..9, "s")
        startStation("s")
        add("s4", from = Source.playlist("p", "P"))
        player.playOut()
        val point = savedPoint()
        assertEquals("s", point.stationId)
        with(restarted()) {
            resume(point)
            assertEquals("s", queue.source!!.id)
            assertEquals(PlayedFrom("playlist", "p"), player.current!!.from)
            val played = plays(10)
            assertEquals(1, played.count { it.endsWith("s4") })
        }
        with(restarted()) {
            add("a", "b")
            player.goTo(0)
            player.play()
            val alone = savedPoint()
            val saved = queue.queued
            with(restarted()) {
                queue.restore(saved, Repeat.OFF)
                resume(alone)
                assertNull(queue.source)
                assertEquals(listOf("+a", "+b"), plays(2))
                player.playOut()
                assertEquals(0, player.size)
            }
        }
    }

    @Test fun `resumes a list that was shuffled on the way, in its order`() = runTest {
        start(liked(400), from = "t100")
        repeat(5) { player.playOut() }
        queue.shuffle(true)
        repeat(30) { player.playOut() }
        add("a")
        player.playOut()
        val point = savedPoint()
        assertEquals(ListQueue.Mark("t105", 105), point.list!!.mixed)
        val rest = plays(200)
        with(restarted()) {
            queue.restore(emptyList(), Repeat.OFF)
            resume(point)
            assertTrue(queue.shuffled)
            assertEquals(rest, plays(200))
        }
        // Switched before the list is here.
        with(restarted()) {
            online = false
            resume(point)
            queue.shuffle(false)
            assertFalse(queue.shuffled)
            online = true
            queue.onHeard()
            val at = point.list!!.place
            assertEquals(listOf("+a", "t${at + 1}", "t${at + 2}"), line.take(3))
            assertNull(savedPoint().list!!.seed)
        }
    }

    @Test fun `queued songs that were banned since are left out, but not one that was banned before`() = runTest {
        val picked = Queued(Song("x", "X", banned = true, key = "k9"), Source.Liked)
        start(liked(3))
        add("a", "b", "c")
        player.playOut()
        val point = savedPoint()
        val saved = queue.queued + picked
        bans += listOf("x", "b")
        with(restarted()) {
            online = false
            queue.restore(saved, Repeat.OFF)
            resume(point)
            assertEquals(listOf("b", "c", "x"), queued)
            online = true
            queue.onHeard()
            assertEquals(listOf("c", "x"), queued)
            assertEquals("+a", current)
        }
        bans += "a"
        with(restarted()) {
            queue.restore(saved, Repeat.OFF)
            resume(point)
            assertEquals("+c", current)
            assertTrue(player.plays)
        }
    }

    @Test fun `repeat is restored, and what was started while that loaded keeps its songs`() = runTest {
        start(liked(3))
        queue.restore(listOf(Queued(Song("a", "A", key = "k7"), Source.Liked)), Repeat.ONE)
        assertEquals(Repeat.ONE, queue.repeat)
        assertTrue(player.repeatsOne)
        assertEquals(listOf("t0", "+a", "t1", "t2"), line)
    }

    @Test fun `signing out removes it all`() = runTest {
        start(liked(3))
        add("a", "b")
        queue.repeat(Repeat.ONE)
        queue.clear()
        player.clear()
        assertEquals(emptyList<Queued>(), queue.queued)
        assertEquals(Repeat.OFF, queue.repeat)
        assertFalse(player.repeatsOne)
        start(liked(2))
        assertEquals(listOf("t0", "t1"), line)
    }

    @Test fun `whatever the user does, each queued song is there once and next, and the list keeps its order`() = runTest {
        for (seed in 0..400) {
            val random = Random(seed)
            with(QueueHarness()) {
                stations["s"] = songs(0..random.nextInt(1, 40), "s")
                var added = 0
                val did = mutableListOf<String>()
                repeat(80) {
                    val keys = queue.queued.map { it.key }
                    val before = player.current
                    val what = random.nextInt(100)
                    did += "$what"
                    when {
                        what < 4 -> start(liked(random.nextInt(1, 450), loaded = random.nextInt(1, 450)).let { l -> if (l.songs.isEmpty()) return@repeat else l }, shuffle = random.nextInt(4) == 0)
                        what < 7 -> startStation("s")
                        what < 25 -> queue.enqueue(Song("q${added++}", "Q"), Source.Liked, first = random.nextBoolean())
                        what < 30 -> queue.enqueue(Song("t${random.nextInt(20)}", "T"), Source.Liked)
                        what < 34 -> keys.randomOrNull(random)?.let(queue::dequeue)
                        what < 42 -> keys.randomOrNull(random)?.let { queue.move(it, keys.randomOrNull(random)) }
                        what < 44 -> queue.clearQueued()
                        what < 50 -> queue.shuffle(random.nextBoolean())
                        what < 54 -> queue.repeat(Repeat.entries.random(random))
                        what < 58 -> queue.setBanned("t${random.nextInt(20)}", true)
                        what < 60 -> before?.let { queue.ban(it.trackId) }
                        what < 63 -> queue.onUnplayable()
                        what < 66 -> gate = if (gate == null) CompletableDeferred() else { gate!!.complete(Unit); null }
                        what < 68 -> online = !online
                        what < 78 -> if (player.index > 0) player.previous()
                        what < 82 -> if (player.index + 1 < player.size) player.goTo(random.nextInt(player.index + 1, player.size))
                        else -> if (player.plays) player.playOut() else if (player.size > 0) { player.play(); player.goTo(player.index) }
                    }
                    val where = "seed $seed after $did: $line"
                    val coming = player.items.drop(player.index + 1)
                    assertEquals(where, queue.queued.map { it.key }, coming.mapNotNull { it.key })
                    assertEquals(where, queue.queued.map { it.key }, coming.take(queue.queued.size).map { it.key })
                    assertEquals(where, player.items.mapNotNull { it.key }.distinct(), player.items.mapNotNull { it.key })
                    val list = player.items.filter { it.row != null }
                    assertEquals(where, list.size, list.map { it.row to it.round }.distinct().size)
                    if (!queue.shuffled && queue.source == Source.Liked) {
                        val places = list.map { it.round * 1000 + it.trackId.drop(1).toInt() }
                        assertEquals(where, places.sorted(), places)
                    }
                    assertTrue(where, player.index == 0 || player.index < player.size)
                }
            }
        }
    }

    private suspend fun <T> scopeAsync(block: suspend () -> T): T = block()
}
