package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.data.ApiException
import io.github.felixclements.ownwave.downloads.Chosen
import io.github.felixclements.ownwave.downloads.StationOrder
import io.github.felixclements.ownwave.downloads.Turn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Where the songs of a station come from, and how a downloaded one plays when the server does not answer. */
@OptIn(ExperimentalCoroutinesApi::class)
class StationSongsTest {
    private val there = songs("a", "b", "c")
    private val here = songs("x", "y")
    private var network = true
    private var urgent = true
    private var saved: List<Song>? = here
    private var chosen = Chosen()
    private var asked = 0

    private fun songs(vararg ids: String) = ids.map { Song(it, it) }

    private fun from(answer: suspend () -> Result<List<Song>>) =
        StationSongs({ network }, { asked++; answer() }, { saved }, { chosen }, { urgent })

    @Test fun `the server decides as long as it answers`() = runTest {
        assertEquals(there, from { Result.success(there) }.of("s").getOrThrow())
        urgent = false
        assertEquals("a refill can wait longer", there, from { delay(10_000); Result.success(there) }.of("s").getOrThrow())
        assertEquals("nothing is an answer too", emptyList<Song>(), from { Result.success(emptyList()) }.of("s").getOrThrow())
    }

    @Test fun `without a network the server is not asked`() = runTest {
        network = false
        assertEquals(here, from { awaitCancellation() }.of("s").getOrThrow())
        assertEquals(0, currentTime)
        assertEquals(0, asked)
    }

    @Test fun `nobody waits long for the first song`() = runTest {
        assertEquals(here, from { awaitCancellation() }.of("s").getOrThrow())
        assertEquals(4_000, currentTime)
        urgent = false
        assertEquals(here, from { awaitCancellation() }.of("s").getOrThrow())
        assertEquals(4_000L + 15_000, currentTime)
    }

    @Test fun `a server that is away is no answer`() = runTest {
        val none = listOf(IOException("reset"), ApiException("HTTP 500", 500), ApiException("HTTP 503", 503), ApiException("HTTP 302", 302), SerializationException("a page"))
        for (e in none) assertEquals("$e", here, from { Result.failure(e) }.of("s").getOrThrow())
    }

    @Test fun `a refusal is an answer`() = runTest {
        for (code in listOf(401, 403, 404, 429)) assertEquals(code, (from { Result.failure(ApiException("HTTP $code", code)) }.of("s").exceptionOrNull() as ApiException).code)
    }

    @Test fun `a station that is not here waits for the server as before`() = runTest {
        for (nothing in listOf(null, emptyList<Song>())) {
            saved = nothing
            assertEquals(there, from { delay(29_000); Result.success(there) }.of("s").getOrThrow())
            assertTrue(from { Result.failure(IOException("reset")) }.of("s").isFailure)
            network = false
            assertTrue("it is asked all the same", from { Result.failure(IOException("reset")) }.of("s").isFailure)
            network = true
        }
    }

    @Test fun `as soon as it is known that the server is away nobody waits any longer`() = runTest {
        urgent = false
        val songs = StationSongs({ network }, { awaitCancellation() }, { saved }, { chosen }, { urgent }, untilAway = { delay(1_500) })
        assertEquals(here, songs.of("s").getOrThrow())
        assertEquals(1_500, currentTime)
        assertEquals("the server was quicker", there, StationSongs({ true }, { Result.success(there) }, { saved }, { chosen }, { true }, { delay(1_500) }).of("s").getOrThrow())
        assertEquals(1_500, currentTime)
    }

    @Test fun `what the server does not know yet`() = runTest {
        chosen = Chosen(plays = mapOf("s" to setOf("a"), "other" to setOf("b")))
        assertEquals("a play that waits", listOf("b", "c", "a"), from { Result.success(there) }.of("s").getOrThrow().map { it.id })
    }

    // --- With the queue of the player ------------------------------------------------------------

