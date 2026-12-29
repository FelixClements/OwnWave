package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.api.models.BrowseItem
import io.github.felixclements.ownwave.api.models.HomeItem
import io.github.felixclements.ownwave.api.models.PersonalPlaylist
import io.github.felixclements.ownwave.api.models.SavedRelease
import io.github.felixclements.ownwave.artwork.ArtworkUris
import io.github.felixclements.ownwave.data.FakeHome
import java.io.IOException
import java.time.OffsetDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CarTreeTest {
    private val at = OffsetDateTime.parse("2026-12-27T10:00:00Z")
    private fun id(n: Int) = "11111111-1111-1111-1111-%012d".format(n)
    private fun release(n: Int, title: String = "Release $n") = SavedRelease(id(n), title, 12, at.minusMinutes(n.toLong()), "Oxia", 2004)
    private fun playlist(n: Int, songs: Int = 3, name: String = "Mix $n", version: String = "$n-1") =
        PersonalPlaylist(id(n), name, songs, 60.0, at, at, at, version)

    /** A list of the user on a fake server. */
    private class Kept<T>(var there: List<T>) : CarList<T> {
        var held: List<T>? = null
        var reads = 0
        var online = true
        var gate: CompletableDeferred<Unit>? = null
        override fun now() = held
        override suspend fun read(): Boolean {
            reads++
            gate?.await()
            if (online) held = there
            return online
        }
    }

    private val releases = Kept(listOf(release(1), release(2)))
    private val playlists = Kept(listOf(playlist(1), playlist(2)))
    /** Nobody has daily stations, unless a test says so. */
    private val daily = Kept(emptyList<HomeItem>())
    private var now = 0L

    private fun folder(id: String, title: String) = BrowseItem(id = id, title = title, browsable = true, playable = false)

    /** What the server answers, today and in version 0.2.0. */
    private val server = mapOf(
        "root" to listOf(folder("stations", "Stations"), folder("recent", "Recently played"), folder("genres", "Genres"), folder("playlists", "Playlists")),
        "stations" to listOf(BrowseItem(id = "station:${id(9)}", title = "Techno", browsable = false, playable = true, stationId = id(9))),
        "recent" to emptyList(),
        "genres" to listOf(folder("genre:techno", "Techno")),
        "playlists" to listOf(folder("playlist:${id(8)}", "From Spotify")),
        "genre:techno" to emptyList(),
        "playlist:${id(8)}" to emptyList(),
    )
    private val asked = mutableListOf<String>()
    private var online = true

    private suspend fun fromServer(node: String): Result<List<BrowseEntry>> {
        asked += node
        return if (online) Result.success(BrowseTree.entries(server[node] ?: throw AssertionError(node))) else Result.failure(IOException("offline"))
    }

    private fun CoroutineScope.tree() = CarTree(CarTexts("Your music", "Liked songs", "Playlists", "Releases", "Stations by playlist", madeForYou = "Made for you"), playlists, releases, daily, this) { now }

    private suspend fun CarTree.titles(node: String, page: Int = 0, size: Int = Int.MAX_VALUE, browser: Any = "car") =
        children(node, browser, page, size, ::fromServer).getOrThrow().map { it.title }

    @Test fun `the root has four folders, stations first`() = runTest {
        val root = backgroundScope.tree().children("root", "car", 0, 4, ::fromServer).getOrThrow()
        assertEquals(listOf("stations", "recent", "your-music", "genres"), root.map { it.mediaId })
        assertEquals(listOf("Stations", "Recently played", "Your music", "Genres"), root.map { it.title })
        assertTrue(root.all { it.browsable && !it.playable })
    }

    @Test fun `every folder of the server can still be reached, and is what it was`() = runTest {
        val tree = backgroundScope.tree()
        val found = mutableSetOf<String>()
        suspend fun open(node: String) {
            tree.children(node, "car", 0, Int.MAX_VALUE, ::fromServer).getOrThrow().forEach { found += it.mediaId; if (it.browsable) open(it.mediaId) }
        }
        open("root")
        val before = server.values.flatten().map { it.id }
        assertEquals(emptyList<String>(), before - found)
        assertEquals(listOf("Techno"), tree.titles("stations"))
        assertEquals(listOf("From Spotify"), tree.titles("playlists"))
    }

    @Test fun `a folder that a later server adds does not push out your music`() = runTest {
        val root = backgroundScope.tree().children("root", "car", 0, 4) {
            Result.success(listOf("stations", "recent", "genres", "playlists", "genre:new").map { BrowseEntry(it, it, null, true, false, null) })
        }.getOrThrow()
        assertEquals(listOf("stations", "recent", "your-music", "genres"), root.map { it.mediaId })
    }

    @Test fun `your music opens without the server`() = runTest {
        online = false
        releases.online = false
        playlists.online = false
        val entries = backgroundScope.tree().children("your-music", "car", 0, Int.MAX_VALUE, ::fromServer).getOrThrow()
        assertEquals(listOf("list:liked", "your-music:playlists", "your-music:releases", "playlists"), entries.map { it.mediaId })
        assertEquals(listOf("Liked songs", "Playlists", "Releases", "Stations by playlist"), entries.map { it.title })
        assertEquals(listOf(true, false, false, false), entries.map { it.playable })
        assertEquals(entries.map { !it.playable }, entries.map { it.browsable })
        assertEquals(emptyList<String>(), asked)
        assertEquals(0, releases.reads + playlists.reads)
    }

    @Test fun `playlists and releases are playable, in the order of the library, with covers`() = runTest {
        val tree = backgroundScope.tree()
        assertEquals(
            BrowseEntry("list:release:${id(1)}", "Release 1", "\u2068Oxia\u2069 · 2004 · 12 songs", browsable = false, playable = true, ArtworkUris.release(id(1))),
            tree.children(CarTree.RELEASES, "car", 0, 1, ::fromServer).getOrThrow().single(),
        )
        assertEquals(listOf("Release 1", "Release 2"), tree.titles(CarTree.RELEASES))
        assertEquals(
            BrowseEntry("list:personal_playlist:${id(1)}", "Mix 1", "3 songs", browsable = false, playable = true, ArtworkUris.personalPlaylist(id(1), "1-1")),
            tree.children(CarTree.PLAYLISTS, "car", 0, 1, ::fromServer).getOrThrow().single(),
        )
    }

    @Test fun `an empty playlist cannot be played, so it does not show`() = runTest {
        playlists.there = listOf(playlist(1, songs = 0), playlist(2))
        assertEquals(listOf("Mix 2"), backgroundScope.tree().titles(CarTree.PLAYLISTS))
        playlists.held = null
        playlists.there = emptyList()
        assertEquals(emptyList<String>(), backgroundScope.tree().titles(CarTree.PLAYLISTS))
    }

    @Test fun `what is known shows at once, also while the server is slow or away, and is read again`() = runTest {
        val tree = backgroundScope.tree()
        tree.titles(CarTree.RELEASES)
        now += 60_000
        releases.gate = CompletableDeferred()
        releases.there = listOf(release(3))
        assertEquals(listOf("Release 1", "Release 2"), tree.titles(CarTree.RELEASES))
        runCurrent()
        assertEquals(2, releases.reads)
        releases.gate!!.complete(Unit)
        runCurrent()
        assertEquals(listOf("Release 3"), tree.titles(CarTree.RELEASES))
    }

    /** A changed list is told to the car, which then asks again. */
    @Test fun `asking again soon does not read again`() = runTest {
        val tree = backgroundScope.tree()
        repeat(5) { tree.titles(CarTree.RELEASES) }
        runCurrent()
        assertEquals(1, releases.reads)
        now += 60_000
        repeat(5) { tree.titles(CarTree.RELEASES) }
        runCurrent()
        assertEquals(2, releases.reads)
    }

    @Test fun `a list that cannot be loaded is an error, and the next time is another try`() = runTest {
        val tree = backgroundScope.tree()
        releases.online = false
        assertTrue(tree.children(CarTree.RELEASES, "car", 0, 10, ::fromServer).isFailure)
        releases.online = true
        assertEquals(2, tree.titles(CarTree.RELEASES).size)
    }

    @Test fun `pages neither lose nor repeat anything when the list changes in between`() = runTest {
        releases.there = List(5_000) { release(it) }
        val tree = backgroundScope.tree()
        val seen = mutableListOf<String>()
        for (page in 0..50) {
            seen += tree.titles(CarTree.RELEASES, page, 100)
            // Saved and taken off on the phone, while the car pages.
            releases.held = listOf(release(10_000 + page)) + releases.held!!.drop(3)
        }
        assertEquals(List(5_000) { "Release $it" }, seen)
        // From the start it is what is there now. Another browser has pages of its own.
        assertEquals("Release 10050", tree.titles(CarTree.RELEASES, 0, 100).first())
        assertEquals(releases.held!![1].title, tree.titles(CarTree.RELEASES, 1, 1, browser = "other").first())
    }

    @Test fun `after another user signed in nothing of the one before is left`() = runTest {
        val tree = backgroundScope.tree()
        tree.titles(CarTree.RELEASES, 0, 1)
        releases.held = null
        releases.there = listOf(release(7))
        tree.clear()
        assertEquals(emptyList<String>(), tree.titles(CarTree.RELEASES, 1, 1))
        assertEquals(listOf("Release 7"), tree.titles(CarTree.RELEASES, 0, 1))
        assertEquals(2, releases.reads)
    }

    @Test fun `what was asked for before the user changed is not kept`() = runTest {
        val tree = backgroundScope.tree()
        releases.gate = CompletableDeferred()
        val late = async { tree.titles(CarTree.RELEASES, 0, 1) }
        runCurrent()
        tree.clear()
        releases.gate!!.complete(Unit)
        late.await()
        releases.held = listOf(release(7), release(8))
        assertEquals(listOf("Release 8"), tree.titles(CarTree.RELEASES, 1, 1))
    }

    // --- Made for you ----------------------------------------------------------------------------

    private val techno = FakeHome.mix(id(20), "Techno", listOf("Oxia", "Vela"))
    private val rediscover = FakeHome.rediscover(id(21))

    private suspend fun CarTree.ids(node: String, browser: Any = "car", size: Int = Int.MAX_VALUE) =
        children(node, browser, 0, size, ::fromServer).getOrThrow().map { it.mediaId }

    @Test fun `with daily stations the root has them as its fourth folder, and the genres are in your music`() = runTest {
        daily.there = listOf(techno, rediscover)
        val tree = backgroundScope.tree()
        assertEquals(listOf("stations", "recent", "your-music", "made-for-you"), tree.ids("root"))
        assertEquals(listOf("Stations", "Recently played", "Your music", "Made for you"), tree.titles("root"))
        assertEquals(listOf("list:liked", "your-music:playlists", "your-music:releases", "genres", "playlists"), tree.ids("your-music"))
        assertEquals(listOf("Techno"), tree.titles("genres"))
    }

    @Test fun `made for you has the daily stations in the order of the server, with the cover of today`() = runTest {
        daily.there = listOf(rediscover, techno)
        val entries = backgroundScope.tree().children("made-for-you", "car", 0, 100, ::fromServer).getOrThrow()
        assertEquals(
            listOf(
                BrowseEntry("station:${id(21)}", "Rediscover", "Songs you liked and have not heard for a while", browsable = false, playable = true, "${ArtworkUris.station(id(21))}?v=2026-12-29"),
                BrowseEntry("station:${id(20)}", "Techno daily mix", "Oxia, Vela", browsable = false, playable = true, "${ArtworkUris.station(id(20))}?v=2026-12-29"),
            ),
            entries,
        )
        assertEquals("the server has no such folder", emptyList<String>(), asked)
    }

    @Test fun `everything of the server can still be reached with every limit of a car`() = runTest {
        for (limit in listOf(1, 2, 3, 4, 5, 10, null, 0)) for (mixes in listOf(emptyList(), listOf(techno))) {
            daily.held = null
            daily.there = mixes
            val tree = backgroundScope.tree()
            tree.limit("car", limit)
            val root = tree.ids("root")
            assertTrue("$limit: $root", root.size <= (limit?.takeIf { it > 0 } ?: 4))
            val found = mutableListOf<String>()
            suspend fun open(node: String): Unit = tree.children(node, "car", 0, Int.MAX_VALUE, ::fromServer).getOrThrow().forEach { found += it.mediaId; if (it.browsable) open(it.mediaId) }
            open("root")
            assertEquals("$limit", emptyList<String>(), server.values.flatten().map { it.id } - found.toSet())
            assertEquals("$limit", mixes.isNotEmpty(), "made-for-you" in found)
            val folders = found.filter { !it.startsWith("station:") }
            assertEquals("no folder is there twice", folders.distinct(), folders)
        }
    }

    @Test fun `a car with room has all folders in the root, and one with less keeps the stations first`() = runTest {
        daily.there = listOf(techno)
        val tree = backgroundScope.tree()
        tree.limit("wide", 8)
        tree.limit("narrow", 2)
        tree.limit("three", 3)
        assertEquals(listOf("stations", "recent", "your-music", "made-for-you", "genres"), tree.ids("root", "wide"))
        assertEquals(listOf("list:liked", "your-music:playlists", "your-music:releases", "playlists"), tree.ids("your-music", "wide"))
        assertEquals(listOf("stations", "your-music"), tree.ids("root", "narrow"))
        assertEquals(listOf("list:liked", "your-music:playlists", "your-music:releases", "recent", "made-for-you", "genres", "playlists"), tree.ids("your-music", "narrow"))
        assertEquals(listOf("stations", "recent", "your-music"), tree.ids("root", "three"))
        tree.clear()
        assertEquals("another user has the same car", listOf("stations", "your-music"), tree.ids("root", "narrow"))
    }

    /** A car that comes back opens the folder it had open. */
    @Test fun `your music has the genres also when nobody asked for the root`() = runTest {
        daily.there = listOf(techno)
        daily.held = daily.there
        val tree = backgroundScope.tree()
        assertTrue("genres" in tree.ids("your-music"))
        online = false
        assertEquals("nothing but what is known", listOf("list:liked", "your-music:playlists", "your-music:releases", "playlists"), backgroundScope.tree().ids("your-music"))
    }

    @Test fun `the root does not wait long for the daily stations, and says when it is another one`() = runTest {
        daily.there = listOf(techno)
        daily.gate = CompletableDeferred()
        val tree = backgroundScope.tree()
        assertFalse(tree.isRootOld())
        assertEquals(listOf("stations", "recent", "your-music", "genres"), tree.ids("root"))
        assertEquals(CarTree.FIRST_READ_MS, currentTime)
        assertFalse(tree.isRootOld())
        daily.held = daily.there
        assertTrue(tree.isRootOld())
        assertEquals(listOf("stations", "recent", "your-music", "made-for-you"), tree.ids("root"))
        assertFalse(tree.isRootOld())
        daily.held = emptyList()
        assertTrue(tree.isRootOld())
        assertEquals("no empty folder", listOf("stations", "recent", "your-music", "genres"), tree.ids("root"))
    }

    @Test fun `when the daily stations cannot be read the rest is there, and the folder says so`() = runTest {
        daily.online = false
        val tree = backgroundScope.tree()
        assertEquals(listOf("stations", "recent", "your-music", "genres"), tree.ids("root"))
        assertTrue(tree.children("made-for-you", "car", 0, 10, ::fromServer).isFailure)
        repeat(5) { tree.ids("root") }
        assertEquals("a car asks for the root on every change of its screen", 2, daily.reads)
    }

    @Test fun `a daily station has the cover of today in the other folders too`() = runTest {
        daily.held = listOf(FakeHome.mix(id(9), "Techno"))
        val cover = backgroundScope.tree().children("stations", "car", 0, 10, ::fromServer).getOrThrow().single().artworkUri
        assertEquals("${ArtworkUris.station(id(9))}?v=2026-12-29", cover)
    }

    /** What a car, a shortcut or a saved session has from version 0.2.0 or 0.3.0. */
    @Test fun `ids from before still open and play what they did`() = runTest {
        daily.there = listOf(techno)
        val tree = backgroundScope.tree()
        for (node in listOf("root", "stations", "recent", "genres", "playlists", "genre:techno", "playlist:${id(8)}", "your-music", "your-music:playlists", "your-music:releases")) {
            assertTrue(node, tree.children(node, "car", 0, 10, ::fromServer).isSuccess)
            assertTrue(node, BrowseTree.isNode(node) || CarTree.isYourMusic(node))
        }
        // A daily station has the id that it has in the folder with all stations.
        assertEquals(id(20), MediaIds.parseStation(tree.ids("made-for-you").single()))
        assertEquals(PlayedFrom(Source.RELEASE, id(1)), MediaIds.parseList(tree.ids("your-music:releases").first()))
    }

    @Test fun `only nodes of the app are its own`() {
        assertTrue(listOf("your-music", "your-music:playlists", "your-music:releases", "made-for-you").all(CarTree::isYourMusic))
        assertFalse(listOf("root", "stations", "playlists", "your-music:x", "your-music:releases:1", "list:liked", "").any(CarTree::isYourMusic))
    }
}
