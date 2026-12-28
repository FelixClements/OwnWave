package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.api.models.Quality
import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.data.FileAnswer
import io.github.felixclements.ownwave.data.Net
import io.github.felixclements.ownwave.outbox.DAY
import io.github.felixclements.ownwave.outbox.HOUR
import io.github.felixclements.ownwave.outbox.MINUTE
import io.github.felixclements.ownwave.outbox.SECOND
import io.github.felixclements.ownwave.outbox.anna
import io.github.felixclements.ownwave.outbox.ben
import io.github.felixclements.ownwave.outbox.owner
import io.github.felixclements.ownwave.outbox.session
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The songs on the phone (ADR 0014). */
@OptIn(ExperimentalCoroutinesApi::class)
class DownloadsTest {
    @get:Rule val folder = TemporaryFolder()

    private val one = station("one")
    private val two = Source.Liked

    private fun phone(body: suspend TestScope.(DownloadPhone) -> Unit) = runTest {
        val phone = DownloadPhone(this, folder.newFolder())
        phone.pass(1)
        body(phone)
    }

    // --- One file for each song ------------------------------------------------------------------

    @Test fun `what a list wants is downloaded, byte by byte, in its order`() = phone { p ->
        p.server.has("a", "b", "c")
        p.put(one, "c", "a", "b")
        p.pass(MINUTE)
        p.assertAllHere("a", "b", "c")
        assertEquals(listOf("c", "a", "b"), p.server.files)
        assertEquals(DownloadStatus.IDLE, p.status)
        assertEquals("the titles stay with them", "Song a", p.shelf.songs["a"]?.song?.title)
    }

    @Test fun `a song in two lists is one file, and goes with the last of them`() = phone { p ->
        p.server.has("a", "b", "c")
        p.put(one, "a", "b")
        p.put(two, "b", "c")
        p.pass(MINUTE)
        assertEquals("the list that was asked for last comes first", listOf("b", "c", "a"), p.server.files)
        p.remove(one)
        p.pass(MINUTE)
        p.assertAllHere("b", "c")
        p.remove(two)
        p.pass(MINUTE)
        p.assertAllHere()
        assertEquals(0L, p.downloads.state.value.used)
    }

    @Test fun `what the user does asks Android for one job, not two`() = phone { p ->
        p.server.has("a", "b")
        p.put(one, "a")
        p.pass(HOUR)
        assertEquals(1, p.asks)
        p.downloads.pause()
        p.put(one, "a", "b")
        p.downloads.resume()
        p.pass(HOUR)
        p.assertAllHere("a", "b")
        assertEquals(2, p.asks)
        assertEquals(2, p.starts)
    }

    @Test fun `a song that moves to another list in one change is not downloaded again`() = phone { p ->
        p.server.has("a", "b")
        p.put(one, "a")
        p.pass(MINUTE)
        p.wait {
            change(anna) {
                put(one, songs("b"))
                put(two, songs("a"))
            }
        }
        p.pass(MINUTE)
        p.wait {
            change(anna) {
                remove(two)
                put(one, songs("a", "b"))
            }
        }
        p.pass(MINUTE)
        p.assertAllHere("a", "b")
        assertEquals(listOf("a", "b"), p.server.files)
    }

    @Test fun `hundreds of songs come and go in one line of the list`() = phone { p ->
        val ids = Array(800) { "s$it" }
        p.network.value = null
        p.put(one, *ids)
        val list = p.root.walk().single { it.name == "list" }
        assertEquals(1, list.readLines().size)
        p.remove(one)
        assertEquals(2, list.readLines().size)
        assertEquals(emptyMap<String, Any>(), p.shelf.songs)
    }

    @Test fun `the same song again keeps its file, and gets the new title`() = phone { p ->
        p.server.has("a")
        p.put(one, "a")
        p.pass(MINUTE)
        p.wait { change(anna) { put(one, listOf(song("a").copy(title = "New"))) } }
        p.pass(MINUTE)
        p.assertAllHere("a")
        assertEquals("New", p.shelf.songs["a"]?.song?.title)
        assertEquals(listOf("a"), p.server.files)
    }

    @Test fun `never more than two at once`() = phone { p ->
        val ids = Array(30) { "s$it" }
        p.server.has(*ids, size = MB)
        p.put(one, *ids)
        p.pass(MINUTE)
        p.assertAllHere(*ids)
        assertEquals(2, p.server.mostAtOnce)
        assertEquals("one start of the app is enough", 1, p.starts)
    }

