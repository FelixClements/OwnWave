package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.outbox.DAY
import io.github.felixclements.ownwave.outbox.HOUR
import io.github.felixclements.ownwave.outbox.MINUTE
import io.github.felixclements.ownwave.outbox.SECOND
import io.github.felixclements.ownwave.outbox.anna
import io.github.felixclements.ownwave.outbox.ben
import io.github.felixclements.ownwave.outbox.owner
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A station on the phone: what it keeps, what a refresh exchanges, and what it plays without the server. */
@OptIn(ExperimentalCoroutinesApi::class)
class DownloadedStationTest {
    @get:Rule val folder = TemporaryFolder()

    private val one = station("one")
    private lateinit var lists: FakeLists

    /** A station with a pool of [pool] songs, of which the first [most] of its queue are downloaded. */
    private fun phone(pool: Int = 500, most: Int = 100, body: suspend TestScope.(DownloadPhone) -> Unit) = runTest {
        val p = DownloadPhone(this, folder.newFolder(), lists = { now -> FakeLists(now).also { lists = it } })
        p.pass(1)
        val ids = List(pool) { "s$it" }
        p.server.has(*ids.toTypedArray(), size = 100)
        lists.stations["one"] = FakeLists.FakeStation(ids)
        if (most != 100) p.downloads.setStationSize(most)
        p.turnOn()
        p.pass(HOUR)
        assertEquals(minOf(pool, most), p.kept.size)
        assertEquals(p.kept.toSet(), p.here.toSet())
        lists.requests.clear()
        p.server.requests.clear()
        body(p)
    }

    /** What the switch on the page does. */
    private fun DownloadPhone.turnOn() {
        val listing = wait { ListReader(lists).station(anna, one, stationSize, Chosen()) }.value!!
        wait { change(anna) { put(listing.source, listing.songs, listing.mark) } }
    }

    private val DownloadPhone.list get() = shelf.lists[DownloadList.keyOf(one)]
    private val DownloadPhone.kept get() = list?.songs.orEmpty()

    /** They count as played on this phone, and the server hears of it. */
    private fun DownloadPhone.plays(vararg ids: String, tells: Boolean = true) = ids.forEach {
        downloads.heard(anna.owner, "one", it, played = false)
        pass(30 * SECOND)
        downloads.heard(anna.owner, "one", it, played = true)
        if (tells) lists.play("one", it)
        pass(3 * MINUTE)
    }

    private fun DownloadPhone.offline() = wait { stationSongs("one") }!!.map { it.id }

    // --- Once a day ------------------------------------------------------------------------------

    @Test fun `after a day new songs are there in place of the played ones, and all others stayed`() = phone { p ->
        val before = p.kept
        val played = before.take(30).toTypedArray()
        p.plays(*played)
        p.pass(DAY)
        assertEquals(100, p.kept.size)
        assertEquals("in their order", before.drop(30), p.kept.take(70))
        assertTrue("and none of the new ones was there", p.kept.drop(70).none { it in before })
        assertEquals("one file for each new song", p.kept.drop(70).toSet(), p.server.files.toSet())
        assertEquals(p.kept.toSet(), p.here.toSet())
        assertEquals(listOf("stations", "plays 0", "queue one", "hidden one"), lists.requests)
        assertEquals("their turns are gone with them", emptyMap<String, Turn>(), p.shelf.turns[DownloadList.keyOf(one)].orEmpty())
    }

    @Test fun `nothing was played, so nothing is exchanged and the queue is not asked for`() = phone { p ->
        val before = p.kept
        val starts = p.starts
        p.pass(3 * DAY)
        assertEquals(before, p.kept)
        assertEquals(emptyList<String>(), p.server.files)
        assertEquals(List(3) { listOf("stations", "plays 0") }.flatten(), lists.requests)
        assertEquals("one wake-up a day", 3, p.starts - starts)
    }

    @Test fun `songs that were only skipped are not exchanged`() = phone { p ->
        val before = p.kept
        before.take(5).forEach { p.downloads.heard(anna.owner, "one", it, played = false) }
        p.pass(DAY)
        assertEquals(before, p.kept)
        assertEquals(emptyList<String>(), p.server.files)
        assertEquals("but they had their turn", before.take(5).toSet(), p.offline().takeLast(5).toSet())
    }

