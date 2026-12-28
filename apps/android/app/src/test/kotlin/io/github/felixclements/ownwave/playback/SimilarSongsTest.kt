package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.api.models.Listen.EndReason
import io.github.felixclements.ownwave.data.Beyond
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.random.Random

/** Songs that sound like a list follow it (rules 22 to 32 of ADR 0010). The web player's cases are in `engine.test.ts`. */
class SimilarSongsTest : QueueHarness() {
    init {
        queue.setPlayOn(true)
    }

    /** What comes after the current song. A queued song has a `+`, a similar one a `~`, one of a later round of the list a `'`. */
    private val QueueHarness.coming get() = player.items.drop(player.index + 1).map { it.name }
    private val QueueHarness.current get() = player.current!!.name
    private val MediaIds.TrackRef.name
        get() = when {
            key != null -> "+$trackId"
            isSimilar -> "~$trackId"
            else -> trackId + "'".repeat(round)
        }

    private fun QueueHarness.add(vararg ids: String) = ids.forEach { queue.enqueue(Song(it, it), Source.Liked) }
    private fun QueueHarness.answers(vararg ids: String) = similar.add(ids.map { Song(it, "Song $it") })
    private fun QueueHarness.counts() {
        queue.onHeard()
        queue.onProgress(counts = true)
    }
    private fun QueueHarness.sounds() {
        queue.onHeard()
        queue.onProgress(counts = false)
    }

    /** At the last of [count] songs, with similar ones loaded. */
    private fun QueueHarness.loaded(count: Int = 2, vararg ids: String = arrayOf("a", "b", "c", "d")) {
        answers(*ids)
        start(liked(count), from = "t${count - 1}")
        counts()
    }

    // --- Asking -----------------------------------------------------------------------------------

    @Test fun `asks once the last song counts as played, and once only`() = runTest {
        start(liked(2))
        counts()
        player.playOut()
        sounds()
        assertEquals(0, asked.size)
        counts()
        counts()
        assertEquals(1, asked.size)
    }

    @Test fun `does not ask before the song makes a sound`() = runTest {
        loaded(2, "a", "b")
        player.playOut()
        val point = savedPoint()
        val later = restarted()
        later.queue.setPlayOn(true)
        later.show(point)
        assertEquals(emptyList<Any>(), later.asked)
        later.player.pressPlay()
        assertEquals(emptyList<Any>(), later.asked)
        later.queue.onProgress(counts = false)
        assertEquals(1, later.asked.size)
    }

    @Test fun `the first one is in the player long before the list ends`() = runTest {
        loaded()
        assertEquals(listOf("~a", "~b", "~c", "~d"), coming)
        assertFalse(queue.beyond)
        assertEquals(Source.Liked, queue.shown)
        player.playOut()
        assertEquals("~a", current)
        assertTrue(queue.beyond)
        assertTrue(player.plays)
        assertEquals(Source.similar(Source.Liked, "Liked songs"), queue.shown)
        assertEquals("the page of the list still starts it", Source.Liked, queue.source)
        assertEquals(PlayedFrom(Source.SIMILAR), player.current!!.from)
        assertNull(player.current!!.stationId)
    }

    @Test fun `goes by the last five songs that counted, queued ones too`() = runTest {
        start(liked(7))
        player.playOut() // t0
        add("q")
        repeat(4) { player.playOut() } // t1, q, t2, t3
        sounds()
        player.next() // t4 was skipped
        player.playOut() // t5
        counts()
        assertEquals(listOf(listOf("q", "t2", "t3", "t5", "t6")), asked.map { it.first })
    }

    @Test fun `goes by the last song that made a sound when none counted, and by none without one`() = runTest {
        answers("a")
        start(liked(3), from = "t1")
        sounds()
        player.next()
        player.pressNext()
        assertEquals(listOf("t1"), asked.single().first)
        assertEquals("~a", current)

        val silent = QueueHarness().apply { queue.setPlayOn(true) }
        silent.start(silent.liked(2), from = "t1")
        silent.player.pressNext()
        assertEquals(0, silent.asked.size)
        assertTrue(silent.queue.over)
        // What counted belongs to the list that was started.
        start(list(Source.search("x"), songs(9..9, "x")))
        player.pressNext()
        assertEquals(1, asked.size)
    }

    @Test fun `leaves out the whole list, also what is banned or was not played, and what is queued`() = runTest {
        val songs = songs(0 until 500).map { if (it.id == "t3") it.copy(banned = true) else it }
        start(list(Source.Liked, songs, loaded = 100), from = "t99")
        repeat(400) { player.playOut() }
        counts()
        val out = asked.single().second
        assertEquals((0 until 500).map { "t$it" }.toSet(), out.toSet())
        assertEquals("what played last comes first", listOf("t499", "t498"), out.take(2))
        assertEquals(500, out.size)
    }

