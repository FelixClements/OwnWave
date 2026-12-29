package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.outbox.DAY
import io.github.felixclements.ownwave.outbox.HOUR
import io.github.felixclements.ownwave.outbox.MINUTE
import io.github.felixclements.ownwave.outbox.anna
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

/** Lists on the phone: that they are read whole or not at all, and follow what the user and the server do with them. */
@OptIn(ExperimentalCoroutinesApi::class)
class DownloadedListTest {
    @get:Rule val folder = TemporaryFolder()

    private val mine = Source(Source.PERSONAL_PLAYLIST, "p", "Mine")
    private val spotify = Source(Source.PLAYLIST, "s", "Spotify")
    private val album = Source(Source.RELEASE, "r", "Album")
    private lateinit var lists: FakeLists

    private fun ids(range: IntRange) = range.map { "s$it" }

    private fun phone(vararg there: Pair<Source, List<String>>, body: suspend TestScope.(DownloadPhone) -> Unit) = runTest {
        val p = DownloadPhone(this, folder.newFolder(), lists = { now -> FakeLists(now).also { lists = it } })
        p.pass(1)
        there.forEach { (source, songs) ->
            p.server.has(*songs.toSet().toTypedArray(), size = 100)
            lists.lists[DownloadList.keyOf(source)] = FakeLists.FakeList(songs, source.name)
            p.turnOn(source)
        }
        p.pass(HOUR)
        there.forEach { (source, songs) -> assertEquals(songs.distinct(), p.kept(source)) }
        lists.requests.clear()
        p.server.requests.clear()
        body(p)
    }

    private fun DownloadPhone.turnOn(source: Source) {
        val listing = takes { ListReader(lists).read(anna, source) }.value!!
        wait { change(anna) { put(listing.source, listing.songs, listing.mark) } }
    }

    private fun DownloadPhone.kept(source: Source) = shelf.lists[DownloadList.keyOf(source)]?.songs
    private fun DownloadPhone.there(source: Source, songs: List<String>, mark: String = "2") {
        server.has(*songs.filter { it !in this@DownloadedListTest.known(this) }.toTypedArray(), size = 100)
        lists.lists.getValue(DownloadList.keyOf(source)).apply {
            this.songs = songs
            this.mark = mark
        }
    }
    private fun known(p: DownloadPhone) = p.shelf.songs.keys

    // --- A list that changes ---------------------------------------------------------------------

    @Test fun `a playlist gets and loses songs, and only the new ones are downloaded`() = phone(mine to ids(1..5)) { p ->
        p.there(mine, listOf("s5", "s1", "new", "s2"))
        p.pass(DAY)
        assertEquals("in the order of the list", listOf("s5", "s1", "new", "s2"), p.kept(mine))
        assertEquals(listOf("new"), p.server.files)
        assertNull(p.bytesOf("s3"))
        assertEquals(4, p.onDisk.size)
        assertEquals(listOf("personal playlists", "page personal_playlist p 0"), lists.requests)
    }

    @Test fun `one request tells that no playlist changed`() = phone(mine to ids(1..5), spotify to ids(4..9), Source.Liked to ids(8..12)) { p ->
        p.pass(DAY)
        assertEquals(listOf("personal playlists", "page liked 0", "playlists"), lists.requests)
        assertEquals("and the files and the bans, as before", listOf("check 12", "bans"), p.server.requests)
    }

    @Test fun `a list that changed here is read again soon, once for many changes`() = phone(mine to ids(1..5)) { p ->
        repeat(6) {
            p.there(mine, ids(1..6 + it), mark = "${it + 2}")
            p.downloads.touch(anna.owner, mine)
            p.pass(1_000)
        }
        p.pass(MINUTE)
        assertEquals(listOf("page personal_playlist p 0"), lists.requests)
        assertEquals(11, p.here.size)
    }

    @Test fun `a page has read the list itself, and nothing is asked for`() = phone(spotify to ids(1..5)) { p ->
        p.server.has("new")
        p.wait { saw(anna, spotify, songs("s1", "new"), "2") }
        p.pass(MINUTE)
        assertEquals(listOf("s1", "new"), p.kept(spotify))
        assertEquals(setOf("s1", "new"), p.here.toSet())
        assertEquals(emptyList<String>(), lists.requests)
        p.wait { saw(anna, mine, songs("other"), "1") }
        assertNull("a list that is not downloaded is none after it either", p.kept(mine))
    }

    @Test fun `a change while the list is read is not lost`() = phone(mine to ids(1..5)) { p ->
        lists.onAsk = {
            if (it.startsWith("page") && lists.requests.isEmpty()) {
                lists.onAsk = {}
                p.sideways { p.downloads.touch(anna.owner, mine) }
            }
        }
        p.downloads.touch(anna.owner, mine)
        p.pass(HOUR)
        assertEquals("read once more", 2, lists.requests.size)
        assertFalse(p.shelf.lists.getValue(DownloadList.keyOf(mine)).again)
    }