    @Test fun `what was played on another device is exchanged too, and what was played on another station is not`() = phone { p ->
        val before = p.kept
        p.pass(HOUR)
        lists.play("one", before[3], before[7])
        lists.play("two", before[8])
        p.pass(DAY)
        assertEquals(before - before[3] - before[7], p.kept.take(98))
        assertEquals(100, p.kept.size)
    }

    @Test fun `what was played on another device counts also when the station was read again on the same day`() = phone { p ->
        val before = p.kept
        p.pass(HOUR)
        lists.play("one", before[3])
        p.pass(3 * HOUR)
        p.downloads.touch(anna.owner, Source.station("one"))
        p.pass(DAY)
        assertFalse(before[3] in p.kept)
        assertEquals(100, p.kept.size)
    }

    @Test fun `a play that still waits in the outbox does not come back as an unheard song`() = phone(pool = 120) { p ->
        val before = p.kept
        val played = before.take(30)
        p.waiting.value = chosen(plays = mapOf("one" to played.toSet()))
        p.plays(*played.toTypedArray(), tells = false)
        p.pass(DAY)
        assertEquals("the 20 others came, and 10 of the played ones had to stay, the first of them first", before.drop(30), p.kept.take(70))
        assertEquals((List(120) { "s$it" } - before.toSet()).toSet(), p.kept.subList(70, 90).toSet())
        assertEquals(played.take(10), p.kept.drop(90))
    }

    @Test fun `a play on this station of a song that is not kept is not unheard either`() = phone(pool = 101, most = 100) { p ->
        val other = (List(101) { "s$it" } - p.kept.toSet()).single()
        // It was streamed, and the play waits.
        p.waiting.value = chosen(plays = mapOf("one" to setOf(other)))
        val chosen = p.waiting.value
        val queue = p.wait { lists.queue(anna, "one") }.value!!
        assertEquals(other, chosen.over(queue, "one").last().id)
    }

    @Test fun `a station smaller than the number keeps all its songs, and downloads nothing again`() = phone(pool = 20) { p ->
        val before = p.kept
        p.plays(*before.take(5).toTypedArray())
        p.pass(DAY)
        assertEquals(before.drop(5) + before.take(5), p.kept)
        assertEquals(emptyList<String>(), p.server.files)
        assertEquals("its queue would tell nothing new", listOf("stations", "plays 0"), lists.requests)
        assertEquals("what was heard stays heard", before.drop(5) + before.take(5), p.offline())
    }

    @Test fun `new songs of the library come to a small station`() = phone(pool = 20) { p ->
        p.server.has("new")
        lists.stations.getValue("one").pool += "new"
        p.pass(DAY)
        assertTrue("new" in p.here)
        assertEquals(listOf("new"), p.server.files)
    }

    @Test fun `a daily mix has other songs each morning`() = phone(pool = 50) { p ->
        val now = List(50) { "s${it + 30}" }.also { p.server.has(*it.drop(20).toTypedArray(), size = 100) }
        lists.stations.getValue("one").apply {
            pool = now
            changedAt++
        }
        p.pass(DAY)
        assertEquals(now.toSet(), p.kept.toSet())
        assertEquals("the 20 that stayed are not downloaded again", 30, p.server.files.size)
    }

    // --- What the player has ---------------------------------------------------------------------

    @Test fun `what plays and what plays next keeps its file, until the player is done`() = phone { p ->
        val before = p.kept
        p.plays(*before.take(10).toTypedArray())
        val line = setOf(before[9], before[10])
        p.downloads.playerHas(line)
        p.pass(DAY)
        assertFalse(before[9] in p.kept)
        assertNotNull(p.bytesOf(before[9]))
        assertNull(p.bytesOf(before[8]))
        assertEquals(101, p.onDisk.size)
        p.downloads.playerHas(emptySet())
        p.pass(DAY)
        assertNull(p.bytesOf(before[9]))
        assertNull(p.shelf.lists[DownloadList.keyOf(Downloads.InPlayer)])
        assertEquals(100, p.onDisk.size)
    }