    @Test fun `reads the part of the list that it does not know, once`() = runTest {
        start(liked(700, loaded = 200))
        repeat(690) { player.playOut() }
        val point = savedPoint()
        val later = restarted()
        later.queue.setPlayOn(true)
        later.answers("a")
        later.resume(point)
        repeat(9) { later.player.playOut() }
        val before = later.requests.size
        later.counts()
        assertEquals(listOf("liked 0+200", "liked 200+200", "liked 400+200", "liked 600+200"), later.requests.drop(before))
        assertEquals((0 until 700).map { "t$it" }.toSet(), later.asked.single().second.toSet())
        later.player.playOut()
        later.sounds()
        assertEquals(before + 4, later.requests.size)
        assertEquals(701, later.asked.last().second.size)
    }

    @Test fun `does not ask when the rest of the list cannot be read, and goes on from there at the end`() = runTest {
        start(liked(700, loaded = 200))
        repeat(690) { player.playOut() }
        val later = restarted()
        later.queue.setPlayOn(true)
        later.answers("a")
        later.resume(savedPoint())
        repeat(9) { later.player.playOut() }
        later.online = false
        later.counts()
        later.counts()
        assertEquals(0, later.asked.size)
        assertEquals(emptyList<String>(), later.coming)
        later.online = true
        later.player.playOut()
        assertEquals("~a", later.current)
        assertEquals(1, later.asked.size)
    }

    @Test fun `the server gets at most 11,000 songs to leave out`() {
        val list = songs(0 until 12_000)
        val out = leftOut(listOf(Song("q", "Q")), listOf(Song("z", "Z"), list[5]), list.map { it.id })
        assertEquals(11_000, out.size)
        assertEquals(listOf("q", "z", "t5", "t0", "t1"), out.take(5))
        assertEquals(11_000, out.distinct().size)
    }

    // --- At the end ---------------------------------------------------------------------------------

    @Test fun `waits for songs that come late, and plays them`() = runTest {
        val gate = CompletableDeferred<Unit>().also { similarGate = it }
        loaded(1, "a", "b")
        player.playOut()
        assertTrue(queue.waitsForSimilar)
        assertEquals(1, player.waits)
        assertTrue(player.wantsToPlay)
        assertEquals(1, asked.size)
        gate.complete(Unit)
        assertFalse(queue.waitsForSimilar)
        assertEquals("~a", current)
        assertTrue(player.plays)
    }

    @Test fun `next on the last song asks and goes on, also while paused`() = runTest {
        answers("a")
        start(liked(1))
        sounds()
        assertTrue(queue.goesOn)
        player.pressNext()
        assertEquals(listOf(EndReason.NEXT), player.ends)
        assertEquals("~a", current)
        assertTrue(player.plays)

        val paused = QueueHarness().apply { queue.setPlayOn(true) }
        val gate = CompletableDeferred<Unit>().also { paused.similarGate = it }
        paused.answers("a")
        paused.start(paused.liked(1))
        paused.sounds()
        paused.player.pause()
        paused.player.pressNext()
        assertTrue("nothing sounds while it waits", paused.player.stopped)
        paused.player.pressNext() // once more changes nothing
        assertEquals(1, paused.asked.size)
        gate.complete(Unit)
        assertEquals("~a", paused.current)
        assertFalse(paused.player.wantsToPlay)
    }

    @Test fun `next on the last song does nothing with the setting off, in a station, and before the next page is here`() = runTest {
        queue.setPlayOn(false)
        start(liked(1))
        sounds()
        assertFalse(queue.goesOn)
        queue.onNext()
        assertEquals("t0", current)
        assertTrue(player.plays)
        queue.setPlayOn(true)
        stations["s"] = songs(0..0, "s")
        gate = CompletableDeferred()
        start(liked(300, loaded = 1))
        assertFalse(queue.goesOn)
        gate!!.complete(Unit)
        gate = null
        startStation("s")
        assertFalse(queue.goesOn)
    }

    @Test fun `stops waiting after ten seconds, and drops the answer that comes then`() = runTest {
        val gate = CompletableDeferred<Unit>().also { similarGate = it }
        loaded(2, "a")
        pass(60_000) // the song plays on: that is no waiting
        player.playOut()
        pass(9_900)
        assertTrue(queue.waitsForSimilar)
        pass(200)
        assertFalse(queue.waitsForSimilar)
        assertTrue(queue.over)
        assertFalse(player.wantsToPlay)
        assertEquals("the end of a list is silent", emptyList<String>(), player.problems)
        gate.complete(Unit)
        assertEquals("t0", current)
        assertEquals(listOf("t1"), coming)
    }

    @Test fun `asks a second time at the end after an error, and then stops as a list does`() = runTest {
        similarOnline = false
        start(liked(2), from = "t1")
        counts()
        counts()
        assertEquals(1, asked.size)
        player.playOut()
        assertEquals(2, asked.size)
        assertTrue(queue.over)
        assertEquals("t0", current)
        assertFalse(player.wantsToPlay)
        assertEquals(emptyList<String>(), player.problems)
        pass(60_000)
        assertEquals(2, asked.size)
        // The next end of the list asks as if nothing had happened.
        similarOnline = true
        answers("a")
        player.pressPlay()
        player.next()
        counts()
        assertEquals(3, asked.size)
        player.playOut()
        assertEquals("~a", current)
    }