    @Test fun `a song that is added while others come does not wait for the covers`() = phone { p ->
        val ids = Array(100) { "s$it" }
        p.server.has(*ids, "new")
        p.put(one, *ids)
        while ("cover s5" !in p.server.requests) p.pass(100)
        p.put(two, "new")
        p.pass(2 * SECOND)
        assertTrue("new" in p.here)
        p.pass(5 * MINUTE)
        assertEquals("each cover once", 101, p.server.requests.filter { it.startsWith("cover") }.toSet().size)
        assertEquals(101, p.server.requests.count { it.startsWith("cover") })
    }

    @Test fun `a cover is saved once for a release, and goes with its last song`() = phone { p ->
        p.server.has("a", "b")
        val release = songs("a", "b").map { it.copy(releaseId = "r") }
        p.wait { change(anna) { put(one, release) } }
        p.pass(MINUTE)
        assertEquals(1, p.server.requests.count { it.startsWith("cover") })
        assertNotNull(p.downloads.coverOf("a"))
        assertEquals(p.downloads.coverOf("r"), p.downloads.coverOf("b"))
        val file = p.downloads.coverOf("r")!!
        assertTrue(file.exists())
        p.wait { change(anna) { put(one, release.take(1)) } }
        assertTrue(file.exists())
        p.remove(one)
        assertFalse(file.exists())
        assertNull(p.downloads.coverOf("r"))
    }

    // --- Parts -----------------------------------------------------------------------------------

    @Test fun `a connection that breaks costs less than a megabyte`() = phone { p ->
        p.server.has("a", size = 5 * MB + 17)
        p.server.cuts["a"] = ArrayDeque(listOf(3 * MB + 500))
        p.put(one, "a")
        p.pass(MINUTE)
        p.assertAllHere("a")
        assertEquals(listOf("a", "a from ${3 * MB}"), p.server.files)
    }

    @Test fun `a song that changed between two halves is never a mix of the two`() = phone { p ->
        for (ignores in listOf(false, true)) {
            p.server.ignoresParts = ignores
            p.server.has("a", size = 5 * MB)
            val before = p.server.sounds.getValue("a").bytes
            p.server.cuts["a"] = ArrayDeque(listOf(3 * MB))
            var changed = false
            p.server.onRead = { _, at ->
                if (at == 3 * MB && !changed) p.server.has("a", size = 5 * MB)
                changed = changed || at == 3 * MB
            }
            p.put(one, "a")
            p.pass(MINUTE)
            assertFalse(before.contentEquals(p.server.sounds.getValue("a").bytes))
            p.assertAllHere("a")
            p.remove(one)
        }
        assertEquals(listOf("a", "a from ${2 * MB}", "a", "a", "a from ${2 * MB}"), p.server.files)
    }

    @Test fun `a song that changes each time is left for some hours`() = phone { p ->
        p.server.always["a"] = FileAnswer.Another
        p.server.has("a")
        p.put(one, "a")
        p.pass(HOUR)
        assertTrue("${p.server.files}", p.server.files.size in 2..5)
    }

    @Test fun `bytes after the last full step are not believed after a crash`() = phone { p ->
        p.server.has("a", size = 5 * MB)
        p.server.onRead = { _, at -> if (at == 3 * MB + 512 * 1024) p.server.online = false }
        p.put(one, "a")
        p.pass(SECOND)
        p.kill()
        // The power went off: the phone knows how long the file was, and not what was in it.
        val part = p.onDisk.single()
        val bytes = part.readBytes()
        assertTrue(bytes.size > 3 * MB)
        bytes.fill(0, 3 * MB)
        part.writeBytes(bytes)
        p.server.online = true
        p.start()
        p.pass(10 * MINUTE)
        p.assertAllHere("a")
        assertEquals("a from ${3 * MB}", p.server.files.last())
    }

    @Test fun `killed at any moment, everything is here in the end and nothing else`() {
        for (at in 1L..400L step 7) phone { p ->
            p.server.has("a", "b", "c", size = 2 * MB + 100)
            p.put(one, "a", "b")
            p.pass(at)
            p.restart()
            p.wait {
                change(anna) {
                    put(two, songs("c"))
                    put(one, songs("b"))
                }
            }
            p.pass(at)
            p.restart()
            p.pass(MINUTE)
            p.assertAllHere("b", "c")
        }
    }

    @Test fun `a file that no line names is removed, and a line whose file is gone gets a new one`() = phone { p ->
        p.server.has("a", "b")
        p.put(one, "a", "b")
        p.pass(MINUTE)
        p.kill()
        val gone = p.onDisk.first { it.name.startsWith("a.") }
        val stray = File(gone.parentFile, "a.stray").apply { writeText("half") }
        assertTrue(gone.delete())
        p.start()
        p.pass(MINUTE)
        assertFalse(stray.exists())
        p.assertAllHere("a", "b")
        assertEquals(listOf("a", "b", "a"), p.server.files)
    }

