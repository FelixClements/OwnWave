package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.api.models.Home
import io.github.felixclements.ownwave.data.FakeHome.home
import io.github.felixclements.ownwave.data.FakeHome.item
import io.github.felixclements.ownwave.data.FakeHome.mix
import io.github.felixclements.ownwave.data.FakeHome.section
import io.github.felixclements.ownwave.data.FakeHome.station
import io.github.felixclements.ownwave.data.FakeHome.thing
import io.github.felixclements.ownwave.reach.NotAsked
import io.github.felixclements.ownwave.reach.Why
import java.time.LocalDate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When Home is asked for, and what of the answer shows (ADR 0015, "Fresh, and still"). */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeFeedTest {
    private var answer: Result<Home> = Result.success(of("a", "b"))
    private var older: Result<Home> = Result.success(of("old"))
    private var asked = 0
    private var askedOlder = 0
    private var gate: CompletableDeferred<Unit>? = null
    private var online = true

    private fun of(vararg ids: String) = home(section("your_stations", *ids.map { item(station(it)) }.toTypedArray()))

    private fun TestScope.feed() = HomeFeed(
        backgroundScope,
        canAsk = { online },
        read = { asked++; gate?.await(); answer },
        readOlder = { askedOlder++; older },
        now = { START + currentTime },
    )

    private val HomeFeed.ids get() = state.value.shown?.sections?.flatMap { it.items }?.map { it.id }

    /** A page that somebody looks at. */
    private fun TestScope.opened(isNew: Boolean = true) = feed().also {
        it.front(true)
        it.open(isNew)
        runCurrent()
    }

    @Test fun `the first answer shows at once`() = runTest {
        val feed = opened()
        assertEquals(listOf("a", "b"), feed.ids)
        assertEquals(1, asked)
        assertNull(feed.state.value.error)
    }

    @Test fun `it is not asked for again right away, but after a while, and every hour while it is open`() = runTest {
        val feed = opened()
        repeat(3) { feed.close(); feed.open(isNew = true); runCurrent() }
        assertEquals("a few looks in a minute", 1, asked)
        advanceTimeBy(HomeFeed.OLD_MS + 1)
        feed.tick()
        runCurrent()
        assertEquals("nothing happened, and nobody came", 1, asked)
        feed.close()
        feed.open(isNew = true)
        runCurrent()
        assertEquals(2, asked)
        advanceTimeBy(HomeFeed.OPEN_MS + 1)
        feed.tick()
        runCurrent()
        assertEquals(3, asked)
    }

    @Test fun `the last Home shows while the new one loads`() = runTest {
        val feed = opened()
        feed.close()
        feed.changed()
        gate = CompletableDeferred()
        answer = Result.success(of("c"))
        feed.open(isNew = true)
        runCurrent()
        assertEquals(listOf("a", "b"), feed.ids)
        assertTrue(feed.state.value.isAsking)
        gate!!.complete(Unit)
        runCurrent()
        assertEquals(listOf("c"), feed.ids)
        assertFalse(feed.state.value.isAsking)
    }

    @Test fun `nothing moves while the user is at it, and the new order comes when they leave it alone`() = runTest {
        val feed = opened()
        advanceTimeBy(1_000)
        feed.touched()
        answer = Result.success(home(section("your_stations", item(station("c")), item(station("b", "Renamed")))))
        feed.changed()
        advanceTimeBy(HomeFeed.CHANGED_MS + 1)
        assertEquals(2, asked)
        assertEquals("every card stays where it was", listOf("a", "b"), feed.ids)
        assertEquals("but says what is so now", "Renamed", feed.state.value.shown!!.sections[0].items[1].title)
        feed.touched()
        advanceTimeBy(HomeFeed.HANDS_ON_MS - 1)
        feed.tick()
        assertEquals(listOf("a", "b"), feed.ids)
        advanceTimeBy(2)
        feed.tick()
        assertEquals(listOf("c", "b"), feed.ids)
    }

    @Test fun `with a screen reader or the focus on the page nothing moves at all until the next visit`() = runTest {
        val feed = opened()
        feed.isExploring = true
        answer = Result.success(of("c"))
        feed.changed()
        advanceTimeBy(10 * HomeFeed.HANDS_ON_MS)
        feed.tick()
        assertEquals(listOf("a", "b"), feed.ids)
        feed.close()
        feed.open(isNew = true)
        assertEquals(listOf("c"), feed.ids)
    }

    @Test fun `coming back from a page leaves it as it was, and a new visit has the new order at once`() = runTest {
        val feed = opened()
        feed.close()
        answer = Result.success(of("c"))
        feed.changed()
        advanceTimeBy(HomeFeed.CHANGED_MS + 1)
        assertEquals("it is right already when they come back", 2, asked)
        feed.open(isNew = false)
        runCurrent()
        assertEquals(listOf("a", "b"), feed.ids)
        feed.close()
        feed.open(isNew = true)
        assertEquals(listOf("c"), feed.ids)
        assertEquals(2, asked)
    }

    @Test fun `a pull has the new order, also under the finger`() = runTest {
        val feed = opened()
        feed.touched()
        answer = Result.success(of("c"))
        feed.pull()
        runCurrent()
        assertEquals(listOf("c"), feed.ids)
        assertEquals(2, asked)
    }

    @Test fun `a pull while it is asked already waits for that answer, and has its order`() = runTest {
        val feed = opened()
        feed.touched()
        gate = CompletableDeferred()
        answer = Result.success(of("c"))
        feed.changed()
        advanceTimeBy(HomeFeed.CHANGED_MS + 1)
        val pull = feed.pull()
        runCurrent()
        assertEquals(2, asked)
        assertFalse(pull.isCompleted)
        gate!!.complete(Unit)
        runCurrent()
        assertTrue(pull.isCompleted)
        assertEquals(listOf("c"), feed.ids)
    }

    @Test fun `many changes at once ask once, and one during the answer asks again`() = runTest {
        val feed = opened()
        repeat(20) { feed.changed(); advanceTimeBy(10) }
        advanceTimeBy(HomeFeed.CHANGED_MS + 1)
        assertEquals(2, asked)
        gate = CompletableDeferred()
        feed.changed()
        advanceTimeBy(HomeFeed.CHANGED_MS + 1)
        feed.changed()
        gate!!.complete(Unit)
        advanceTimeBy(HomeFeed.CHANGED_MS + 1)
        assertEquals(4, asked)
        advanceTimeBy(HomeFeed.OPEN_MS)
        assertEquals(4, asked)
    }

    /** Music plays for hours in a pocket. */
    @Test fun `in the background nothing is asked, and coming back makes up for it`() = runTest {
        val feed = opened()
        feed.close()
        feed.front(false)
        repeat(20) { feed.changed(); advanceTimeBy(240_000) }
        assertEquals(1, asked)
        feed.front(true)
        feed.open(isNew = true)
        runCurrent()
        assertEquals(2, asked)
        advanceTimeBy(HomeFeed.CHANGED_MS + 1)
        assertEquals(2, asked)
    }

    @Test fun `whoever never opened Home does not pay for it`() = runTest {
        val feed = feed()
        feed.front(true)
        feed.changed()
        advanceTimeBy(HomeFeed.CHANGED_MS + 1)
        assertEquals(0, asked)
    }

    @Test fun `an error keeps the last Home, says so, and is not tried again by itself`() = runTest {
        val feed = opened()
        answer = Result.failure(ApiException("The server had a problem (HTTP 500).", 500))
        feed.pull()
        runCurrent()
        assertEquals(listOf("a", "b"), feed.ids)
        assertEquals("The server had a problem (HTTP 500).", feed.state.value.error)
        advanceTimeBy(600_000)
        feed.tick()
        runCurrent()
        assertEquals(2, asked)
        answer = Result.success(of("c"))
        feed.pull()
        runCurrent()
        assertNull(feed.state.value.error)
        assertEquals(listOf("c"), feed.ids)
    }

    @Test fun `without a connection nothing is asked, that is no error, and it is asked when it is back`() = runTest {
        online = false
        val feed = opened()
        assertEquals(0, asked)
        assertNull(feed.state.value.error)
        assertFalse(feed.state.value.isAsking)
        online = true
        feed.back()
        runCurrent()
        assertEquals(listOf("a", "b"), feed.ids)
        // Lost while it was asked.
        answer = Result.failure(ApiException("away", cause = NotAsked(Why.SERVER_AWAY)))
        feed.pull()
        runCurrent()
        assertNull(feed.state.value.error)
        answer = Result.success(of("c"))
        feed.back()
        runCurrent()
        assertEquals("the pull still counts", listOf("c"), feed.ids)
    }

    @Test fun `back after a moment without a connection does not ask for what is known`() = runTest {
        val feed = opened()
        feed.back()
        runCurrent()
        assertEquals(1, asked)
    }

    @Test fun `a server without Home is asked for its stations, and not for Home every time`() = runTest {
        answer = Result.failure(ApiException("Not found.", 404))
        val feed = opened()
        assertEquals(listOf("old"), feed.ids)
        assertNull(feed.state.value.error)
        repeat(3) {
            advanceTimeBy(HomeFeed.OLD_MS + 1)
            feed.close()
            feed.open(isNew = true)
            runCurrent()
        }
        assertEquals("the 404 is not repeated", 1, asked)
        assertEquals(4, askedOlder)
        answer = Result.success(of("a"))
        feed.pull()
        runCurrent()
        assertEquals("the server was updated", listOf("a"), feed.ids)
        feed.changed()
        advanceTimeBy(HomeFeed.CHANGED_MS + 1)
        assertEquals(3, asked)
        assertEquals(4, askedOlder)
    }

    @Test fun `an older server is asked for Home again the next day`() = runTest {
        answer = Result.failure(ApiException("Not found.", 404))
        val feed = opened()
        feed.close()
        advanceTimeBy(HomeFeed.NO_HOME_MS + 1)
        feed.open(isNew = true)
        runCurrent()
        assertEquals(2, asked)
    }

    @Test fun `what is deleted goes at once, also under the finger`() = runTest {
        val feed = opened()
        feed.touched()
        feed.stationDeleted("a")
        assertEquals(listOf("b"), feed.ids)
        answer = Result.success(home(section("jump_back_in", thing("personal_playlist", "p"), thing("personal_playlist", "q"), thing("release", "p"))))
        feed.pull()
        runCurrent()
        feed.playlistsAre(setOf("q"))
        assertEquals(listOf("q", "p"), feed.ids)
    }

    /** The answer was made before the server heard of it. */
    @Test fun `what is deleted while Home is asked for does not come back with the answer`() = runTest {
        val feed = opened()
        gate = CompletableDeferred()
        feed.pull()
        runCurrent()
        feed.stationDeleted("a")
        gate!!.complete(Unit)
        runCurrent()
        assertEquals(listOf("b"), feed.ids)
    }

    @Test fun `a station to try stays in its place when it is started, and is that of the new station`() = runTest {
        answer = Result.success(home(section("stations_to_try", thing("try_artist_station", "v"), thing("try_artist_station", "o"))))
        val feed = opened()
        feed.touched()
        val made = station("s", "Vela").copy(artist = CreditedArtist("v", "Vela"))
        feed.stationSaved(made)
        answer = Result.success(home(section("your_stations", item(made)), section("stations_to_try", thing("try_artist_station", "o"))))
        advanceTimeBy(HomeFeed.CHANGED_MS + 1)
        assertEquals(2, asked)
        assertEquals(listOf("v", "o"), feed.ids)
        assertEquals(mapOf("v" to made), feed.state.value.made)
        feed.stationSaved(made.copy(name = "Renamed"))
        assertEquals("Renamed", feed.state.value.made["v"]?.name)
        feed.stationDeleted("s")
        assertEquals("it can be started again", emptyMap<String, Any>(), feed.state.value.made)
        assertEquals(listOf("v", "o"), feed.ids)
    }

    @Test fun `a renamed station has its new name at once`() = runTest {
        val feed = opened()
        feed.stationSaved(station("b", "New name"))
        assertEquals(listOf("a", "New name"), feed.state.value.shown!!.sections[0].items.map { it.title })
        assertEquals("New name", feed.state.value.shown!!.sections[0].items[1].station?.name)
    }

    @Test fun `a daily station has its day, for the address of its cover`() = runTest {
        answer = Result.success(home(section("made_for_you", mix("m", "Techno")), section("your_stations", item(station("a")))))
        val feed = opened()
        assertEquals(LocalDate.parse("2026-12-29"), feed.dayOf("m"))
        assertNull(feed.dayOf("a"))
        assertEquals(listOf("m"), feed.daily()?.map { it.id })
    }

    @Test fun `the car reads it once, and again only when it is old`() = runTest {
        val feed = feed()
        assertNull(feed.daily())
        assertTrue(feed.ready())
        assertEquals(1, asked)
        assertTrue(feed.ready())
        assertEquals(1, asked)
        advanceTimeBy(HomeFeed.OLD_MS + 1)
        assertTrue(feed.ready())
        assertEquals(2, asked)
        feed.changed()
        assertTrue(feed.ready())
        assertEquals("a play does not change the daily stations", 2, asked)
        answer = Result.failure(ApiException("no", 500))
        advanceTimeBy(HomeFeed.OLD_MS + 1)
        assertFalse(feed.ready())
    }

    @Test fun `a Home without cards gives way at once`() = runTest {
        answer = Result.success(home(section("later", thing("later", "x"))))
        val feed = opened()
        feed.touched()
        answer = Result.success(of("a"))
        feed.changed()
        advanceTimeBy(HomeFeed.CHANGED_MS + 1)
        assertEquals(listOf("a"), feed.ids)
    }

    private companion object {
        const val START = 1_000_000_000L
    }
}