    // --- Long lists ------------------------------------------------------------------------------

    @Test fun `a request that fails in the middle of a long list changes nothing`() = phone(mine to ids(1..450)) { p ->
        p.there(mine, ids(100..600))
        for (answer in listOf(Answer.Failed(500), Answer.None(false), Answer.Refused(403), Answer.Refused(404), Answer.Wait(1000), Answer.SignedOut)) {
            lists.instead["page personal_playlist p 200"] = answer
            p.pass(DAY + HOUR)
            assertEquals("$answer", ids(1..450), p.kept(mine))
            assertEquals("$answer", 450, p.onDisk.size)
        }
    }

    @Test fun `and it is read to its end later`() = phone(mine to ids(1..450)) { p ->
        p.there(mine, ids(100..600))
        lists.instead["page personal_playlist p 200"] = Answer.Failed(502)
        p.pass(DAY)
        lists.instead.clear()
        p.pass(6 * HOUR)
        assertEquals(ids(100..600), p.kept(mine))
        assertEquals("only what is new", 150, p.server.files.size)
    }

    @Test fun `a list that changes between two pages is read from the start`() = phone(mine to ids(1..450)) { p ->
        p.there(mine, ids(1..460))
        lists.onAsk = {
            if (it == "page personal_playlist p 200") {
                lists.onAsk = {}
                p.there(mine, ids(3..460) + "new", mark = "3")
            }
        }
        p.pass(DAY)
        assertEquals(ids(3..460) + "new", p.kept(mine))
    }

    @Test fun `one that never stops changing stays as it is`() = phone(mine to ids(1..450)) { p ->
        var n = 2
        lists.onAsk = { if (it.startsWith("page")) p.there(mine, ids(1..450 + n), mark = "${n++}") }
        p.pass(DAY - HOUR)
        val before = lists.requests.size
        assertEquals(ids(1..450), p.kept(mine))
        p.pass(HOUR)
        assertTrue("and is not asked for again and again", lists.requests.size - before < 10)
    }

    @Test fun `an empty answer empties a list only when it says so`() = phone(mine to ids(1..5), spotify to ids(1..5), album to ids(1..5), Source.Liked to ids(1..5)) { p ->
        lists.givesNothing = true
        lists.lists.values.forEach { it.mark = "2" }
        p.pass(DAY)
        listOf(mine, spotify, album, Source.Liked).forEach { assertEquals("$it", ids(1..5), p.kept(it)) }
        lists.givesNothing = false
        lists.lists.values.forEach {
            it.songs = emptyList()
            it.mark = "3"
        }
        p.pass(DAY)
        listOf(mine, spotify, album, Source.Liked).forEach { assertEquals("$it", emptyList<String>(), p.kept(it)) }
        assertEquals(0, p.onDisk.size)
    }

    // --- A list that is gone ---------------------------------------------------------------------

    @Test fun `a deleted playlist goes when two answers say so`() = phone(mine to ids(1..5), spotify to ids(6..9)) { p ->
        lists.instead["page personal_playlist p 0"] = Answer.Refused(404)
        p.downloads.touch(anna.owner, mine)
        p.pass(HOUR)
        assertNotNull("the list of playlists still has it", p.kept(mine))
        lists.instead.clear()
        lists.lists.clear()
        p.pass(DAY)
        assertNull(p.kept(mine))
        assertNull(p.kept(spotify))
        assertEquals(0, p.onDisk.size)
    }

    @Test fun `errors, an old server and an expired sign-in take nothing`() = phone(mine to ids(1..5), spotify to ids(6..9), album to ids(1..3), Source.Liked to ids(1..9)) { p ->
        lists.lists.values.forEach { it.mark = "2" }
        val requests = listOf("personal playlists", "playlists", "page personal_playlist p 0", "page playlist s 0", "page release r 0", "page liked 0")
        for (answer in listOf(Answer.Refused(404), Answer.Refused(403), Answer.Failed(503), Answer.None(true), Answer.Wait(5_000), Answer.SignedOut)) {
            requests.forEach { lists.instead[it] = answer }
            p.pass(2 * DAY)
            assertEquals("$answer", 4, p.shelf.lists.size)
            assertEquals("$answer", 9, p.onDisk.size)
        }
    }

    @Test fun `after a 4xx a list is not asked for again before the next day`() = phone(mine to ids(1..5)) { p ->
        lists.instead["page personal_playlist p 0"] = Answer.Refused(403)
        p.downloads.touch(anna.owner, mine)
        p.pass(20 * HOUR)
        assertEquals(1, lists.requests.size)
    }