    // --- What the server says --------------------------------------------------------------------

    @Test fun `gone is asked about, and then removed from every list`() = phone { p ->
        p.server.has("b")
        p.put(one, "a", "b")
        p.pass(MINUTE)
        p.assertAllHere("b")
        assertEquals(setOf("b"), p.shelf.songs.keys)
        assertEquals(listOf("b"), p.shelf.lists.values.single().songs)
        assertEquals(listOf("check 0", "bans", "a", "b", "check 1", "cover b"), p.server.requests)
    }

    @Test fun `an empty answer alone removes nothing`() = phone { p ->
        p.server.has("a")
        p.server.always["a"] = FileAnswer.Gone
        p.put(one, "a")
        p.pass(5 * HOUR)
        assertEquals(listOf("a"), p.server.files)
        p.server.always.clear()
        p.pass(2 * HOUR)
        p.assertAllHere("a")
    }

    @Test fun `a server from before downloads is asked once a day, and gets no request for a song`() = phone { p ->
        p.server.isOld = true
        p.server.has("a")
        p.put(one, "a")
        p.pass(MINUTE)
        assertEquals(listOf("check 0"), p.server.requests)
        assertEquals(DownloadStatus.TOO_OLD, p.status)
        p.restart()
        p.downloads.hurry()
        p.pass(DAY - HOUR)
        assertEquals(listOf("check 0"), p.server.requests)
        p.known.clear()
        p.server.isOld = false
        p.pass(2 * HOUR)
        p.assertAllHere("a")
    }

    @Test fun `what the outbox knows is not asked again`() = phone { p ->
        p.server.has("a")
        p.known[anna.owner.server] = false
        p.put(one, "a")
        p.pass(HOUR)
        assertEquals(emptyList<String>(), p.server.requests)
        assertEquals(DownloadStatus.TOO_OLD, p.status)
    }

    @Test fun `a server that was rolled back gets one request for a song`() = phone { p ->
        p.server.has("a", "b", "c")
        p.put(one, "a")
        p.pass(MINUTE)
        p.server.isOld = true
        p.put(two, "b", "c")
        p.pass(HOUR)
        assertTrue("${p.server.files}", p.server.files.size in 2..3)
        assertEquals(listOf("a"), p.here)
        assertEquals(DownloadStatus.TOO_OLD, p.status)
    }

    @Test fun `a song that cannot be converted waits for hours, and others go on`() = phone { p ->
        p.server.has("a", "b")
        p.server.always["a"] = FileAnswer.Broken
        p.put(one, "a", "b")
        p.pass(5 * HOUR)
        assertEquals(listOf("a", "b"), p.server.files)
        p.pass(2 * HOUR)
        assertEquals(2, p.server.files.count { it == "a" })
        p.restart()
        p.pass(11 * HOUR)
        assertEquals("longer each time", 2, p.server.files.count { it == "a" })
        p.server.always.clear()
        p.pass(2 * HOUR)
        p.assertAllHere("a", "b")
    }

    @Test fun `a song that is not ready waits as long as the server says, and others come meanwhile`() = phone { p ->
        p.server.has("a", "b", "c")
        p.server.instead["a"] = ArrayDeque(listOf(FileAnswer.NotReady(5 * SECOND)))
        p.put(one, "a", "b", "c")
        p.pass(4 * SECOND)
        p.assertAllHere("b", "c")
        p.pass(4 * SECOND)
        p.assertAllHere("a", "b", "c")
        assertEquals(listOf("a", "b", "c", "a"), p.server.files)
        assertEquals(1, p.starts)
    }

    @Test fun `while the music folder is away there are few requests`() = phone { p ->
        val ids = Array(50) { "s$it" }
        p.server.has(*ids)
        p.server.forAll = FileAnswer.NotReady(300 * SECOND)
        p.put(one, *ids)
        p.pass(HOUR)
        assertTrue("${p.server.files.size}", p.server.files.size <= 40)
        p.server.forAll = null
        p.pass(HOUR)
        p.assertAllHere(*ids)
    }

    @Test fun `after a 429 nothing is asked until the time that it says, also after a restart`() = phone { p ->
        p.server.has("a", "b", "c", "d")
        p.server.instead["a"] = ArrayDeque(listOf(FileAnswer.Other(Answer.Wait(10 * MINUTE))))
        p.put(one, "a", "b", "c", "d")
        p.pass(MINUTE)
        val before = p.server.requests.size
        p.restart()
        p.downloads.hurry()
        p.pass(8 * MINUTE)
        assertEquals(before, p.server.requests.size)
        p.pass(3 * MINUTE)
        p.assertAllHere("a", "b", "c", "d")
    }