    @Test fun `the song that playback goes on with is still there after the app was ended`() = phone { p ->
        val before = p.kept
        p.plays(*before.take(3).toTypedArray())
        p.resumes = setOf(before[2])
        p.restart()
        p.pass(DAY)
        assertFalse(before[2] in p.kept)
        assertNotNull(p.bytesOf(before[2]))
        assertNull(p.bytesOf(before[1]))
    }

    // --- Without the server ----------------------------------------------------------------------

    @Test fun `it plays all songs before one comes again, and what was heard survives a restart`() = phone(pool = 60, most = 50) { p ->
        p.network.value = null
        val order = p.kept
        val heard = mutableListOf<String>()
        repeat(120) { n ->
            val next = p.offline().first()
            heard += next
            p.downloads.heard(anna.owner, "one", next, played = n % 3 != 0)
            p.pass(1)
            if (n % 17 == 0) p.restart() else p.pass(MINUTE)
        }
        assertEquals("in the saved order", order, heard.take(50))
        assertEquals("then those heard longest ago", order, heard.subList(50, 100))
    }

    @Test fun `the order of what was heard holds when the clock goes back`() = phone(pool = 10) { p ->
        p.downloads.heard(anna.owner, "one", p.kept[0], played = true)
        p.clockOff = -30 * DAY
        p.downloads.heard(anna.owner, "one", p.kept[1], played = true)
        assertEquals(p.kept.take(2), p.offline().takeLast(2))
    }

    @Test fun `songs that are not here yet, banned or hidden are not in it`() = phone(pool = 10) { p ->
        val (missing, banned, hidden) = p.kept
        p.network.value = null
        p.downloads.broken(p.wait { fileOf(missing) }!!)
        p.chosen.value = mapOf(banned to true)
        p.waiting.value = chosen(hide("one", hidden) to true)
        p.pass(1)
        assertEquals(7, p.offline().size)
        assertTrue(listOf(missing, banned, hidden).none { it in p.offline() })
        assertFalse("a hidden song leaves at once", hidden in p.kept)
    }

    @Test fun `a station that is not downloaded has no songs, and nobody hears of another user`() = phone { p ->
        assertNull(p.wait { stationSongs("two") })
        p.signIn(ben)
        assertNull(p.wait { stationSongs("one") })
        p.downloads.heard(anna.owner, "one", "s1", played = true)
        p.signIn(anna)
        assertEquals(100, p.offline().size)
        assertEquals(emptyMap<String, Any>(), p.shelf.turns)
    }

    // --- What the user does with a station -------------------------------------------------------

    @Test fun `for a hidden song another one comes, as soon as the server knows`() = phone { p ->
        val hidden = p.kept[4]
        p.waiting.value = chosen(hide("one", hidden) to true)
        p.pass(1)
        assertEquals(99, p.kept.size)
        assertNull(p.bytesOf(hidden))
        lists.stations.getValue("one").hidden += hidden
        p.waiting.value = Chosen()
        p.pass(MINUTE)
        assertEquals(100, p.kept.size)
        assertFalse(hidden in p.kept)
        assertEquals("without the plays: nothing says that there are some", listOf("stations", "queue one", "hidden one"), lists.requests)
    }

    @Test fun `a song that was hidden on another device goes with the next refresh`() = phone { p ->
        val hidden = p.kept[4]
        lists.stations.getValue("one").hidden += hidden
        p.pass(DAY)
        assertFalse(hidden in p.kept)
        assertEquals(100, p.kept.size)
    }

    @Test fun `for a banned song another one comes with the next refresh`() = phone { p ->
        val banned = p.kept[4]
        p.chosen.value = mapOf(banned to true)
        lists.banned += banned
        p.server.banned += banned
        p.pass(1)
        assertNull(p.bytesOf(banned))
        p.chosen.value = emptyMap()
        p.pass(DAY)
        assertFalse(banned in p.kept)
        assertEquals(100, p.here.size)
    }