    @Test fun `a list that the server fails at does not hold up the others`() = phone(mine to ids(1..5), spotify to ids(6..9)) { p ->
        lists.instead["page personal_playlist p 0"] = Answer.Failed(500)
        p.there(mine, ids(1..4))
        p.there(spotify, ids(6..12))
        p.pass(DAY)
        assertEquals("as it was", ids(1..5), p.kept(mine))
        assertEquals(ids(6..12), p.kept(spotify))
        assertEquals("the new songs are here", 12, p.onDisk.size)
        assertEquals("asked once a day", 1, lists.requests.count { it == "page personal_playlist p 0" })
        lists.instead.clear()
        p.pass(DAY)
        assertEquals(ids(1..4), p.kept(mine))
    }

    // --- Liked songs -----------------------------------------------------------------------------

    @Test fun `a like that waits counts already, and an unlike too`() = phone(Source.Liked to ids(1..5), album to ids(20..24)) { p ->
        p.network.value = null
        p.waiting.value = chosen(like("s20") to true, like("s2") to false)
        p.pass(1)
        assertEquals(listOf("s20", "s1", "s3", "s4", "s5"), p.kept(Source.Liked))
        assertNull(p.bytesOf("s2"))
        assertNotNull(p.bytesOf("s20"))
        assertEquals(emptyList<String>(), lists.requests)
    }

    @Test fun `many likes in a row are one request, and the new songs come`() = phone(Source.Liked to ids(1..5)) { p ->
        val list = lists.lists.getValue(DownloadList.keyOf(Source.Liked))
        repeat(8) {
            // Liked in the app, and the server hears of it a moment later.
            p.waiting.value = chosen(like("n$it") to true)
            p.pass(500)
            p.server.has("n$it")
            list.songs = listOf("n$it") + list.songs
            p.waiting.value = Chosen()
            p.pass(500)
        }
        p.pass(MINUTE)
        assertEquals(listOf("page liked 0"), lists.requests)
        assertEquals(13, p.here.size)
        assertEquals(8, p.server.files.size)
    }

    @Test fun `likes made in flight mode come when the server has them`() = phone(Source.Liked to ids(1..5)) { p ->
        p.network.value = null
        p.waiting.value = chosen(like("a") to true, like("b") to true)
        p.pass(DAY)
        assertEquals("nothing is known of a song that was never on the phone", ids(1..5), p.kept(Source.Liked))
        p.server.has("a", "b")
        p.there(Source.Liked, listOf("b", "a") + ids(1..5))
        p.network.value = p.wifi
        p.pass(1_000)
        p.waiting.value = Chosen()
        p.pass(HOUR)
        assertEquals(listOf("b", "a") + ids(1..5), p.kept(Source.Liked))
        assertEquals(7, p.here.size)
    }

    @Test fun `the first page is enough for a long list, and once a week all of it is read`() = phone(Source.Liked to ids(1..450)) { p ->
        p.there(Source.Liked, listOf("n1", "n2") + ids(1..450))
        p.pass(DAY)
        assertEquals(listOf("page liked 0"), lists.requests)
        assertEquals(listOf("n1", "n2") + ids(1..450), p.kept(Source.Liked))
        lists.requests.clear()
        p.there(Source.Liked, listOf("n1", "n2") + (ids(1..450) - "s430"))
        p.pass(DAY)
        assertEquals("one is missing further down", 3, lists.requests.size)
        assertFalse("s430" in p.kept(Source.Liked)!!)
        lists.requests.clear()
        p.pass(8 * DAY)
        assertEquals("a week of first pages, and one time all", 8 + 2, lists.requests.size)
    }

    @Test fun `an unlike while the list is read does not come back`() = phone(Source.Liked to ids(1..5)) { p ->
        lists.onAsk = { if (it == "page liked 0") p.waiting.value = chosen(like("s3") to false) }
        p.pass(DAY)
        assertFalse("s3" in p.kept(Source.Liked)!!)
    }

    // --- Copies ----------------------------------------------------------------------------------

    @Test fun `a list that names another copy gets its file, and the old one goes`() = phone(Source.Liked to ids(1..5)) { p ->
        p.there(Source.Liked, listOf("s1", "copy", "s3", "s4", "s5"))
        p.pass(DAY)
        assertEquals(setOf("s1", "copy", "s3", "s4", "s5"), p.here.toSet())
        assertEquals(5, p.onDisk.size)
        assertEquals(listOf("copy"), p.server.files)
    }

    @Test fun `a copy whose file is gone from the server is replaced on the same day`() = phone(mine to ids(1..5)) { p ->
        p.server.sounds -= "s2"
        p.server.has("copy")
        lists.lists.getValue(DownloadList.keyOf(mine)).songs = listOf("s1", "copy", "s3", "s4", "s5")
        p.pass(DAY)
        assertEquals("though the playlist has the same version", listOf("s1", "copy", "s3", "s4", "s5"), p.kept(mine))
        assertEquals(5, p.onDisk.size)
    }

