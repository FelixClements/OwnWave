package io.github.felixclements.ownwave.playback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A list that a car starts: Media3 puts the songs that come back into the player, as with a station. */
@OptIn(ExperimentalCoroutinesApi::class)
class CarListQueueTest : QueueHarness() {
    private val mix = Source.personalPlaylist("m1", "Mix")
    private val release = Source.release("r", "Double Harbour")

    private fun startFromCar(source: Source): Deferred<Unit> = scope.async {
        val (songs, index) = queue.songsOf(source)
        player.set(songs, source, index)
        player.play()
    }

    @Test fun `plays from the first song to the last, as from its page`() = runTest {
        list(Source.Liked, songs(0 until 450))
        startFromCar(Source.Liked).await()
        assertEquals("t0", player.current?.trackId)
        assertEquals(PlayedFrom("liked"), player.current!!.from)
        repeat(449) { player.playOut() }
        assertEquals(List(450) { "t$it" }, player.heard)
        assertTrue("${player.mostItems}", player.mostItems < 200)
        player.playOut()
        assertTrue(queue.over)
        assertFalse(player.wantsToPlay)
    }

    @Test fun `passes over banned songs, also at the start and over a whole page`() = runTest {
        list(Source.Liked, songs(0 until 250).mapIndexed { i, s -> s.copy(banned = i < 210) })
        startFromCar(Source.Liked).await()
        assertEquals("t210", player.current?.trackId)
        player.playOut()
        assertEquals("t211", player.current?.trackId)
    }

    @Test fun `a playlist with one song twice plays both, and is resumed where it was`() = runTest {
        list(mix, listOf("a", "b", "a", "c").mapIndexed { i, id -> Song(id, id, row = "e$i") })
        startFromCar(mix).await()
        repeat(2) { player.playOut() }
        assertEquals(PlayedFrom("personal_playlist", "m1"), player.current!!.from)
        val point = savedPoint()
        with(restarted()) {
            resume(point)
            assertEquals(mix, queue.source)
            player.playOut()
            assertEquals(listOf("e2", "e3"), player.heard)
        }
    }

    @Test fun `songs that wait in the queue come after the first one`() = runTest {
        startStationNamed("s")
        queue.enqueue(Song("q", "Queued"), Source.Liked)
        list(release, songs(1..3))
        startFromCar(release).await()
        repeat(3) { player.playOut() }
        assertEquals(listOf("t1", "q", "t2", "t3"), player.heard.takeLast(4))
    }

    private fun startStationNamed(id: String) {
        stations[id] = songs(1..5, "s")
        startStation(id)
    }

    @Test fun `what played goes on when there is nothing to play, or no connection`() = runTest {
        startStationNamed("s")
        list(release, songs(1..2).map { it.copy(banned = true) })
        assertEquals("There is nothing to play here.", runCatching { startFromCar(release).await() }.exceptionOrNull()?.message)
        lists.clear()
        assertTrue(runCatching { startFromCar(mix).await() }.isFailure)
        online = false
        assertEquals("offline", runCatching { startFromCar(Source.Liked).await() }.exceptionOrNull()?.message)
        assertEquals(Source.station("s"), queue.source)
        assertEquals("s1", player.current?.trackId)
    }

    @Test fun `the last of two quick presses wins`() = runTest {
        list(release, songs(1..3))
        list(mix, songs(1..3, "m"))
        val late = CompletableDeferred<Unit>().also { gate = it }
        val first = startFromCar(release)
        gate = null
        startFromCar(mix).await()
        late.complete(Unit)
        assertTrue(first.isCancelled)
        assertEquals("m1", player.current?.trackId)
        assertEquals(mix, queue.source)
    }

    @Test fun `nothing starts for a user who signed out while it loaded`() = runTest {
        list(release, songs(1..3))
        val late = CompletableDeferred<Unit>().also { gate = it }
        val first = startFromCar(release)
        queue.clear()
        late.complete(Unit)
        assertTrue(first.isCancelled)
        assertNull(queue.source)
        assertEquals(0, player.size)
    }

    @Test fun `it repeats when the user has that on`() = runTest {
        queue.repeat(Repeat.ALL)
        list(release, songs(1..2))
        startFromCar(release).await()
        repeat(4) { player.playOut() }
        assertEquals(listOf("t1", "t2", "t1", "t2", "t1"), player.heard)
    }
}