    /** A phone with a downloaded station, without a connection. */
    private inner class Phone(val ids: List<String>) {
        val turns = HashMap<String, Turn>()
        val files = ids.toMutableSet()
        var clock = 0L
        val player = QueueHarness.FakePlayer()
        val heard = mutableListOf<String>()
        private val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        private val source = StationSongs(
            { network },
            { server?.invoke() ?: Result.failure(IOException("offline")) },
            { StationOrder.offline(ids.filter { it in files }.map { Song(it, it) }, turns) },
            { chosen },
            { true },
        )
        var server: (() -> Result<List<Song>>)? = null
        val queue = PlaybackQueue(player, scope, source::of, { _, _, _ -> Result.failure(IOException("offline")) }).also { player.queue = it }

        fun start() {
            scope.async {
                player.set(queue.startStation("s"), Source.station("s"), 0)
                player.play()
            }
        }

        /** The song plays, or is left after a moment. */
        fun hear(skips: Boolean = false) {
            val id = player.current!!.trackId
            heard += id
            turns[id] = Turn(clock++, played = !skips)
            if (skips) {
                queue.onHeard()
                player.next()
            } else {
                player.playOut()
            }
        }
    }

    @Test fun `for hours without a song twice before all were heard, and then those heard longest ago`() {
        network = false
        for (size in listOf(1, 4, 30, 100, 200)) {
            val phone = Phone(List(size) { "s$it" })
            phone.start()
            repeat(3 * size) { phone.hear(skips = it % 5 == 4) }
            assertEquals("$size: ${phone.player.problems}", List(3) { phone.ids }.flatten(), phone.heard)
        }
    }

    @Test fun `after a restart it goes on with the songs that were not heard`() {
        network = false
        val phone = Phone(List(100) { "s$it" })
        phone.start()
        repeat(40) { phone.hear() }
        val next = Phone(phone.ids).also { it.turns += phone.turns }
        next.clock = phone.clock
        next.start()
        repeat(60) { next.hear() }
        assertEquals(phone.ids.drop(40), next.heard)
        repeat(100) { next.hear() }
        assertEquals("then the start over", phone.ids, next.heard.drop(60))
    }

    @Test fun `files that are lost do not end it`() {
        network = false
        val phone = Phone(List(30) { "s$it" })
        phone.start()
        repeat(3) { phone.hear() }
        // Eight in a row cannot be read, and there is no connection to stream them.
        repeat(8) {
            phone.files -= phone.player.current!!.trackId
            phone.queue.onUnplayable(isLost = true)
        }
        assertEquals(emptyList<String>(), phone.player.problems)
        assertTrue(phone.player.plays)
        repeat(60) { phone.hear() }
        assertEquals((0..2).map { "s$it" } + (11..29).map { "s$it" }, phone.heard.take(22))
        assertFalse("s5" in phone.heard)
    }

    @Test fun `when no file is left it stops, and says so`() {
        network = false
        val phone = Phone(List(10) { "s$it" })
        phone.start()
        var tries = 0
        while (phone.player.plays && tries++ < 100) {
            phone.files -= phone.player.current!!.trackId
            phone.queue.onUnplayable(isLost = true)
        }
        assertTrue("$tries", tries <= 20)
        assertEquals(1, phone.player.problems.size)
        assertFalse(phone.player.plays)
    }

    @Test fun `began offline, it goes on with what the server says, and repeats nothing`() {
        network = false
        val phone = Phone(List(20) { "s$it" })
        phone.start()
        repeat(10) { phone.hear() }
        network = true
        // The plays wait still, so the server has these songs among the unheard ones.
        chosen = Chosen(plays = mapOf("s" to phone.heard.toSet()))
        phone.server = { Result.success((phone.ids.shuffled() + List(100) { "n$it" }).map { Song(it, it) }) }
        repeat(100) { phone.hear() }
        assertEquals(phone.heard, phone.heard.distinct())
        assertEquals("what was there already plays first", phone.ids, phone.heard.take(20))
        assertTrue(phone.heard.drop(20).all { it.startsWith("n") })
    }
}
