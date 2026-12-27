package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.api.models.Listen.EndReason
import io.github.felixclements.ownwave.data.ListPoint
import io.github.felixclements.ownwave.data.ResumePoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * What plays after what, with a player that acts like ExoPlayer: it says so when it goes to another
 * item and when it has run out of them, also when that is because an item was removed.
 */
class PlaybackQueueTest {
    private class FakePlayer : QueuePlayer {
        lateinit var queue: PlaybackQueue
        val items = mutableListOf<MediaIds.TrackRef>()
        override var index = 0
        override var ended = false
        override var wantsToPlay = false
        var stopped = false

        /** Every song that became the current one, by its row. */
        val heard = mutableListOf<String>()
        val ends = mutableListOf<EndReason>()
        val problems = mutableListOf<String>()
        var rounds = 0
        var waits = 0
        var mostItems = 0

        override val size get() = items.size
        val current get() = items.getOrNull(index)
        val rows get() = items.map { it.row ?: it.trackId }
        val plays get() = wantsToPlay && !ended && !stopped && items.isNotEmpty()

        override fun trackAt(index: Int) = items.getOrNull(index)

        private fun refs(songs: List<Song>, source: Source) = songs.map { MediaIds.parseTrack(MediaIds.track(it, source))!! }

        private fun moved() {
            current?.let { heard += it.row ?: it.trackId }
            queue.fill()
        }

        override fun set(songs: List<Song>, source: Source, index: Int) {
            items.clear()
            items += refs(songs, source)
            this.index = index
            ended = false
            stopped = false
            mostItems = maxOf(mostItems, size)
            moved()
        }

        override fun add(at: Int, songs: List<Song>, source: Source) {
            items.addAll(at, refs(songs, source))
            if (at <= index && size > songs.size) index += songs.size
        }

        override fun remove(index: Int) {
            items.removeAt(index)
            when {
                index < this.index -> this.index--
                index == this.index && this.index == size -> {
                    this.index = maxOf(0, size - 1)
                    ended = true
                    queue.onEnded()
                }
                index == this.index -> moved()
            }
        }

        override fun goTo(index: Int) {
            this.index = index
            ended = false
            stopped = false
            moved()
        }

        override fun play() {
            wantsToPlay = true
        }

        override fun pause() {
            wantsToPlay = false
        }

        override fun stop() {
            stopped = true
        }

        override fun clear() {
            items.clear()
            index = 0
        }

        override fun started() {
            rounds = 0
        }

        override fun newRound() {
            rounds++
        }

        override fun loaded(songs: List<Song>) = Unit
        override fun endListen(reason: EndReason) {
            ends += reason
        }

        override fun waiting() {
            waits++
        }

        override fun problem(message: String) {
            problems += message
        }

        /** The current song plays to its end. */
        fun playOut() {
            queue.onHeard()
            if (index + 1 < size) {
                index++
                moved()
            } else {
                ended = true
                queue.onEnded()
            }
        }

        fun previous() {
            index--
            moved()
        }

        /** The play button after the player had stopped: it loads the song again, which is over at once. */
        fun playAfterStop() {
            wantsToPlay = true
            stopped = false
            ended = true
            queue.onEnded()
        }
    }