    @Test fun `a server that always says to wait a moment does not keep the phone awake`() = phone { p ->
        p.server.has("a", "b")
        for (wait in listOf(null, SECOND, 2 * MINUTE)) {
            for (all in listOf(true, false)) {
                p.server.checks = Answer.Wait(wait).takeIf { all }
                p.server.forAll = FileAnswer.Other(Answer.Wait(wait))
                p.put(one, "a", "b")
                val tries = p.server.tries
                val starts = p.starts
                p.pass(DAY)
                assertTrue("$wait $all: ${p.server.tries - tries}", p.server.tries - tries < 120)
                assertTrue("$wait $all: ${p.starts - starts}", p.starts - starts < 14)
            }
        }
    }

    @Test fun `a request that got a 4xx is never sent again, unless the user wants it`() = phone { p ->
        p.server.has("a", "b")
        p.server.always["a"] = FileAnswer.Other(Answer.Refused(400))
        p.put(one, "a", "b")
        p.pass(MINUTE)
        repeat(5) {
            p.restart()
            p.downloads.hurry()
            p.pass(DAY)
        }
        assertEquals(1, p.server.files.count { it == "a" })
        assertTrue(p.shelf.songs.getValue("a").refused)
        p.server.always.clear()
        p.downloads.retry()
        p.pass(MINUTE)
        p.assertAllHere("a", "b")
    }

    @Test fun `three refusals in a row are a pause`() = phone { p ->
        val ids = Array(50) { "s$it" }
        p.server.has(*ids)
        p.server.forAll = FileAnswer.Other(Answer.Refused(403))
        p.put(one, *ids)
        p.pass(2 * MINUTE)
        assertTrue("${p.server.files.size}", p.server.files.size in 3..4)
        p.pass(6 * MINUTE)
        assertTrue("${p.server.files.size}", p.server.files.size in 5..8)
        assertEquals("no song twice", p.server.files.toSet().size, p.server.files.size)
    }

    @Test fun `a 401 stops everything, and what is here stays`() = phone { p ->
        p.server.has("a", "b", "c", "d")
        p.put(one, "a")
        p.pass(MINUTE)
        p.server.forAll = FileAnswer.Other(Answer.SignedOut)
        p.put(two, "b", "c", "d")
        p.pass(HOUR)
        assertTrue("${p.server.files}", p.server.files.size in 2..3)
        assertEquals(listOf("a"), p.here)
    }

    @Test fun `a login page is tried a few times, and nothing of it is kept`() = phone { p ->
        val ids = Array(20) { "s$it" }
        p.server.has(*ids)
        p.known[anna.owner.server] = true
        p.server.checks = Answer.None(reached = false)
        p.server.forAll = FileAnswer.Other(Answer.None(reached = false))
        p.put(one, *ids)
        p.pass(DAY)
        assertTrue("${p.server.tries}", p.server.tries < 60)
        assertEquals(emptyList<File>(), p.onDisk)
        assertEquals(DownloadStatus.AWAY, p.status)
        p.server.checks = null
        p.server.forAll = null
        p.pass(5 * HOUR)
        p.assertAllHere(*ids)
    }

    @Test fun `a server that is away all day costs a few starts, and opening the app ends the pause`() = phone { p ->
        p.server.has("a")
        p.server.online = false
        p.put(one, "a")
        p.pass(DAY)
        assertTrue("${p.starts}", p.starts in 5..12)
        assertEquals(DownloadStatus.AWAY, p.status)
        p.server.online = true
        p.downloads.hurry()
        p.pass(SECOND)
        p.assertAllHere("a")
    }

    @Test fun `an answer that is always cut does not go on without an end`() = phone { p ->
        p.server.has("a", size = 3 * MB)
        p.server.cuts["a"] = ArrayDeque(List(1000) { 1000 })
        p.put(one, "a")
        p.pass(DAY)
        assertTrue("${p.server.files.size}", p.server.files.size < 60)
        assertEquals(emptyList<String>(), p.here)
    }

    // --- Networks --------------------------------------------------------------------------------

    @Test fun `mobile data in the middle of a song pauses it, and Wi-Fi goes on from there`() = phone { p ->
        p.server.has("a", size = 5 * MB)
        p.server.onRead = { _, at -> if (at == 3 * MB) p.network.value = p.mobile }
        p.put(one, "a")
        p.pass(HOUR)
        assertEquals(listOf("a"), p.server.files)
        assertEquals(DownloadStatus.WAITS, p.status)
        p.server.onRead = { _, _ -> }
        p.network.value = p.wifi
        p.pass(6 * HOUR)
        p.assertAllHere("a")
        assertEquals("a from ${2 * MB}", p.server.files.last())
    }