    @Test fun `does not ask again at the end when there are none`() = runTest {
        start(liked(2), from = "t1")
        assertFalse(queue.noneSimilar)
        counts()
        assertTrue(queue.noneSimilar)
        assertTrue("the pages are told", player.updates > 0)
        player.playOut()
        assertEquals(1, asked.size)
        assertTrue(queue.over)
        assertFalse(queue.noneSimilar)
    }

    @Test fun `asks for more when two are left, once per song, and never loops`() = runTest {
        loaded(1, "a", "b", "c")
        similarOnline = false
        player.playOut() // a: two are left
        sounds()
        sounds()
        assertEquals(2, asked.size)
        similarOnline = true
        answers("d", "e", "f")
        player.playOut() // b
        sounds()
        counts()
        assertEquals(3, asked.size)
        assertEquals(listOf("~c", "~d", "~e", "~f"), coming)
        assertEquals(listOf("t0", "a"), asked[2].first)
        assertEquals(setOf("t0", "a", "b", "c"), asked[2].second.toSet())
        similarOnline = false
        repeat(2) { player.playOut() } // d and e
        assertEquals("~d", current)
        repeat(3) { player.playOut() }
        assertTrue(queue.over)
        assertEquals("t0", current)
        assertEquals(emptyList<String>(), coming)
        // d, e and f asked while they played, and the end asked once more.
        assertEquals(7, asked.size)
        assertEquals(listOf("Playback stopped: could not load more similar songs"), player.problems)
        assertFalse(player.wantsToPlay)
    }

    @Test fun `says that they have ended when there are no more`() = runTest {
        loaded(1, "a")
        player.playOut()
        sounds()
        assertTrue(queue.noneSimilar)
        player.playOut()
        assertTrue(queue.over)
        assertEquals(listOf("Playback stopped: there are no more similar songs"), player.problems)
    }

    @Test fun `leaves out songs that are there already, and takes nothing twice`() = runTest {
        val gate = CompletableDeferred<Unit>().also { similarGate = it }
        loaded(2, "t1", "a", "q", "a", "t0", "x", "b")
        add("q")
        queue.setBanned("x", true)
        gate.complete(Unit)
        assertEquals(listOf("+q", "~a", "~b"), coming)
    }

    // --- Queued songs ---------------------------------------------------------------------------------

    @Test fun `plays queued songs first, also those that are queued while they are asked for or play`() = runTest {
        start(liked(1))
        add("q")
        counts()
        assertEquals("a song is to come", 0, asked.size)
        player.playOut()
        assertEquals("+q", current)
        val gate = CompletableDeferred<Unit>().also { similarGate = it }
        answers("a", "b", "c", "d")
        counts()
        assertEquals(1, asked.size)
        player.playOut()
        assertTrue(queue.waitsForSimilar)
        add("r")
        assertEquals("+r", current)
        assertFalse(queue.waitsForSimilar)
        gate.complete(Unit)
        assertEquals("+r", current)
        assertEquals(listOf("~a", "~b", "~c", "~d"), coming)
        player.playOut()
        add("c") // it does not come again
        assertEquals("~a", current)
        player.playOut()
        assertEquals("+c", current)
        assertTrue(queue.beyond)
        assertEquals(listOf("~b", "~d"), coming)
        player.playOut()
        assertEquals("~b", current)
    }

    @Test fun `nothing follows songs that were queued into an empty player`() = runTest {
        add("q")
        player.pressPlay()
        counts()
        assertFalse(queue.goesOn)
        player.playOut()
        assertEquals(0, asked.size)
        assertEquals(0, player.size)
    }

    @Test fun `a similar song that is queued counts as similar`() = runTest {
        loaded()
        player.playOut()
        queue.enqueue(Song("z", "Z"), queue.shown!!)
        player.playOut()
        assertEquals(PlayedFrom(Source.SIMILAR), player.current!!.from)
        assertFalse(player.current!!.isSimilar)
        assertEquals(listOf("~b", "~c", "~d"), coming)
    }

    // --- Previous, repeat and shuffle -----------------------------------------------------------------

    @Test fun `previous goes back to the last song of the list, and next on again`() = runTest {
        loaded()
        player.playOut()
        player.previous()
        assertEquals("t1", current)
        assertFalse(queue.beyond)
        assertEquals(Source.Liked, queue.shown)
        player.next()
        assertEquals("~a", current)
        player.next()
        player.previous()
        assertEquals("~a", current)
        assertEquals(listOf("~b", "~c", "~d"), coming)
        assertEquals(1, asked.size)
    }