    @Test fun `a station that was edited loses the songs that do not fit any more`() = phone(pool = 500) { p ->
        val before = p.kept
        val fits = List(500) { "s$it" }.filterIndexed { i, _ -> i % 5 == 0 }
        lists.stations.getValue("one").apply {
            pool = fits
            rules = "house"
            changedAt++
        }
        p.downloads.touch(anna.owner, one)
        p.pass(MINUTE)
        assertEquals(fits.toSet(), p.kept.toSet())
        assertTrue("those that still fit were not downloaded again", p.server.files.none { it in before })
    }

    @Test fun `another name is only another name`() = phone { p ->
        val before = p.kept
        lists.stations.getValue("one").apply {
            name = "New name"
            changedAt++
        }
        p.downloads.touch(anna.owner, one)
        p.pass(MINUTE)
        assertEquals("New name", p.list?.source?.name)
        assertEquals(before, p.kept)
        assertEquals(emptyList<String>(), p.server.files)
    }

    @Test fun `a smaller number takes the played songs first, and a larger one asks for more`() = phone { p ->
        val before = p.kept
        p.plays(*before.take(10).toTypedArray())
        p.downloads.setStationSize(50)
        p.pass(1)
        assertEquals(before.subList(10, 60), p.kept)
        assertEquals(50, p.onDisk.size)
        p.downloads.setStationSize(200)
        p.pass(HOUR)
        assertEquals(200, p.kept.size)
        assertEquals(before.subList(10, 60), p.kept.take(50))
        p.restart()
        assertEquals("it is saved", 200, p.downloads.stationSize)
        p.wait { removeAll() }
        p.pass(1)
        assertEquals("and stays when all is removed", 200, p.downloads.stationSize)
    }

    // --- A station that is gone ------------------------------------------------------------------

    @Test fun `it goes only when the server says twice that it is gone`() = phone { p ->
        lists.stations.clear()
        p.pass(DAY)
        assertEquals(listOf("stations", "plays 0", "station one"), lists.requests)
        assertNull(p.list)
        p.assertAllHere()
    }

    @Test fun `the station of a playlist that was deleted on another device goes with its files`() = phone { p ->
        lists.stations.getValue("one").rules = "station;p1"
        p.pass(DAY)
        assertEquals("one", p.shelf.stationOf("p1")?.source?.id)
        lists.stations.clear()
        // The app hears of it when it asks for the playlist.
        p.downloads.touchStationOf(anna.owner, "p1")
        p.pass(MINUTE)
        assertNull(p.list)
        assertTrue(p.onDisk.isEmpty())
    }

    @Test fun `the station of a playlist is read again when the playlist changed after it was read`() = phone { p ->
        lists.stations.getValue("one").apply {
            rules = "station;p1"
            changedAt = 1_000
        }
        p.pass(DAY)
        lists.requests.clear()
        p.downloads.touchStationOf(anna.owner, "p1", changedAt = 1_000)
        p.downloads.touchStationOf(anna.owner, "p2", changedAt = 5_000)
        p.pass(MINUTE)
        assertEquals(emptyList<String>(), lists.requests)
        lists.stations.getValue("one").changedAt = 2_000
        p.downloads.touchStationOf(anna.owner, "p1", changedAt = 2_000)
        p.pass(MINUTE)
        assertTrue("queue one" in lists.requests)
    }

    @Test fun `no error takes a station or a song from the phone`() = phone { p ->
        val before = p.kept
        p.plays(before[0])
        for (answer in listOf(Answer.Refused(404), Answer.Refused(403), Answer.Failed(500), Answer.None(false), Answer.Wait(60_000))) {
            for (request in listOf("stations", "plays 0", "queue one", "hidden one")) {
                lists.instead.clear()
                lists.instead[request] = answer
                p.pass(DAY + HOUR)
                assertTrue("$request: $answer", p.kept.containsAll(before.drop(1)))
            }
        }
        lists.instead.clear()
        lists.stations.clear()
        lists.instead["station one"] = Answer.Failed(502)
        p.pass(DAY)
        assertTrue(p.kept.containsAll(before.drop(1)))
        lists.instead.clear()
        lists.instead["stations"] = Answer.SignedOut
        p.pass(5 * DAY)
        assertTrue("a session that is over", p.kept.containsAll(before.drop(1)))
    }