    @Test fun `a job that Android ends in the middle of two songs goes on with both`() = phone { p ->
        p.server.has("a", "b", size = 5 * MB)
        p.put(one, "a", "b")
        p.pass(80)
        p.endJob()
        p.pass(HOUR)
        p.assertAllHere("a", "b")
        assertEquals(2, p.starts)
        assertEquals(1, p.server.files.count { it.startsWith("a from ") })
    }

    @Test fun `with the switch off mobile data is fine, but not abroad`() = phone { p ->
        p.server.has("a", "b")
        p.network.value = p.mobile
        p.put(one, "a")
        p.pass(HOUR)
        assertEquals(0, p.server.tries)
        p.settings.value = DownloadSettings(wifiOnly = false)
        p.pass(MINUTE)
        p.assertAllHere("a")
        p.network.value = Net(3, metered = true, roaming = true)
        p.put(one, "a", "b")
        p.pass(HOUR)
        p.assertAllHere("a")
        assertEquals(DownloadStatus.WAITS, p.status)
    }

    @Test fun `the switch counts at once, in the middle of a song`() = phone { p ->
        p.server.has("a", size = 5 * MB)
        p.settings.value = DownloadSettings(wifiOnly = false)
        p.network.value = p.mobile
        p.server.onRead = { _, at -> if (at == 3 * MB) p.settings.value = DownloadSettings(wifiOnly = true) }
        p.put(one, "a")
        p.pass(DAY - HOUR)
        assertEquals(listOf("a"), p.server.files)
        val starts = p.starts
        assertTrue("$starts", starts <= 2)
        p.network.value = p.wifi
        p.pass(MINUTE)
        p.assertAllHere("a")
    }

    @Test fun `nothing is downloaded before the settings were read`() = phone { p ->
        p.settings.value = null
        p.restart()
        p.server.has("a")
        p.put(one, "a")
        p.pass(HOUR)
        assertEquals(0, p.server.tries)
    }

    @Test fun `downloads leave the connection to a song that is streamed`() = phone { p ->
        p.server.has("a", size = 8 * MB)
        var read = 0
        p.server.onRead = { _, at -> read = at }
        p.put(one, "a")
        while (read < 3 * MB) p.pass(1)
        p.downloads.playerNeedsNetwork(true)
        p.pass(1)
        val before = read
        p.pass(MINUTE)
        assertTrue("$before $read", read - before <= 64 * 1024)
        p.downloads.playerNeedsNetwork(false)
        p.pass(MINUTE)
        p.assertAllHere("a")
        assertEquals(listOf("a"), p.server.files)
    }

    // --- Space -----------------------------------------------------------------------------------

    @Test fun `500 MB stay free, it is said once, and downloads go on by themselves`() = phone { p ->
        p.server.has("a", "b", "c", "d", size = 4 * MB)
        p.room = Downloads.MIN_FREE + 9 * MB
        p.put(one, "a", "b", "c", "d")
        p.pass(MINUTE)
        assertEquals(listOf("a", "b"), p.here)
        assertEquals(DownloadStatus.FULL, p.status)
        assertTrue(p.room - p.onDisk.sumOf { it.length() } >= Downloads.MIN_FREE)
        p.restart()
        p.pass(DAY)
        assertEquals(listOf(DownloadNotice.FULL), p.told)
        assertTrue("${p.server.files}", p.server.files.size <= 6)
        p.room += GB
        p.pass(4 * HOUR)
        p.assertAllHere("a", "b", "c", "d")
        p.room = 0
        p.server.has("e")
        p.put(two, "e")
        p.pass(MINUTE)
        assertEquals("the next time it is said again", 2, p.told.size)
        assertEquals(DownloadStatus.FULL, p.status)
    }

    @Test fun `opening the app goes on when there is room again`() = phone { p ->
        p.server.has("a")
        p.room = 100L * MB
        p.put(one, "a")
        p.pass(MINUTE)
        assertEquals(0, p.server.files.size)
        p.room = GB
        p.downloads.hurry()
        p.pass(SECOND)
        p.assertAllHere("a")
    }

    @Test fun `an app that starts goes on when there is room again`() = phone { p ->
        p.server.has("a", "b")
        p.room = 100L * MB
        p.put(one, "a", "b")
        p.pass(MINUTE)
        p.room = GB
        p.kill()
        p.start()
        p.downloads.hurry()
        p.pass(MINUTE)
        p.assertAllHere("a", "b")
    }

    // --- Changes on the server -------------------------------------------------------------------

    @Test fun `once a day it is asked what changed, in groups of 500`() = phone { p ->
        val ids = Array(1200) { "s$it" }
        p.server.has(*ids, size = 10)
        p.put(one, *ids)
        p.pass(HOUR)
        p.assertAllHere(*ids)
        p.server.requests.clear()
        p.pass(3 * DAY)
        assertEquals(List(3) { listOf("check 500", "check 500", "check 200", "bans") }.flatten(), p.server.requests)
    }