    @Test fun `they do not follow while the list still has songs to load, or a station`() = runTest {
        gate = CompletableDeferred()
        start(liked(3, loaded = 1))
        counts()
        assertEquals(0, asked.size)
        player.playOut()
        assertFalse(queue.waitsForSimilar)
        assertEquals(0, asked.size)
        gate!!.complete(Unit)
        gate = null
        assertEquals("t1", current)
        stations["s"] = songs(0..2, "s")
        startStation("s")
        repeat(5) { player.playOut() }
        assertEquals(0, asked.size)
    }

    @Test fun `with repeat nothing is asked, and off asks again`() = runTest {
        for (mode in listOf(Repeat.ALL, Repeat.ONE)) with(QueueHarness()) {
            queue.setPlayOn(true)
            start(liked(2), from = "t1")
            queue.repeat(mode)
            counts()
            player.playOut()
            assertEquals(0, asked.size)
            assertEquals(if (mode == Repeat.ALL) "t0'" else "t1", current)
            queue.repeat(Repeat.OFF)
            if (mode == Repeat.ALL) player.playOut()
            counts()
            assertEquals(1, asked.size)
        }
    }

    @Test fun `repeat one ends the list when next is pressed on its last song`() = runTest {
        loaded()
        queue.repeat(Repeat.ONE)
        assertEquals(emptyList<String>(), coming)
        assertTrue(queue.goesOn)
        player.pressNext()
        assertTrue(queue.over)
        assertEquals("t0", current)
        assertEquals(1, asked.size)
    }

    @Test fun `repeat all near the end starts the list again, and what was loaded is not played`() = runTest {
        loaded()
        queue.repeat(Repeat.ALL)
        assertEquals(listOf("t0'", "t1'"), coming)
        queue.repeat(Repeat.OFF)
        assertEquals(listOf("~a", "~b", "~c", "~d"), coming)
        queue.repeat(Repeat.ALL)
        player.playOut()
        assertEquals("t0'", current)
        queue.repeat(Repeat.OFF)
        assertEquals(listOf("t1'"), coming)
        assertEquals(1, asked.size)
    }

    @Test fun `repeat all while similar songs play starts the list again after this one`() = runTest {
        loaded()
        player.playOut()
        add("q")
        queue.repeat(Repeat.ALL)
        assertEquals(listOf("+q", "t0'", "t1'"), coming)
        sounds()
        repeat(2) { player.playOut() }
        assertEquals("t0'", current)
        assertFalse(queue.beyond)
        assertEquals(1, asked.size)
        assertTrue("no similar song is left before it", player.items.none { it.isSimilar })
        queue.repeat(Repeat.OFF)
        answers("e")
        player.playOut()
        counts()
        assertEquals(listOf("~e"), coming)
    }

    @Test fun `repeat all while similar songs play works after a restart, for a list that was resumed in the middle`() = runTest {
        start(liked(300), from = "t290")
        repeat(9) { player.playOut() }
        answers("a", "b", "c", "d")
        counts()
        player.playOut()
        val later = restarted()
        later.queue.setPlayOn(true)
        later.resume(savedPoint())
        later.sounds()
        later.queue.repeat(Repeat.ALL)
        assertEquals((0 until 100).map { "t$it'" }, later.coming)
        later.player.playOut()
        assertEquals("t0'", later.current)
    }

    @Test fun `repeat one while similar songs play repeats this one, and next goes on`() = runTest {
        loaded()
        player.playOut()
        queue.repeat(Repeat.ONE)
        player.playOut()
        assertEquals("~a", current)
        assertEquals(listOf("~b", "~c", "~d"), coming)
        player.pressNext()
        assertEquals("~b", current)
    }

    @Test fun `repeat all while the player waits starts the list at once, and repeat one ends it`() = runTest {
        val gate = CompletableDeferred<Unit>().also { similarGate = it }
        loaded(2, "a")
        player.playOut()
        queue.repeat(Repeat.ALL)
        assertEquals("t0'", current)
        assertTrue(player.plays)
        gate.complete(Unit)
        assertEquals(listOf("t1'"), coming.take(1))
        assertTrue(coming.none { it.startsWith("~") })

        val other = QueueHarness().apply { queue.setPlayOn(true) }
        other.similarGate = CompletableDeferred()
        other.loaded(2, "a")
        other.player.playOut()
        other.queue.repeat(Repeat.ONE)
        assertFalse(other.queue.waitsForSimilar)
        assertTrue(other.queue.over)
    }

    @Test fun `they stay behind a list that is shuffled or put in order`() = runTest {
        loaded(3)
        player.previous()
        player.previous()
        queue.shuffle(true)
        assertEquals(setOf("t1", "t2"), coming.take(2).toSet())
        assertEquals(listOf("~a", "~b", "~c", "~d"), coming.drop(2))
        queue.shuffle(false)
        assertEquals(listOf("t1", "t2", "~a", "~b", "~c", "~d"), coming)
        repeat(4) { player.playOut() }
        assertEquals("~b", current)
        for (on in listOf(true, false)) {
            queue.shuffle(on)
            assertEquals("~b", current)
            assertEquals(listOf("~c", "~d"), coming)
        }
        player.previous()
        player.previous()
        assertEquals("t2", current)
    }