    // --- More than one ---------------------------------------------------------------------------

    @Test fun `a song in two lists stays until the last of them has lost it`() = phone(mine to ids(1..3), Source.Liked to ids(3..5)) { p ->
        assertEquals("one file for both", 5, p.onDisk.size)
        p.there(mine, ids(1..2))
        p.pass(DAY)
        assertNotNull(p.bytesOf("s3"))
        p.there(Source.Liked, ids(4..5))
        p.pass(DAY)
        assertNull(p.bytesOf("s3"))
        assertEquals(emptyList<String>(), p.server.files)
    }

    @Test fun `a song that is twice in a playlist is one file`() = phone(mine to listOf("s1", "s2", "s1")) { p ->
        assertEquals(2, p.onDisk.size)
        assertEquals(DownloadProgress(2, 2), p.downloads.progress.value)
    }

    @Test fun `some releases are read each day, and the others on the next`() = runTest {
        val p = DownloadPhone(this, folder.newFolder(), lists = { now -> FakeLists(now).also { lists = it } })
        p.pass(1)
        p.server.has("s1")
        val releases = List(12) { Source(Source.RELEASE, "r$it", "Album $it") }
        releases.forEach {
            lists.lists[DownloadList.keyOf(it)] = FakeLists.FakeList(listOf("s1"), it.name)
            p.turnOn(it)
        }
        p.pass(HOUR)
        lists.requests.clear()
        p.pass(DAY)
        assertEquals(5, lists.requests.size)
        p.pass(2 * DAY)
        assertEquals("each has its turn", releases.map { "page release ${it.id} 0" }.toSet(), lists.requests.toSet())
    }

    @Test fun `a release that a scan gave another id is found by its songs`() = phone(album to ids(1..5)) { p ->
        lists.lists.clear()
        val now = Source(Source.RELEASE, "r2", "Album")
        p.server.has("s6")
        lists.lists[DownloadList.keyOf(now)] = FakeLists.FakeList(ids(1..6), "Album")
        ids(1..5).forEach { lists.releases[it] = "r2" }
        p.pass(DAY)
        assertNull(p.kept(album))
        assertEquals(ids(1..6), p.kept(now))
        assertEquals(listOf("s6"), p.server.files)
    }

    @Test fun `a release that is nowhere stays as long as its songs are there`() = phone(album to ids(1..2)) { p ->
        lists.lists.clear()
        p.pass(DAY)
        assertEquals(ids(1..2), p.kept(album))
        p.server.sounds.clear()
        p.pass(2 * DAY)
        assertNull(p.kept(album))
    }

    @Test fun `what is there from an older app is kept and read`() = runTest {
        val p = DownloadPhone(this, folder.newFolder())
        p.pass(1)
        p.server.has("s1", "s2")
        p.wait { change(anna) { put(mine, songs("s1", "s2")) } }
        p.pass(MINUTE)
        val lines = p.root.walk().first { it.name == "list" }.readText()
        assertFalse("nothing in it that an older app does not know: $lines", listOf("turns", "again", "mark").any { "\"$it\"" in lines })
    }

    @Test fun `with ten stations and lists of each kind the day has few requests`() = phone(
        Source.Liked to ids(1..450),
        *List(10) { Source(Source.PERSONAL_PLAYLIST, "p$it", "Mine $it") to ids(1..300) }.toTypedArray(),
        *List(10) { Source(Source.PLAYLIST, "s$it", "Spotify $it") to ids(1..300) }.toTypedArray(),
        *List(10) { Source(Source.RELEASE, "r$it", "Album $it") to ids(1..12) }.toTypedArray(),
    ) { p ->
        repeat(10) { n ->
            lists.stations["st$n"] = FakeLists.FakeStation(ids(1..450))
            val now = p.wait { ListReader(lists).station(anna, station("st$n"), 100, Chosen()) }.value!!
            p.wait { change(anna) { put(now.source, now.songs, now.mark) } }
        }
        p.pass(HOUR)
        // Three stations were played.
        repeat(3) { n -> p.kept(station("st$n"))!!.take(20).forEach { lists.play("st$n", it) } }
        lists.requests.clear()
        p.server.requests.clear()
        val starts = p.starts
        p.pass(DAY)
        assertEquals(1, p.starts - starts)
        // Liked, both kinds of playlists, five releases, the stations, the plays, and two for each of the three.
        assertEquals(lists.requests.toString(), 1 + 2 + 5 + 2 + 3 * 2, lists.requests.size)
        assertEquals("the files and the bans", listOf("check 450", "bans"), p.server.requests.filter { "from" !in it && it !in p.server.files })
    }
}