    @Test fun `gone is removed, changed plays until the new one is here, and a new version is kept`() = phone { p ->
        p.server.has("a", "b", "c")
        p.put(one, "a", "b", "c")
        p.pass(HOUR)
        val old = p.server.sounds.getValue("b").bytes
        p.server.sounds -= "a"
        p.server.has("b", size = 3 * MB)
        val c = p.server.sounds.getValue("c")
        p.server.sounds["c"] = Sound(10_000, 3, c.version + "+tags")
        p.server.cuts["b"] = ArrayDeque(listOf(2 * MB))
        var during: ByteArray? = null
        p.server.onRead = { id, at -> if (id == "b" && at == 2 * MB) during = p.downloads.state.value.shelf.songs["b"]?.file?.let { f -> p.onDisk.single { it.name == f.name }.readBytes() } }
        p.pass(DAY)
        assertArrayEquals(old, during)
        p.server.sounds["c"] = c
        p.assertAllHere("b", "c")
        assertEquals(c.version + "+tags", p.shelf.songs["c"]?.file?.version)
        assertEquals(1, p.server.files.count { it == "c" })
    }

    @Test fun `no error, old server or wrong clock removes a download`() = phone { p ->
        p.server.has("a", "b")
        p.put(one, "a", "b")
        p.pass(HOUR)
        for (answer in listOf(Answer.Refused(400), Answer.Refused(404), Answer.Failed(500), Answer.Wait(null), Answer.None(true), Answer.SignedOut)) {
            p.server.checks = answer
            p.known.clear()
            p.pass(3 * DAY)
            assertEquals("$answer", listOf("a", "b"), p.here)
            p.server.checks = null
            p.server.bans = answer
            p.pass(3 * DAY)
            assertEquals("$answer", listOf("a", "b"), p.here)
            p.server.bans = null
            p.restart()
        }
        for (off in listOf(1000 * DAY, -1000 * DAY)) {
            p.clockOff = off
            p.restart()
            p.pass(3 * DAY)
        }
        p.assertAllHere("a", "b")
        assertEquals(listOf("a", "b"), p.server.files)
    }

    @Test fun `a clock that was far ahead holds nothing for longer than a day`() = phone { p ->
        p.server.has("a", "b")
        p.server.always["a"] = FileAnswer.Broken
        p.server.instead["b"] = ArrayDeque(listOf(FileAnswer.Other(Answer.Wait(HOUR))))
        p.clockOff = 1000 * DAY
        p.put(one, "a", "b")
        p.pass(MINUTE)
        assertEquals(emptyList<String>(), p.here)
        p.clockOff = 0
        p.server.always.clear()
        p.restart()
        p.downloads.hurry()
        p.pass(MINUTE)
        p.assertAllHere("a", "b")
    }

    // --- Bans ------------------------------------------------------------------------------------

    @Test fun `a song banned on this phone goes at once, and comes back when it is allowed again`() = phone { p ->
        p.server.has("a", "b")
        p.put(one, "a", "b")
        p.pass(MINUTE)
        p.chosen.value = mapOf("a" to true)
        p.pass(0)
        assertEquals(listOf("b"), p.here)
        assertEquals(1, p.onDisk.size)
        p.pass(HOUR)
        assertEquals(1, p.server.files.count { it == "a" })
        p.chosen.value = mapOf("a" to false)
        p.pass(MINUTE)
        p.assertAllHere("a", "b")
    }

    @Test fun `a song banned elsewhere goes at the next check, unless this phone knows better`() = phone { p ->
        p.server.has("a", "b")
        p.put(one, "a", "b")
        p.pass(HOUR)
        p.server.banned += listOf("a", "b")
        p.chosen.value = mapOf("b" to false)
        p.pass(DAY)
        p.assertAllHere("b")
        p.server.banned.clear()
        p.pass(DAY)
        p.assertAllHere("a", "b")
    }

    @Test fun `a banned song of a list is not downloaded`() = phone { p ->
        p.server.has("a", "b")
        p.wait { change(anna) { put(one, listOf(song("a").copy(banned = true), song("b"))) } }
        p.pass(MINUTE)
        p.assertAllHere("b")
        // The ban is of another copy of it, so the list of banned songs does not have this one.
        p.pass(3 * DAY)
        p.assertAllHere("b")
        p.chosen.value = mapOf("a" to false)
        p.pass(1)
        p.chosen.value = emptyMap()
        p.pass(3 * DAY)
        p.assertAllHere("a", "b")
        p.wait { change(anna) { put(one, listOf(song("a").copy(banned = true), song("b"))) } }
        p.assertAllHere("b")
    }