    @Test fun `a shuffled list plays each song once, also when shuffle is switched off behind it`() = runTest {
        answers("a", "b", "c", "d")
        start(liked(30), shuffle = true)
        val list = List(30) { player.current!!.trackId.also { player.playOut() } }
        assertEquals((0 until 30).map { "t$it" }.toSet(), list.toSet())
        assertEquals("~a", current)
        queue.shuffle(false)
        assertEquals(listOf("~b", "~c", "~d"), coming)
        player.playOut()
        assertEquals("~b", current)
        queue.setPlayOn(false)
        player.playOut()
        assertTrue(queue.over)
        assertEquals("t0", current)
    }

    // --- The setting ----------------------------------------------------------------------------------

    @Test fun `switched off takes away what was loaded, and on asks for new ones`() = runTest {
        loaded()
        queue.setPlayOn(false)
        assertEquals(emptyList<String>(), coming)
        counts()
        assertEquals(1, asked.size)
        answers("e")
        queue.setPlayOn(true)
        assertEquals(emptyList<String>(), coming)
        counts()
        assertEquals(listOf("~e"), coming)
        queue.setPlayOn(false)
        player.playOut()
        assertTrue(queue.over)
    }

    @Test fun `switched off drops an answer that is on its way`() = runTest {
        val gate = CompletableDeferred<Unit>().also { similarGate = it }
        loaded(2, "a")
        queue.setPlayOn(false)
        gate.complete(Unit)
        queue.setPlayOn(true)
        assertEquals(emptyList<String>(), coming)
    }

    @Test fun `switched off lets the similar song that plays end, and then the list is over`() = runTest {
        loaded()
        player.playOut()
        queue.setPlayOn(false)
        assertEquals("~a", current)
        assertTrue(player.plays)
        assertEquals(emptyList<String>(), coming)
        player.playOut()
        assertTrue(queue.over)
        assertEquals("t0", current)
        assertEquals("the user did it", emptyList<String>(), player.problems)
    }

    @Test fun `switched off ends a list that waits for them`() = runTest {
        similarGate = CompletableDeferred()
        loaded(2, "a")
        player.playOut()
        queue.setPlayOn(false)
        assertTrue(queue.over)
        assertFalse(player.wantsToPlay)
        assertFalse(queue.waitsForSimilar)
    }

    @Test fun `without the setting a list ends as it did before`() = runTest {
        queue.setPlayOn(false)
        start(liked(2), from = "t1")
        counts()
        player.playOut()
        assertEquals(0, asked.size)
        assertTrue(queue.over)
        assertEquals("t0", current)
        assertEquals(0, player.waits)
    }

    // --- Bans and songs that cannot be played ------------------------------------------------------------

    @Test fun `a ban goes on to the next similar song`() = runTest {
        loaded()
        player.playOut()
        queue.ban("b")
        assertEquals(listOf("~c", "~d"), coming)
        queue.ban("a")
        assertEquals("~c", current)
        assertTrue(queue.beyond)
        queue.ban("t0")
        assertEquals("~c", current)
        player.previous()
        assertEquals("t1", current)
        assertEquals(1, asked.size)
    }

    @Test fun `a ban goes on to the next similar song with repeat one too`() = runTest {
        loaded()
        player.playOut()
        queue.repeat(Repeat.ONE)
        queue.ban("a")
        assertEquals("~b", current)
        assertEquals(listOf("~c", "~d"), coming)
    }

    @Test fun `a ban of the last similar song asks for more, without it`() = runTest {
        loaded(1, "a")
        answers("a", "e")
        player.playOut()
        queue.ban("a")
        assertEquals("~e", current)
        assertEquals(listOf("t0"), asked.last().first)
    }

    @Test fun `goes on when the only song of the list is banned, and then the player is empty`() = runTest {
        loaded(1, "a", "b")
        player.playOut()
        queue.ban("t0")
        assertEquals("~a", current)
        assertEquals(0, player.index)
        queue.setPlayOn(false)
        player.playOut()
        assertEquals(0, player.size)
        assertFalse(player.wantsToPlay)
        assertFalse(queue.waitsForSimilar)
    }

    @Test fun `leaves an empty player when the only song is banned and nothing is loaded`() = runTest {
        val gate = CompletableDeferred<Unit>().also { similarGate = it }
        loaded(1, "a")
        player.playOut()
        queue.ban("t0")
        assertEquals(0, player.size)
        assertFalse(queue.waitsForSimilar)
        gate.complete(Unit)
        assertEquals(0, player.size)
    }

    @Test fun `stops after three in a row that cannot be played, and asks for no more`() = runTest {
        loaded(1, "a", "b", "c", "d", "e", "f")
        player.playOut()
        repeat(3) { queue.onUnplayable() }
        assertEquals(listOf("Playback stopped: several songs in a row could not be played."), player.problems)
        assertFalse(player.wantsToPlay)
        assertEquals(1, asked.size)
    }