    private val player = FakePlayer()
    private val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())

    /** What the server has, by source. */
    private val lists = HashMap<Source, MutableList<Song>>()
    private val stations = HashMap<String, List<Song>>()

    /** The requests: "liked 100+200" or "station s1". */
    private val requests = mutableListOf<String>()
    private var online = true

    /** When set, a request waits for it. */
    private var gate: CompletableDeferred<Unit>? = null

    private suspend fun <T> answer(request: String, value: () -> T): Result<T> {
        requests += request
        gate?.await()
        return if (online) Result.success(value()) else Result.failure(IOException("offline"))
    }

    private val queue = PlaybackQueue(
        player,
        scope,
        loadStation = { id -> answer("station $id") { stations.getValue(id) } },
        loadPage = { source, offset, limit ->
            answer("${source.type} $offset+$limit") {
                val all = lists[source].orEmpty()
                val songs = all.drop(offset).take(limit)
                if (source.type in listOf(Source.ARTIST, Source.PLAYLIST)) {
                    SongPage(all.toList(), 0, all.size, more = false)
                } else {
                    SongPage(songs, offset, offset + songs.size, more = offset + songs.size < all.size)
                }
            }
        },
        newSeed = { 42 },
    ).also { player.queue = it }

    private fun songs(range: IntRange, prefix: String = "t") = range.map { Song("$prefix$it", "Song $it") }

    /** Puts a list on the server; its page has loaded the first [loaded] rows. */
    private fun list(source: Source, songs: List<Song>, loaded: Int = songs.size): SongList {
        lists[source] = songs.toMutableList()
        return SongList(source, SongPage(songs.take(loaded), 0, minOf(loaded, songs.size), more = loaded < songs.size))
    }

    private fun liked(count: Int, loaded: Int = count) = list(Source.Liked, songs(0 until count), loaded)

    private fun start(list: SongList, from: String? = null, shuffle: Boolean = false): Deferred<String?> =
        scope.async { queue.startList(ListStart(list, from, shuffle)) }

    /** What the service does when a controller plays a station: Media3 sets what comes back. */
    private fun startStation(id: String): Deferred<Unit> = scope.async {
        val songs = queue.startStation(id)
        player.set(songs, Source.station(id), 0)
        player.play()
    }

    /** What the service and Media3 do for the play button of a headset. */
    private fun resume(point: ResumePoint): Deferred<Unit> = scope.async {
        val p = queue.resume { point }!!
        player.set(listOf(Song(p.trackId, p.title.orEmpty(), row = p.list?.row ?: p.trackId)), p.list?.source ?: Source.station(p.stationId!!), 0)
        player.play()
    }

    private fun savedPoint(): ResumePoint {
        val ref = player.current!!
        return ResumePoint(ref.stationId, ref.trackId, "T", null, null, null, 0, list = ref.row?.let(queue::listPoint))
    }

    /** As after the process was killed. */
    private fun restarted() = PlaybackQueueTest().also {
        it.lists += lists
        it.stations += stations
        it.online = online
    }

    // --- A list plays to its end ------------------------------------------------------------------

    @Test fun `a list plays from the picked song to its end, then waits at its first song`() = runTest {
        start(liked(6), from = "t2")
        repeat(3) { player.playOut() }
        assertEquals(listOf("t2", "t3", "t4", "t5"), player.heard)
        assertTrue(player.plays)
        player.playOut()
        assertEquals("t0", player.current!!.row)
        assertFalse(player.wantsToPlay)
        assertFalse(player.ended)
        // Play starts it again, and its songs count again.
        assertEquals(1, player.rounds)
        player.play()
        player.playOut()
        assertEquals("t1", player.current!!.row)
        assertEquals(emptyList<String>(), requests)
        assertEquals(emptyList<String>(), player.problems)
    }

    @Test fun `a list never becomes a station, also one with fewer songs than a station keeps ready`() = runTest {
        stations["s"] = songs(0..9, "s")
        startStation("s")
        requests.clear()
        start(liked(2))
        repeat(5) { player.playOut() }
        assertEquals(emptyList<String>(), requests)
        assertEquals(setOf("t0", "t1"), player.rows.toSet())
    }

    @Test fun `a search result plays alone and goes back to itself`() = runTest {
        start(SongList.whole(Source.search("x"), songs(5..5)))
        player.playOut()
        assertEquals(listOf("t5"), player.rows)
        assertFalse(player.wantsToPlay)
        assertEquals(1, player.rounds)
        assertEquals(PlayedFrom("search"), player.current!!.from)
        assertEquals(emptyList<String>(), requests)
    }

    @Test fun `a list of thousands that starts far down gives the player only a part of it`() = runTest {
        start(liked(5000, loaded = 3100), from = "t3000")
        assertEquals("t3000", player.current!!.row)
        assertTrue("${player.mostItems} items at once", player.mostItems <= 200)
        repeat(1999) { player.playOut() }
        assertEquals((3000..4999).map { "t$it" }, player.heard)
        player.playOut()
        assertEquals("t0", player.current!!.row)
        assertTrue(player.size <= 200)
        assertEquals(10, requests.size)
        assertTrue(requests.all { it.endsWith("+200") })
    }

    @Test fun `going back leads to the songs before the part the player had`() = runTest {
        start(liked(1000), from = "t500")
        repeat(500) { player.previous() }
        assertEquals((500 downTo 0).map { "t$it" }, player.heard)
    }

    // --- Pages ------------------------------------------------------------------------------------

    @Test fun `reads the next page before the songs run out, and no more than it needs`() = runTest {
        start(liked(450, loaded = 100))
        assertEquals(emptyList<String>(), requests)
        repeat(96) { player.playOut() }
        assertEquals(emptyList<String>(), requests)
        player.playOut() // two are left
        assertEquals(listOf("liked 100+200"), requests)
        repeat(352) { player.playOut() }
        assertEquals((0..449).map { "t$it" }, player.heard)
        assertEquals(listOf("liked 100+200", "liked 300+200"), requests)
        assertEquals(0, player.waits)
    }

    @Test fun `songs that are added or removed meanwhile do not make one play twice`() = runTest {
        start(liked(300, loaded = 100))
        lists[Source.Liked]!!.addAll(0, songs(0..4, "new"))
        repeat(299) { player.playOut() }
        assertEquals((0..299).map { "t$it" }, player.heard)
    }

    @Test fun `a page that fails is asked for again at the next song`() = runTest {
        start(liked(105, loaded = 100), from = "t96")
        online = false
        player.playOut()
        assertEquals(1, requests.size)
        assertTrue(player.plays)
        online = true
        player.playOut()
        assertEquals(2, requests.size)
        repeat(6) { player.playOut() }
        assertEquals("t104", player.current!!.row)
        assertEquals(emptyList<String>(), player.problems)
    }

    @Test fun `when the songs run out without the next page it says so, and play asks again`() = runTest {
        online = false
        start(liked(105, loaded = 100), from = "t99")
        player.playOut()
        assertFalse(player.wantsToPlay)
        assertEquals("t99", player.current!!.row)
        assertEquals(1, player.problems.size)
        // The server is still away: once more, not again and again.
        val asked = requests.size
        player.playAfterStop()
        assertEquals(asked + 1, requests.size)
        assertEquals(2, player.problems.size)
        online = true
        player.playAfterStop()
        assertTrue(player.plays)
        assertEquals("t100", player.current!!.row)
    }

    @Test fun `when the songs run out while a page loads it goes on once that is here`() = runTest {
        gate = CompletableDeferred()
        start(liked(105, loaded = 100), from = "t99")
        player.playOut()
        assertEquals(1, player.waits)
        assertEquals("t99", player.current!!.row)
        gate!!.complete(Unit)
        assertEquals("t100", player.current!!.row)
        assertTrue(player.plays)
        assertEquals(1, requests.size)
    }

    @Test fun `when the last page turns out to be empty the list is over`() = runTest {
        gate = CompletableDeferred()
        start(liked(100, loaded = 99), from = "t98")
        lists[Source.Liked]!!.removeLast()
        player.playOut()
        gate!!.complete(Unit)
        assertEquals("t0", player.current!!.row)
        assertFalse(player.wantsToPlay)
        assertEquals(emptyList<String>(), player.problems)
    }

    @Test fun `pausing while it waits for a page keeps it paused`() = runTest {
        gate = CompletableDeferred()
        start(liked(105, loaded = 100), from = "t99")
        player.playOut()
        player.pause()
        gate!!.complete(Unit)
        assertEquals("t100", player.current!!.row)
        assertFalse(player.wantsToPlay)
    }

    // --- Switching --------------------------------------------------------------------------------

    @Test fun `a station that answers late does not replace the list started meanwhile`() = runTest {
        stations["s"] = songs(0..9, "s")
        gate = CompletableDeferred()
        val station = startStation("s")
        gate!!.let { late ->
            gate = null
            start(liked(5))
            // Given up at once, or the player would not take the next command.
            assertTrue(station.isCancelled)
            late.complete(Unit)
        }
        assertEquals((0..4).map { "t$it" }, player.rows)
        assertEquals(Source.Liked, queue.source)
    }

    @Test fun `a list that answers late does not replace the station started meanwhile`() = runTest {
        stations["s"] = songs(0..9, "s")
        val late = CompletableDeferred<Unit>().also { gate = it }
        val list = start(liked(300, loaded = 100), shuffle = true)
        gate = null
        startStation("s")
        late.complete(Unit)
        assertTrue(list.isCancelled)
        assertEquals("s", queue.source!!.id)
        assertEquals((0..9).map { "s$it" }, player.rows)
    }

    @Test fun `a station that answers late does not replace another station or itself`() = runTest {
        stations["s"] = songs(0..9, "s")
        stations["r"] = songs(0..9, "r")
        val late = CompletableDeferred<Unit>().also { gate = it }
        startStation("s")
        gate = null
        startStation("r")
        late.complete(Unit)
        assertEquals("r0", player.current!!.trackId)
        assertEquals("r", queue.source!!.id)
    }

    @Test fun `a page of a list does not go into the station, the other list or the same list started again`() = runTest {
        stations["s"] = songs(0..9, "s")
        val other = list(Source.artist("a", "A"), songs(0..9, "a"))
        for (next in listOf<() -> Unit>({ startStation("s") }, { start(other) }, { start(liked(500, loaded = 100)) })) {
            val late = CompletableDeferred<Unit>().also { gate = it }
            start(liked(500, loaded = 100), from = "t99")
            gate = null
            next()
            val before = player.rows
            late.complete(Unit)
            assertEquals(before, player.rows)
        }
        // The list that was started again asks for its own pages.
        requests.clear()
        repeat(97) { player.playOut() }
        assertEquals(listOf("liked 100+200"), requests)
        assertEquals("t100", player.rows[100])
    }

    @Test fun `a refill does not go into a list, or into the same station started again`() = runTest {
        stations["s"] = songs(0..1, "s")
        for (next in listOf<() -> Unit>({ start(liked(5)) }, { startStation("s") })) {
            gate = null
            startStation("s")
            // Each song asks for more of a station that is this small.
            val late = CompletableDeferred<Unit>().also { gate = it }
            player.playOut()
            gate = CompletableDeferred()
            stations["s"] = songs(5..6, "s")
            gate = null
            stations["s"] = songs(0..1, "s")
            next()
            val before = player.rows
            stations["s"] = songs(8..9, "s")
            late.complete(Unit)
            assertEquals(before, player.rows)
            stations["s"] = songs(0..1, "s")
        }
    }

    @Test fun `what cannot be started leaves alone what plays, with its pages`() = runTest {
        start(liked(300, loaded = 100), from = "t90")
        online = false
        val failed = start(list(Source.playlist("p", "P"), songs(0..300, "p"), loaded = 0))
        assertEquals("offline", failed.await())
        stations["s"] = emptyList()
        assertTrue(runCatching { startStation("s").await() }.exceptionOrNull() is IOException)
        assertEquals(Source.Liked, queue.source)
        online = true
        repeat(12) { player.playOut() }
        assertEquals("t102", player.current!!.row)
        assertEquals("There is nothing to play here.", start(list(Source.Recent, emptyList())).await())
    }

    @Test fun `after a list a station plays and refills as before`() = runTest {
        stations["s"] = songs(0..199, "s")
        start(liked(5))
        startStation("s")
        repeat(196) { player.playOut() }
        assertEquals(1, requests.size)
        stations["s"] = songs(200..399, "s")
        player.playOut()
        assertEquals(listOf("station s", "station s"), requests)
        assertEquals("s200", player.rows[200])
    }

    @Test fun `a station that ran out goes on once it is refilled`() = runTest {
        stations["s"] = songs(0..0, "s")
        startStation("s")
        val late = CompletableDeferred<Unit>().also { gate = it }
        repeat(4) { player.playOut() }
        assertTrue(player.ended || player.size > player.index + 1)
        late.complete(Unit)
        player.playOut()
        assertTrue(player.plays)
        assertEquals(setOf("s0"), player.rows.toSet())
    }

    // --- Shuffle ----------------------------------------------------------------------------------

    @Test fun `shuffle reads the whole list first, in pages, and plays each song once`() = runTest {
        val gate = CompletableDeferred<Unit>().also { gate = it }
        val started = start(liked(1050, loaded = 100), shuffle = true)
        assertEquals(0, player.size)
        gate.complete(Unit)
        assertNull(started.await())
        assertEquals(listOf("liked 100+200", "liked 300+200", "liked 500+200", "liked 700+200", "liked 900+200"), requests)
        assertTrue(player.size <= 200)
        repeat(1049) { player.playOut() }
        assertEquals((0..1049).map { "t$it" }.toSet(), player.heard.toSet())
        assertEquals(1050, player.heard.size)
        assertTrue(player.heard.take(100).any { it.drop(1).toInt() > 300 })
        val first = player.heard.first()
        player.playOut()
        assertEquals(first, player.current!!.row)
        assertFalse(player.wantsToPlay)
        assertEquals(5, requests.size)
    }

    @Test fun `a list that cannot be read to its end is not shuffled`() = runTest {
        start(liked(5))
        online = false
        assertEquals("offline", start(list(Source.allTracks(), songs(0..500), loaded = 100), shuffle = true).await())
        assertEquals(1, requests.size)
        assertEquals(Source.Liked, queue.source)
    }

    // --- Banned and hidden songs --------------------------------------------------------------------

    @Test fun `a banned song that was picked plays, and the list goes on without the others`() = runTest {
        val songs = songs(0..5).map { it.copy(banned = it.id in setOf("t1", "t2", "t4")) }
        start(list(Source.Liked, songs), from = "t2")
        repeat(2) { player.playOut() }
        assertEquals(listOf("t2", "t3", "t5"), player.heard)
    }

    @Test fun `banning the playing song goes on with the next, and it does not come back`() = runTest {
        start(liked(4), from = "t1")
        queue.ban("t1")
        assertEquals("t2", player.current!!.row)
        assertTrue(player.plays)
        assertEquals(listOf(EndReason.REMOVED), player.ends)
        repeat(2) { player.playOut() }
        assertEquals(listOf("t0", "t2", "t3"), player.rows)
        // Also when its page still shows it as not banned.
        start(liked(4))
        assertEquals(listOf("t0", "t2", "t3"), player.rows)
    }

    @Test fun `banning the last song ends the list, and banning the only one empties the player`() = runTest {
        start(liked(3), from = "t2")
        queue.ban("t2")
        assertEquals("t0", player.current!!.row)
        assertFalse(player.wantsToPlay)
        start(SongList.whole(Source.search("x"), songs(7..7)))
        queue.ban("t7")
        assertEquals(0, player.size)
        assertNull(queue.source)
    }

    @Test fun `a song that is banned on another page is taken out, and can be allowed again`() = runTest {
        start(liked(5), from = "t1")
        queue.setBanned("t3", true)
        assertEquals(emptyList<EndReason>(), player.ends)
        assertEquals("t1", player.current!!.row)
        assertFalse("t3" in player.rows)
        queue.setBanned("t3", false)
        start(list(Source.Liked, songs(0..4).map { it.copy(banned = it.id == "t3") }))
        assertTrue("t3" in player.rows)
    }

    @Test fun `a song in a page that was banned while the page loaded is left out`() = runTest {
        val late = CompletableDeferred<Unit>().also { gate = it }
        start(liked(105, loaded = 100), from = "t99")
        queue.setBanned("t100", true)
        late.complete(Unit)
        player.playOut()
        assertEquals("t101", player.current!!.row)
    }

    @Test fun `hiding is for stations only`() = runTest {
        start(liked(5))
        var sent = 0
        queue.hide("t0") { sent++ }
        assertEquals("t0", player.current!!.row)
        stations["s"] = songs(0..9, "s")
        startStation("s")
        queue.hide("s0") { sent++ }
        assertEquals("s1", player.current!!.trackId)
        assertEquals(1, sent)
        assertEquals(listOf(EndReason.REMOVED), player.ends)
        // A list plays a song that is hidden on a station.
        start(list(Source.Liked, songs(0..3, "s")))
        assertEquals("s0", player.current!!.trackId)
    }

    // --- Songs that cannot be played --------------------------------------------------------------

    @Test fun `songs that cannot be played are passed over, and three in a row stop the list`() = runTest {
        start(liked(10))
        queue.onUnplayable()
        queue.onUnplayable()
        assertEquals("t2", player.current!!.row)
        assertEquals(listOf(EndReason.STOPPED, EndReason.STOPPED), player.ends)
        player.playOut() // this one played
        queue.onUnplayable()
        queue.onUnplayable()
        assertTrue(player.plays)
        queue.onUnplayable()
        assertFalse(player.wantsToPlay)
        assertEquals("t5", player.current!!.row)
        assertEquals(1, player.problems.size)
        assertEquals(10, player.size)
    }

    @Test fun `when the last song cannot be played the list is over, and a paused one is left alone`() = runTest {
        start(liked(3), from = "t2")
        queue.onUnplayable()
        assertEquals("t0", player.current!!.row)
        assertFalse(player.wantsToPlay)
        assertEquals(1, player.problems.size)
        // The player loads that one while it is paused: not a reason to run through the list.
        queue.onUnplayable()
        assertEquals("t0", player.current!!.row)
        assertEquals(1, player.problems.size)
    }

    @Test fun `when the last song here cannot be played it waits for the next page`() = runTest {
        val late = CompletableDeferred<Unit>().also { gate = it }
        start(liked(105, loaded = 100), from = "t99")
        queue.onUnplayable()
        assertEquals("t99", player.current!!.row)
        late.complete(Unit)
        assertEquals("t100", player.current!!.row)
        assertTrue(player.plays)
    }

    @Test fun `a station drops songs it cannot play, at most three in a row`() = runTest {
        stations["s"] = songs(0..19, "s")
        startStation("s")
        repeat(5) { queue.onUnplayable() }
        assertEquals("s3", player.current!!.trackId)
        assertEquals(17, player.size)
    }

    // --- Resuming ---------------------------------------------------------------------------------

    @Test fun `resumes a list at its song at once, then goes on with the rest`() = runTest {
        start(liked(1000, loaded = 700), from = "t600")
        repeat(20) { player.playOut() }
        val point = savedPoint()
        assertEquals(ListPoint(Source.Liked, "t620", 620, began = "t600"), point.list)
        with(restarted()) {
            val late = CompletableDeferred<Unit>().also { gate = it }
            resume(point)
            // Plays before anything is read.
            assertEquals(listOf("t620"), player.rows)
            assertTrue(player.plays)
            late.complete(Unit)
            assertEquals(listOf("liked 570+200"), requests)
            player.previous()
            player.playOut()
            repeat(379) { player.playOut() }
            assertEquals("t999", player.current!!.row)
            // And back to the real start of the list, not of the part that was read.
            player.playOut()
            assertEquals("t0", player.current!!.row)
            assertFalse(player.wantsToPlay)
            player.play()
            player.playOut()
            assertEquals("t1", player.current!!.row)
        }
    }

    @Test fun `resumes a list that changed since`() = runTest {
        start(liked(1000), from = "t400")
        val point = savedPoint()
        for (added in listOf(30, 700)) {
            with(restarted()) {
                lists[Source.Liked] = (songs(1..added, "new") + songs(0..999)).toMutableList()
                resume(point)
                assertEquals("t401", player.rows[player.index + 1])
                assertEquals("t399", player.rows[player.index - 1])
            }
        }
        with(restarted()) {
            lists[Source.Liked] = songs(20..999).toMutableList()
            resume(point)
            assertEquals("t401", player.rows[player.index + 1])
        }
    }

    @Test fun `resumes a list its song is gone from`() = runTest {
        start(liked(1000), from = "t400")
        val point = savedPoint()
        with(restarted()) {
            lists[Source.Liked]!!.removeAt(400)
            resume(point)
            assertEquals("t401", player.rows[player.index + 1])
            assertEquals("t399", player.rows[player.index - 1])
        }
        // Gone from the server too, which is known before the rest is here.
        with(restarted()) {
            lists[Source.Liked] = songs(0..999).toMutableList().also { it.removeAt(400) }
            val late = CompletableDeferred<Unit>().also { gate = it }
            resume(point)
            queue.onUnplayable()
            assertEquals("t400", player.current!!.row)
            late.complete(Unit)
            assertEquals("t401", player.current!!.row)
            assertTrue(player.plays)
        }
    }

    @Test fun `resumes a shuffled list in the order it had`() = runTest {
        start(liked(900, loaded = 100), shuffle = true)
        repeat(300) { player.playOut() }
        val point = savedPoint()
        assertEquals(42L, point.list!!.seed)
        repeat(599) { player.playOut() }
        val rest = player.heard.drop(300)
        with(restarted()) {
            resume(point)
            assertEquals(5, requests.size)
            repeat(599) { player.playOut() }
            assertEquals(rest, player.heard)
        }
    }

    @Test fun `resumes recently played without the songs it had, although playing them made new rows`() = runTest {
        // Played: a0 … a9, then all of them once more before that.
        val rows = List(40) { Song("a${it % 10}", "A", row = "a${it % 10} $it") } + List(200) { Song("b$it", "B", row = "b$it $it") }
        start(list(Source.Recent, rows, loaded = 100), from = "a2 2")
        repeat(5) { player.playOut() }
        val point = savedPoint()
        assertEquals("a7 7", point.list!!.row)
        repeat(20) { player.playOut() }
        val rest = player.heard.drop(5)
        with(restarted()) {
            lists[Source.Recent] = (List(6) { Song("a${7 - it}", "A", row = "a${7 - it} new") } + rows).toMutableList()
            resume(point)
            repeat(20) { player.playOut() }
            assertEquals(rest, player.heard)
        }
    }

    @Test fun `resumes a playlist, an artist and a search result`() = runTest {
        for (source in listOf(Source.playlist("p", "P"), Source.artist("a", "A"))) {
            val songs = List(300) { Song("t${it % 150}", "T", row = "r$it") }
            start(list(source, songs), from = "r200")
            val point = savedPoint()
            with(restarted()) {
                resume(point)
                assertEquals("r201", player.rows[player.index + 1])
                assertEquals(1, requests.size)
            }
        }
        start(SongList.whole(Source.search("x"), songs(5..5)))
        val point = savedPoint()
        with(restarted()) {
            resume(point)
            player.playOut()
            assertEquals(listOf("t5"), player.rows)
            assertFalse(player.wantsToPlay)
        }
    }

    @Test fun `resumes without a connection, and goes on once there is one`() = runTest {
        start(liked(500), from = "t100")
        val point = savedPoint()
        with(restarted()) {
            online = false
            resume(point)
            assertEquals(listOf("t100"), player.rows)
            // Nothing is lost when it is saved again before the rest is known.
            assertEquals(point.list, savedPoint().list)
            online = true
            queue.onHeard() // it plays: there is a connection again
            assertEquals("t101", player.rows[player.index + 1])
        }
        with(restarted()) {
            online = false
            resume(point)
            player.playOut()
            assertFalse(player.wantsToPlay)
            assertEquals(1, player.problems.size)
            online = true
            player.playAfterStop()
            assertEquals("t101", player.current!!.row)
        }
    }

    @Test fun `a song that was banned since is not resumed, but one that was picked although banned is`() = runTest {
        start(liked(50), from = "t10")
        player.playOut()
        val point = savedPoint()
        val bannedNow = songs(0..49).map { it.copy(banned = it.id == "t11") }.toMutableList()
        with(restarted()) {
            lists[Source.Liked] = bannedNow
            resume(point)
            assertEquals("t12", player.current!!.row)
        }
        start(list(Source.Liked, bannedNow), from = "t11")
        val picked = savedPoint()
        with(restarted()) {
            resume(picked)
            assertEquals("t11", player.current!!.row)
            assertEquals("t12", player.rows[player.index + 1])
        }
    }

    @Test fun `resumes a station at its song, then fills up`() = runTest {
        stations["s"] = songs(0..99, "s")
        val late = CompletableDeferred<Unit>().also { gate = it }
        resume(ResumePoint("s", "s7", "T", null, null, null, 5_000))
        assertEquals(listOf("s7"), player.rows)
        late.complete(Unit)
        assertEquals(listOf("s7") + (0..99).filter { it != 7 }.map { "s$it" }, player.rows)
    }

    @Test fun `what was started while the resume point loads is not replaced by it`() = runTest {
        val slow = CompletableDeferred<ResumePoint?>()
        val resumed = scope.async { queue.resume { slow.await() } }
        start(liked(5))
        slow.complete(ResumePoint("s", "s7", "T", null, null, null, 0))
        assertTrue(runCatching { resumed.await() }.exceptionOrNull() is CancellationException)
        assertEquals(Source.Liked, queue.source)
        assertNull(scope.async { queue.resume { null } }.await())
        assertEquals(Source.Liked, queue.source)
    }

    // --- Signing out, and others ------------------------------------------------------------------

    @Test fun `after signing out nothing that comes late plays`() = runTest {
        val late = CompletableDeferred<Unit>().also { gate = it }
        start(liked(500, loaded = 100), from = "t99")
        start(list(Source.allTracks(), songs(0..500), loaded = 100), shuffle = true)
        queue.clear()
        player.clear()
        late.complete(Unit)
        assertEquals(0, player.size)
        assertNull(queue.source)
        assertNull(queue.listPoint("t99"))
    }

    @Test fun `songs another controller sets are not taken for the list`() = runTest {
        start(liked(300, loaded = 100))
        queue.replaced()
        player.set(songs(900..901), Source(Source.LIBRARY), 0)
        repeat(3) { player.playOut() }
        assertEquals(listOf("t900", "t901"), player.rows)
        assertEquals(emptyList<String>(), requests)
    }
}