    // --- Whose they are --------------------------------------------------------------------------

    @Test fun `signing out removes everything`() = phone { p ->
        p.server.has("a", "b", size = 5 * MB)
        p.put(one, "a", "b")
        p.pass(80)
        p.wait { signOut(anna) }
        p.signIn(null)
        p.pass(MINUTE)
        assertEquals(emptyList<File>(), p.root.walk().filter { it.isFile }.toList())
        assertNull(p.jobAt)
        // Signed in once more, with a new token.
        p.signIn(session("anna", token = "new"))
        p.pass(HOUR)
        assertEquals(emptyMap<String, Any>(), p.shelf.lists)
        assertEquals(emptyList<File>(), p.onDisk)
    }

    @Test fun `killed while signing out, nothing comes back`() = phone { p ->
        p.server.has("a", "b")
        p.put(one, "a", "b")
        p.pass(MINUTE)
        // As it is right after the folder got its other name.
        p.kill()
        val dir = p.onDisk.first().parentFile!!
        assertTrue(dir.renameTo(File(p.root, "gone-1")))
        p.start()
        p.pass(MINUTE)
        assertEquals(emptyList<File>(), p.onDisk)
        assertEquals(emptyMap<String, Any>(), p.shelf.lists)
        assertEquals(2, p.server.files.size)
    }

    @Test fun `after a 401 the downloads wait for the same user, and nobody else gets them`() = phone { p ->
        p.server.has("a", "b")
        p.put(one, "a")
        p.pass(MINUTE)
        p.signIn(null)
        assertNull(p.bytesOf("a"))
        assertNull(p.downloads.coverOf("a"))
        assertNull(p.downloads.state.value.owner)
        for (other in listOf(ben, session("anna", server = "https://other.example/"))) {
            p.signIn(other)
            p.pass(MINUTE)
            assertNull(p.bytesOf("a"))
            assertNull(p.downloads.coverOf("a"))
            assertEquals(emptyMap<String, Any>(), p.shelf.songs)
            assertTrue(p.downloads.state.value.others > 10_000)
        }
        p.signIn(session("anna", token = "new"))
        p.pass(MINUTE)
        p.assertAllHere("a")
        assertEquals(listOf("a"), p.server.files)
    }

    @Test fun `a change that is written after a 401 does not empty the list`() = phone { p ->
        p.server.has("a")
        p.put(one, "a")
        p.pass(MINUTE)
        // The list is long enough to be written anew.
        p.settings.value = null
        repeat(600) { p.downloads.pause() }
        p.stickDisk()
        p.downloads.pause()
        p.sessions.value = DownloadPhone.state(null)
        p.pass(1)
        p.freeDisk()
        p.settings.value = DownloadSettings()
        p.signIn(anna)
        p.assertAllHere("a")
        assertEquals(DownloadStatus.PAUSED, p.status)
    }

    @Test fun `the downloads of others can be removed, and only theirs`() = phone { p ->
        p.server.has("a", "b")
        p.put(one, "a")
        p.pass(MINUTE)
        p.signIn(ben)
        p.put(one, "b", by = ben)
        p.pass(MINUTE)
        p.wait { removeOthers() }
        p.pass(1)
        p.assertAllHere("b")
        assertEquals(0L, p.downloads.state.value.others)
    }

    @Test fun `a download is asked for with the token of its own session only`() = phone { p ->
        p.server.has("a", "b", size = 5 * MB)
        p.put(one, "a")
        p.pass(60)
        p.signIn(ben)
        p.pass(MINUTE)
        assertEquals(setOf(anna.token), p.server.tokens.toSet())
        assertFalse(p.wait { change(anna) { put(one, songs("b")) } })
        p.put(one, "b", by = ben)
        val before = p.server.tokens.size
        p.pass(MINUTE)
        assertEquals(setOf(ben.token), p.server.tokens.drop(before).toSet())
        p.wait { fileOf("b") }.let { assertNotNull(it) }
    }

    @Test fun `remove all leaves nothing, and downloads can begin anew`() = phone { p ->
        p.server.has("a", "b", size = 3 * MB)
        p.put(one, "a", "b")
        p.pass(100)
        p.wait { removeAll() }
        p.pass(MINUTE)
        assertEquals(emptyList<File>(), p.onDisk)
        assertEquals(DownloadStatus.IDLE, p.status)
        assertEquals(0L, p.downloads.state.value.used)
        p.put(one, "a")
        p.pass(MINUTE)
        p.assertAllHere("a")
    }

    // --- Pause -----------------------------------------------------------------------------------