    @Test fun `a last song that cannot be played goes on when something was heard before, or says so`() = runTest {
        answers("a")
        start(liked(2))
        counts()
        player.next()
        queue.onUnplayable()
        assertEquals("~a", current)
        assertEquals(emptyList<String>(), player.problems)

        val silent = QueueHarness().apply { queue.setPlayOn(true) }
        silent.start(silent.liked(1))
        silent.queue.onUnplayable()
        assertEquals(0, silent.asked.size)
        assertEquals(listOf("The last song could not be played."), silent.player.problems)
    }

    // --- Late answers ---------------------------------------------------------------------------------

    @Test fun `drops an answer for a list that was replaced, also by itself, and after signing out`() = runTest {
        val gate = CompletableDeferred<Unit>().also { similarGate = it }
        loaded(1, "old")
        start(liked(1))
        assertEquals(1, asked.size)
        gate.complete(Unit)
        assertEquals(emptyList<String>(), coming)

        val late = CompletableDeferred<Unit>().also { similarGate = it }
        answers("old")
        counts()
        player.playOut()
        assertTrue(queue.waitsForSimilar)
        queue.clear()
        player.items.clear()
        assertFalse(queue.waitsForSimilar)
        assertFalse(queue.goesOn)
        late.complete(Unit)
        pass(20_000)
        assertEquals(0, player.size)
        assertEquals(emptyList<String>(), player.problems)
    }

    // --- After Android ended the app --------------------------------------------------------------------

    @Test fun `comes back during the last song, with what was found`() = runTest {
        loaded()
        val later = restarted()
        later.queue.setPlayOn(true)
        later.show(savedPoint(positionMs = 5_000))
        assertEquals("t1", later.current)
        assertEquals(listOf("~a", "~b", "~c", "~d"), later.coming)
        later.counts()
        assertEquals(0, later.asked.size)
        // With the setting off nothing of it is left.
        val off = restarted()
        off.show(savedPoint())
        assertEquals(emptyList<String>(), off.coming)
    }

    @Test fun `comes back in a similar song, at its position`() = runTest {
        start(liked(120), from = "t100")
        repeat(19) { player.playOut() }
        answers("a", "b", "c", "d")
        counts()
        repeat(2) { player.playOut() }
        val point = savedPoint(positionMs = 7_000)
        assertEquals("b", point.song().id)
        assertEquals(7_000L, point.startMs)
        assertEquals(Source.similar(Source.Liked, "Liked songs"), point.playedFrom)
        // An older app reads the rest: the list at its last song, from the start.
        assertEquals("t119", point.trackId)
        assertEquals("Song 119", point.title)
        assertEquals("t119", point.list!!.row)
        assertEquals(119, point.list!!.place)
        assertEquals(0L, point.positionMs)
        assertFalse(point.list!!.over)

        val later = restarted()
        later.queue.setPlayOn(true)
        later.resume(point)
        assertEquals("~b", later.current)
        assertTrue(later.queue.beyond)
        assertEquals("Similar to Liked songs", later.queue.shown!!.name)
        assertEquals(listOf("~c", "~d"), later.coming)
        assertEquals(listOf("t118", "t119", "~a"), later.player.items.take(later.player.index).map { it.name }.takeLast(3))
        later.sounds()
        assertEquals("the songs it goes by are kept", listOf("t116", "t117", "t118", "t119", "a"), later.asked.single().first)
        later.answers("e")
        later.player.playOut()
        later.sounds()
        assertEquals(listOf("~d", "~e"), later.coming)
        // It is saved the same way again.
        assertEquals("t119", later.savedPoint().trackId)
        assertEquals("c", later.savedPoint().song().id)
    }

    @Test fun `is saved while the list is not read again yet, and goes on without it`() = runTest {
        loaded()
        player.playOut()
        val point = savedPoint(positionMs = 7_000)
        val later = restarted()
        later.queue.setPlayOn(true)
        later.online = false
        later.resume(point)
        val again = later.savedPoint(positionMs = 9_000)
        assertEquals(point.copy(beyond = Beyond(point.beyond!!.song, 9_000)), again)
        assertEquals(listOf("~b", "~c", "~d"), later.coming)
        later.player.playOut()
        assertEquals("~b", later.current)
        assertEquals("b", later.savedPoint().song().id)
        assertEquals("t1", later.savedPoint().trackId)
    }

    @Test fun `comes back in a queued song between similar ones`() = runTest {
        loaded()
        player.playOut()
        add("q")
        player.playOut()
        val point = savedPoint(positionMs = 3_000)
        assertEquals("q", point.song().id)
        assertEquals(3_000L, point.startMs)
        val later = restarted()
        later.queue.setPlayOn(true)
        later.resume(point)
        assertEquals("+q", later.current)
        assertTrue(later.queue.beyond)
        assertEquals(listOf("~b", "~c", "~d"), later.coming)
        later.player.previous()
        assertEquals("~a", later.current)
    }

