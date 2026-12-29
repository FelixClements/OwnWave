package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.api.models.Quality
import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.data.FileAnswer
import io.github.felixclements.ownwave.outbox.HOUR
import io.github.felixclements.ownwave.outbox.MINUTE
import io.github.felixclements.ownwave.outbox.SECOND
import io.github.felixclements.ownwave.outbox.anna
import io.github.felixclements.ownwave.outbox.ben
import io.github.felixclements.ownwave.outbox.owner
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The switch on the pages: what it reads, asks and says, and how much space it reckons with. */
@OptIn(ExperimentalCoroutinesApi::class)
class DownloadSwitchesTest {
    @get:Rule val folder = TemporaryFolder()

    private val mine = Source(Source.PERSONAL_PLAYLIST, "p", "Mine")
    private val key = DownloadList.keyOf(mine)
    private lateinit var lists: FakeLists
    private var quality = Quality.HIGH

    private fun phone(count: Int = 5, body: suspend TestScope.(DownloadPhone, DownloadSwitches) -> Unit) = runTest {
        val p = DownloadPhone(this, folder.newFolder(), lists = { now -> FakeLists(now).also { lists = it } })
        p.pass(1)
        val ids = List(count) { "s$it" }
        p.server.has(*ids.toTypedArray(), size = 100)
        lists.lists[key] = FakeLists.FakeList(ids, "Mine")
        lists.stations["one"] = FakeLists.FakeStation(ids)
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        body(p, DownloadSwitches(anna, scope, p.downloads, lists, { quality }) { p.waiting.value })
        scope.coroutineContext[Job]!!.cancel()
    }

    @Test fun `on and off again`() = phone { p, switches ->
        switches.turnOn(mine)
        assertEquals(Step.Reading, switches.steps.value[key])
        p.pass(MINUTE)
        assertNull(switches.steps.value[key])
        assertEquals(1, switches.started.value)
        assertEquals(5, p.here.size)
        assertEquals(ListStatus(5, 5, 500, 0), p.shelf.statusOf(p.shelf.lists.getValue(key)))
        switches.turnOff(mine)
        p.pass(1)
        p.assertAllHere()
    }

    @Test fun `a station takes as many songs as the user set, and is read by two requests`() = phone(count = 300) { p, switches ->
        p.downloads.setStationSize(50)
        switches.turnOn(station("one"))
        p.pass(MINUTE)
        assertEquals(50, p.here.size)
        assertEquals(listOf("station one", "queue one"), lists.requests)
    }

    @Test fun `it is turned off before its songs are known`() = phone(count = 900) { p, switches ->
        switches.turnOn(mine)
        p.pass(600)
        switches.turnOff(mine)
        p.pass(MINUTE)
        assertEquals(emptyMap<String, DownloadList>(), p.shelf.lists)
        assertEquals(emptyMap<String, Step>(), switches.steps.value)
    }

    @Test fun `what does not work is said, and can be tried again`() = phone { p, switches ->
        fun why(): Why? {
            switches.turnOn(mine)
            p.pass(MINUTE)
            return (switches.steps.value[key] as? Step.Failed)?.why
        }
        val page = "page personal_playlist p 0"
        for (answer in listOf(Answer.Failed(500), Answer.None(false), Answer.Wait(1000))) {
            lists.instead[page] = answer
            assertEquals(Why.NO_ANSWER, why())
        }
        lists.instead[page] = Answer.Refused(404)
        assertEquals(Why.GONE, why())
        switches.forget(mine)
        assertEquals(emptyMap<String, Step>(), switches.steps.value)
        lists.instead.clear()
        lists.lists.getValue(key).songs = emptyList()
        assertEquals(Why.EMPTY, why())
        lists.lists.getValue(key).songs = listOf("s1")
        assertNull(why())
        p.assertAllHere("s1")
    }

    @Test fun `a server from before downloads is said at once, and asked again the next time`() = phone { p, switches ->
        p.server.isOld = true
        switches.turnOn(mine)
        p.pass(SECOND)
        assertEquals(Step.Failed(Why.TOO_OLD), switches.steps.value[key])
        assertEquals("the list is not even read", emptyList<String>(), lists.requests)
        p.server.isOld = false
        switches.turnOn(mine)
        p.pass(MINUTE)
        assertEquals(5, p.here.size)
    }