    @Test fun `a pause lasts over a restart, and ends with resume`() = phone { p ->
        p.server.has("a", "b", size = 5 * MB)
        p.put(one, "a", "b")
        p.pass(70)
        p.downloads.pause()
        p.pass(HOUR)
        p.restart()
        p.downloads.hurry()
        val before = p.server.requests.size
        p.pass(2 * DAY)
        assertEquals(before, p.server.requests.size)
        assertEquals(DownloadStatus.PAUSED, p.status)
        p.downloads.resume()
        p.pass(MINUTE)
        p.assertAllHere("a", "b")
        assertTrue("${p.server.files}", p.server.files.any { "from" in it })
    }

    @Test fun `resume right after a pause goes on`() = phone { p ->
        p.server.has("a", size = 5 * MB)
        p.put(one, "a")
        p.pass(70)
        p.downloads.pause()
        p.downloads.resume()
        p.pass(MINUTE)
        p.assertAllHere("a")
    }

    // --- What the player gets --------------------------------------------------------------------

    @Test fun `a damaged file is noticed, and downloaded again`() = phone { p ->
        p.server.has("a")
        p.put(one, "a")
        p.pass(MINUTE)
        val local = p.wait { fileOf("a") }!!
        assertTrue(p.downloads.isWhole(local))
        local.file.writeBytes(local.file.readBytes().also { it[5000] = (it[5000] + 1).toByte() })
        assertFalse(p.downloads.isWhole(local))
        p.downloads.broken(local)
        assertNull(p.wait { fileOf("a") })
        p.pass(MINUTE)
        p.assertAllHere("a")
        // A late word about the old file does nothing to the new one.
        p.downloads.broken(local)
        p.assertAllHere("a")
    }

    @Test fun `half a song is not given to the player`() = phone { p ->
        p.server.has("a", size = 5 * MB)
        p.put(one, "a")
        p.pass(70)
        assertNotEquals(0, p.onDisk.size)
        assertNull(p.wait { fileOf("a") })
        assertFalse(p.downloads.has("a"))
    }

    // --- Quality ---------------------------------------------------------------------------------

    @Test fun `another quality is for new downloads, and half a song begins anew`() = phone { p ->
        p.server.has("a", size = 1000)
        p.server.has("b", size = 5 * MB)
        p.put(one, "a", "b")
        p.pass(80)
        p.server.sounds["b original"] = Sound(6 * MB, 99)
        p.downloads.pause()
        p.settings.value = DownloadSettings(quality = Quality.ORIGINAL)
        p.downloads.resume()
        p.pass(MINUTE)
        assertEquals(1, p.server.files.count { it == "a" })
        assertEquals("high", p.shelf.songs["a"]?.file?.quality)
        assertEquals("original", p.shelf.songs["b"]?.file?.quality)
        assertArrayEquals(p.server.sounds.getValue("b original").bytes, p.bytesOf("b"))
    }

    // --- A damaged list --------------------------------------------------------------------------

    private fun listOnDisk(p: DownloadPhone) = p.root.walk().single { it.name == "list" }

    @Test fun `a damaged line loses no song`() = phone { p ->
        p.server.has("a", "b", "c")
        p.put(one, "a", "b")
        p.put(two, "c")
        p.pass(MINUTE)
        val whole = listOnDisk(p).readLines()
        for (at in whole.indices) {
            p.kill()
            listOnDisk(p).writeText(whole.toMutableList().also { it[at] = "damaged" }.joinToString("") { "$it\n" })
            p.start()
            p.pass(HOUR)
            assertEquals("line $at", setOf("a", "b", "c"), p.here.toSet())
        }
    }

    @Test fun `a list that is lost is said, and leaves no files behind`() = phone { p ->
        p.server.has("a")
        p.put(one, "a")
        p.pass(MINUTE)
        p.kill()
        listOnDisk(p).writeBytes(ByteArray(300) { 7 })
        p.start()
        p.pass(MINUTE)
        assertEquals(listOf(DownloadNotice.LOST), p.told)
        assertEquals(emptyList<File>(), p.onDisk)
        p.put(one, "a")
        p.pass(MINUTE)
        p.assertAllHere("a")
    }

    @Test fun `a disk that does not answer removes nothing`() = phone { p ->
        p.server.has("a")
        p.put(one, "a")
        p.pass(MINUTE)
        p.kill()
        val list = listOnDisk(p)
        val away = File(list.path + ".away")
        assertTrue(list.renameTo(away) && list.mkdir())
        p.start()
        p.pass(MINUTE)
        assertNull(p.downloads.state.value.owner)
        assertEquals(1, p.onDisk.filter { it.name.startsWith("a.") }.size)
        assertTrue(list.delete() && away.renameTo(list))
        p.restart()
        p.assertAllHere("a")
    }
}