    @Test fun `comes back while it waited, and waits again`() = runTest {
        similarGate = CompletableDeferred()
        loaded(2, "a")
        player.playOut()
        val point = savedPoint(positionMs = 200_000)
        assertEquals("t1", point.song().id)
        val later = restarted()
        later.queue.setPlayOn(true)
        later.answers("b")
        later.resume(point)
        later.player.playAfterStop() // it is over at once
        assertEquals(listOf("t1"), later.asked.single().first)
        assertEquals("~b", later.current)
    }

    @Test fun `songs that were banned while the app was gone do not play`() = runTest {
        loaded()
        player.playOut()
        bans += listOf("a", "c")
        val later = restarted()
        later.queue.setPlayOn(true)
        later.resume(savedPoint())
        assertEquals("~b", later.current)
        assertEquals(listOf("~d"), later.coming)
    }

    @Test fun `only a part of many similar songs is saved`() = runTest {
        loaded(1, *Array(20) { "a$it" })
        for (n in 1..9) {
            answers(*Array(20) { "b$n-$it" })
            repeat(20) { player.playOut() }
        }
        val saved = queue.similarSongs!!
        assertTrue("${saved.songs.size}", saved.songs.size <= 50 + 25)
        assertTrue(savedPoint().song().id in saved.songs.map { it.id })
        queue.shuffle(false)
        start(liked(1))
        assertNull(queue.similarSongs)
    }

    @Test fun `a song that was found by search gives its title`() = runTest {
        val search = Source.search("dire")
        answers("a")
        start(list(search, listOf(Song("x", "Sultans of Swing"))))
        player.playOut()
        assertEquals("Similar to Sultans of Swing", queue.shown!!.name)
        assertEquals(search, queue.shown!!.after)
        val later = restarted()
        later.queue.setPlayOn(true)
        later.resume(savedPoint())
        assertEquals("Similar to Sultans of Swing", later.queue.shown!!.name)
        later.queue.setPlayOn(false)
        later.player.playOut()
        assertEquals("x", later.current)
        assertTrue(later.queue.over)
    }

    @Test fun `Up next can name them before they are asked for, and knows whether the list goes on`() = runTest {
        start(liked(400, loaded = 200))
        assertEquals("Similar to Liked songs" to true, queue.similarName to queue.hasMore)
        assertEquals(Source.Liked, queue.shown)
        start(liked(2))
        assertEquals(false, queue.hasMore)
        // Also shown again after a restart, before the list was read.
        answers("a")
        counts()
        player.playOut()
        val later = restarted()
        later.queue.setPlayOn(true)
        later.show(savedPoint())
        assertEquals("Similar to Liked songs", later.queue.similarName)
        // A station has none, and always goes on.
        stations["s"] = listOf(Song("a", "A"))
        startStation("s")
        assertEquals(null to true, queue.similarName to queue.hasMore)
    }

    // --- A station from the song that plays ----------------------------------------------------------------

    private fun QueueHarness.station(vararg ids: String) {
        stations["new"] = ids.map { Song(it, "Song $it") }
    }

    private suspend fun QueueHarness.make(song: String, copy: String? = song) = queue.startSongStation(song) { "new" to copy }

    @Test fun `the song that plays goes on as the first of its station`() = runTest {
        station("t1", "x", "y", "z", "u", "v")
        start(liked(3), from = "t1")
        add("q")
        sounds()
        val item = player.current
        val heard = player.heard.size
        assertEquals(SongStart.PLAYS_ON, make("t1"))
        assertEquals("the same item", item, player.current)
        assertEquals("nothing was started", heard, player.heard.size)
        assertEquals(emptyList<EndReason>(), player.ends)
        assertEquals(0, player.index)
        assertEquals(listOf("+q", "x", "y", "z", "u", "v"), coming)
        assertEquals(Source.station("new"), queue.source)
        assertEquals(Source.station("new"), queue.shown)
        assertEquals(PlayedFrom(Source.LIKED), player.current!!.from)
        repeat(2) { player.playOut() }
        assertEquals(PlayedFrom(Source.STATION, "new"), player.current!!.from)
        assertEquals(0, asked.size)
    }

    @Test fun `a similar song can be made a station, also paused, and by another copy of it`() = runTest {
        station("other", "a", "x", "y", "z", "u")
        loaded()
        player.playOut()
        player.pause()
        assertEquals(SongStart.PLAYS_ON, make("a", copy = "other"))
        assertEquals("~a", current)
        assertTrue(player.plays)
        assertFalse(queue.beyond)
        assertEquals(listOf("x", "y", "z", "u"), coming)
        assertEquals(PlayedFrom(Source.SIMILAR), player.current!!.from)
        assertNull(queue.similarSongs)
    }

    @Test fun `another song starts the station from its first song`() = runTest {
        station("x", "y")
        start(liked(3))
        assertEquals(SongStart.STARTED, make("x"))
        assertEquals("x", current)
        assertTrue(player.plays)
        assertEquals(SongStart.PLAYING, make("x"))
        assertEquals("x", current)
    }