    @Test fun `a large one asks first`() = phone(count = 300) { p, switches ->
        quality = Quality.ORIGINAL
        switches.turnOn(mine)
        p.pass(MINUTE)
        val asks = switches.steps.value[key] as Step.Asks
        // 4 minutes when it is not known, at 900 kbps.
        assertEquals(SizeEstimate(300, 300 * 27_000_000L, isRough = true), asks.estimate)
        assertEquals(emptyMap<String, DownloadList>(), p.shelf.lists)
        switches.answer(key, yes = false)
        assertEquals(emptyMap<String, Step>(), switches.steps.value)
        switches.turnOn(mine)
        p.pass(MINUTE)
        val before = lists.requests.size
        switches.answer(key, yes = true)
        p.pass(HOUR)
        assertEquals(300, p.here.size)
        assertEquals("it is not read again", before, lists.requests.size)
    }

    @Test fun `it asks too when there is too little space`() = phone { p, switches ->
        p.room = Downloads.MIN_FREE + 10_000_000
        switches.turnOn(mine)
        p.pass(MINUTE)
        val asks = switches.steps.value[key] as Step.Asks
        assertTrue(asks.estimate.bytes > asks.room)
        p.room = GB / 4
        assertEquals(0, p.wait { room() })
    }

    @Test fun `nobody else gets it`() = phone { p, switches ->
        lists.onAsk = { p.signIn(ben) }
        switches.turnOn(mine)
        p.pass(MINUTE)
        assertEquals(emptyMap<String, DownloadList>(), p.shelf.lists)
        assertEquals(0, switches.started.value)
    }

    // --- How much ---------------------------------------------------------------------------------

    @Test fun `the estimate goes by the length and the quality, without what is here`() = phone { p, switches ->
        switches.turnOn(mine)
        p.pass(MINUTE)
        val songs = listOf(Song("s1", "Here", durationMs = 60_000), Song("x", "New", durationMs = 300_000), Song("x", "Twice", durationMs = 300_000), Song("b", "Banned", durationMs = 300_000, banned = true))
        assertEquals(SizeEstimate(1, 300 * 160 * 1000L / 8, isRough = false), SizeEstimate.of(songs, p.shelf, Quality.HIGH))
        assertEquals(300 * 64 * 1000L / 8, SizeEstimate.of(songs, p.shelf, Quality.LOW).bytes)
        assertTrue(SizeEstimate.of(songs, p.shelf, Quality.ORIGINAL).isRough)
    }

    @Test fun `a song in two lists counts in both, and once in the total`() = phone { p, _ ->
        p.server.has("a", "b", "c", size = 1000)
        p.put(mine, "a", "b")
        p.put(Source.Liked, "b", "c")
        p.server.always["c"] = FileAnswer.Other(Answer.Refused(403))
        p.pass(MINUTE)
        val (liked, first) = p.shelf.shown
        assertEquals(ListStatus(2, 2, 2000, 0), p.shelf.statusOf(first))
        assertEquals(ListStatus(1, 2, 1000, 1), p.shelf.statusOf(liked))
        assertEquals(listOf("b"), p.shelf.songsHere(liked).map { it.id })
        assertEquals(2000, p.shelf.songs.values.sumOf { it.file?.size ?: 0 })
        p.downloads.playerHas(setOf("a"))
        p.remove(mine)
        p.pass(1)
        assertEquals("what only the player has is not shown", listOf(Source.Liked), p.shelf.shown.map { it.source })
    }

    @Test fun `a page that shows other first songs has the list read again`() = phone { p, switches ->
        switches.turnOn(mine)
        p.pass(MINUTE)
        lists.requests.clear()
        p.downloads.sawFirst(anna.owner, mine, listOf("s0", "s1"))
        p.downloads.touch(anna.owner, mine, mark = "1")
        p.downloads.sawFirst(ben.owner, mine, listOf("s1"))
        p.pass(MINUTE)
        assertEquals(emptyList<String>(), lists.requests)
        p.downloads.sawFirst(anna.owner, mine, listOf("s1"))
        p.pass(MINUTE)
        p.downloads.touch(anna.owner, mine, mark = "2")
        p.pass(MINUTE)
        assertEquals(2, lists.requests.size)
    }
}