    @Test fun `an empty queue of a station that has songs says nothing`() = phone(pool = 50) { p ->
        val before = p.kept
        lists.stations.getValue("one").changedAt++
        lists.givesNothing = true
        p.pass(DAY)
        assertEquals(before, p.kept)
        lists.givesNothing = false
        lists.stations.getValue("one").pool = emptyList()
        p.pass(DAY)
        assertEquals("both say so", emptyList<String>(), p.kept)
        assertNotNull("it can have songs again", p.list)
        lists.stations.getValue("one").pool = before
        p.pass(DAY)
        assertEquals(before.toSet(), p.here.toSet())
    }

    @Test fun `a server that refuses everything is left alone`() = phone { p ->
        List(8) { "x$it" }.forEach { id ->
            p.wait { change(anna) { put(station(id), songs("s1")) } }
        }
        p.pass(MINUTE)
        lists.requests.clear()
        lists.stations.clear()
        List(8) { "x$it" }.plus("one").forEach { lists.instead["station $it"] = Answer.Refused(403) }
        p.pass(DAY - 2 * MINUTE)
        val asked = lists.requests.filter { it.startsWith("station ") }
        assertEquals("each once in a day", asked.distinct(), asked)
        assertTrue("and three at most, then a longer wait", lists.requests.joinToString(" ").split("stations").all { it.split("station ").size <= 4 })
        assertEquals("nothing is lost", 9, p.shelf.lists.size)
    }

    // --- In between ------------------------------------------------------------------------------

    @Test fun `the user turns it off while it is read, and it stays off`() = phone { p ->
        p.plays(p.kept[0])
        lists.onAsk = { if (it == "queue one") p.downloads.let { d -> p.sideways { d.change(anna) { remove(one) } } } }
        p.pass(DAY)
        assertNull(p.list)
        p.assertAllHere()
    }

    @Test fun `a refresh that the server ends in the middle goes on later, and does nothing twice`() = phone { p ->
        val before = p.kept
        p.plays(before[0])
        lists.instead["queue one"] = Answer.Failed(502)
        p.pass(DAY - 5 * MINUTE)
        lists.instead.clear()
        p.pass(HOUR)
        assertEquals(before.drop(1), p.kept.take(99))
        assertEquals(1, p.server.files.size)
    }

    @Test fun `the app is killed at any moment of a refresh`() = phone { p ->
        val before = p.kept
        p.plays(*before.take(5).toTypedArray())
        p.pass(DAY - HOUR)
        repeat(60) {
            p.pass(701)
            p.restart()
        }
        p.pass(DAY)
        assertEquals(before.drop(5), p.kept.take(95))
        assertEquals(p.kept.toSet(), p.here.toSet())
        assertEquals(100, p.onDisk.size)
    }

    @Test fun `requests of the lists keep half a second apart, and carry the token of their session`() = phone { p ->
        p.plays(p.kept[0])
        lists.times.clear()
        lists.tokens.clear()
        p.pass(DAY)
        assertTrue(lists.times.zipWithNext().all { (a, b) -> b - a >= 500 })
        assertEquals(setOf(anna.token), lists.tokens.toSet())
    }

    @Test fun `on mobile data nothing is asked for`() = phone { p ->
        p.plays(p.kept[0])
        p.network.value = p.mobile
        p.pass(3 * DAY)
        assertEquals(emptyList<String>(), lists.requests)
        p.network.value = p.wifi
        p.pass(HOUR)
        assertEquals(100, p.here.size)
        assertFalse(lists.requests.isEmpty())
    }

    @Test fun `the number of songs is one of the user`() = phone { p ->
        p.downloads.setStationSize(50)
        p.signIn(ben)
        assertEquals(100, p.downloads.stationSize)
        p.signIn(anna)
        assertEquals(50, p.downloads.stationSize)
    }

    @Test fun `an unknown list is never asked for`() = phone { p ->
        p.wait { change(anna) { put(Source("later", "x", "New kind"), songs("s1")) } }
        p.downloads.touch(anna.owner, Source("later", "x"))
        p.pass(DAY)
        assertEquals(listOf("stations", "plays 0"), lists.requests)
    }
}