    @Test fun `what played goes on when the station cannot start, or something else was started`() = runTest {
        station("x", "y")
        start(liked(3))
        val failed = runCatching { queue.startSongStation("x") { throw IOException("not analysed") } }
        assertEquals("not analysed", failed.exceptionOrNull()?.message)
        station()
        assertEquals(SongStart.EMPTY, make("x"))
        assertEquals("t0", current)
        assertEquals(listOf("t1", "t2"), coming)
        assertTrue(player.plays)

        station("x", "y")
        val waiting = CompletableDeferred<Unit>()
        val late = startSong("x") { waiting.await() }
        start(liked(2))
        waiting.complete(Unit)
        assertTrue(late.isCancelled)
        assertEquals("t0", current)
    }

    private fun QueueHarness.startSong(song: String, first: suspend () -> Unit = {}) =
        scope.async { queue.startSongStation(song) { first(); "new" to song } }

    @Test fun `a small station asks for more behind the song that plays on`() = runTest {
        station("t0", "x")
        start(liked(1))
        assertEquals(SongStart.PLAYS_ON, make("t0"))
        assertEquals("x", coming.first())
        assertEquals("t0", coming[1])
        assertEquals("station new", requests.last())
    }

    // --- Everything at once ------------------------------------------------------------------------------

    @Test fun `whatever the user does, the player has the queued songs, then the list, then similar ones`() = runTest {
        repeat(400) { seed ->
            val random = Random(seed)
            var h = QueueHarness().apply { queue.setPlayOn(true) }
            var added = 0
            var found = 0
            val did = mutableListOf<String>()
            h.stations["s"] = h.songs(0..20, "s")
            repeat(90) {
                with(h) {
                    if (similar.isEmpty() && random.nextInt(3) > 0) similar.add(List(random.nextInt(1, 8)) { Song("n${found++}", "N") })
                    val keys = queue.queued.map { it.key }
                    val what = random.nextInt(100)
                    did += "$what"
                    when {
                        what < 5 -> start(liked(random.nextInt(1, 6)), shuffle = random.nextInt(4) == 0)
                        what < 7 -> start(liked(230, loaded = 200), from = "t199")
                        what < 8 -> startStation("s")
                        what < 14 -> queue.enqueue(Song("q${added++}", "Q"), Source.Liked, first = random.nextBoolean())
                        what < 17 -> queue.enqueue(Song("n${random.nextInt(found + 1)}", "N"), queue.shown ?: Source.Liked)
                        what < 19 -> keys.randomOrNull(random)?.let(queue::dequeue)
                        what < 22 -> queue.shuffle(random.nextBoolean())
                        what < 28 -> queue.repeat(Repeat.entries.random(random))
                        what < 31 -> player.current?.let { queue.ban(it.trackId) }
                        what < 33 -> queue.setBanned("n${random.nextInt(found + 1)}", true)
                        what < 36 -> queue.onUnplayable()
                        what < 40 -> similarGate = if (similarGate == null) CompletableDeferred() else { similarGate!!.complete(Unit); null }
                        what < 42 -> similarOnline = !similarOnline
                        what < 43 -> online = !online
                        what < 46 -> queue.setPlayOn(!queue.playOn)
                        what < 47 -> pass(11_000)
                        what < 54 -> if (player.index > 0) player.previous()
                        what < 60 -> player.pressNext()
                        what < 63 -> if (player.size > 0 && !player.ended && queue.source != null) {
                            val point = savedPoint()
                            // Of a song that was just banned the service saves nothing.
                            if (point.list == null && point.stationId == null && point.key == null) return@repeat
                            val before = player.current!!
                            val on = queue.playOn
                            val queued = queue.queued
                            val repeat = queue.repeat
                            h = restarted().also { new ->
                                new.queue.setPlayOn(on)
                                new.queue.restore(queued, repeat)
                                new.resume(point)
                            }
                            assertEquals("seed $seed after $did: $point", before.trackId, h.player.current?.trackId)
                        }
                        else -> if (player.plays) player.playOut() else if (player.size > 0 && !queue.waitsForSimilar) { player.play(); player.goTo(player.index) }
                    }
                }
                with(h) {
                    val where = "seed $seed after $did: ${player.items.map { it.name }} at ${player.index}"
                    val coming = player.items.drop(player.index + 1)
                    val kinds = coming.map { if (it.key != null) 0 else if (it.isSimilar) 2 else 1 }
                    assertEquals(where, kinds.sorted(), kinds)
                    if (coming.any { it.isSimilar }) {
                        assertTrue(where, queue.playOn && queue.repeat != Repeat.ALL)
                    }
                    val ids = player.items.filter { it.isSimilar }.map { it.trackId }
                    assertEquals(where, ids.distinct(), ids)
                    assertEquals(where, queue.queued.map { it.key }, coming.mapNotNull { it.key })
                    if (queue.waitsForSimilar) assertTrue(where, queue.playOn && player.index + 1 == player.size)
                    assertFalse(where, queue.waitsForSimilar && queue.over)
                }
            }
        }
    }
}
