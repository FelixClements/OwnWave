package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.data.TopResult
import io.github.felixclements.ownwave.data.topResult
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadSearchTest {
    private val songs = LinkedHashMap<String, DownloadedSong>()
    private val lists = mutableListOf<DownloadList>()

    private fun song(id: String, title: String, artist: String, release: String? = null, liked: Boolean = false, isHere: Boolean = true, banned: Boolean = false) {
        val artists = artist.split("; ").map { CreditedArtist(id = it.lowercase(), name = it) }
        songs[id] = DownloadedSong(
            Song(id, title, artist, release, 200_000, artists, liked, banned, releaseId = release?.lowercase()),
            file = Kept("$id.opus", 1, "v", "high", 0).takeIf { isHere },
            banned = banned,
        )
    }

    private fun list(source: Source, vararg ids: String) {
        lists += DownloadList(source, ids.toList())
    }

    private fun find(text: String) = DownloadIndex(Shelf(songs, lists.associateBy { it.key })).find(text)

    @Test
    fun `it finds the songs that are here by title, artist and release`() {
        song("1", "Hyperballad", "Björk", "Post")
        song("2", "Army of Me", "Björk", "Post", isHere = false)
        song("3", "Jóga", "Björk", "Homogenic", banned = true)
        song("4", "Post", "Somebody", "Other")
        assertEquals(listOf("1"), find("bjork").songs.map { it.id })
        assertEquals(listOf("4", "1"), find("post").songs.map { it.id })
        assertEquals(listOf("1"), find("bjork hyper").songs.map { it.id })
        assertTrue(find("army of me").songs.isEmpty())
    }

    @Test
    fun `it finds artists and releases of the songs that are here, with how many`() {
        song("1", "Hyperballad", "Björk", "Post")
        song("2", "Isobel", "Björk", "Post")
        song("3", "Náttúra", "Björk; Thom Yorke", "Single")
        val found = find("björk")
        assertEquals(listOf("Björk" to 3), found.artists.map { it.name to it.songCount })
        assertEquals(listOf(Triple("post", 2, "Björk")), find("post").releases.map { Triple(it.id, it.songCount, it.albumArtist) })
        assertEquals(listOf("thom yorke"), find("yorke").artists.map { it.id })
    }

    @Test
    fun `it finds downloaded stations and lists by name, also those with no song here`() {
        list(Source.station("s").copy(name = "Techno Nights"), "1")
        list(Source.playlist("p", "Techno 2024"), "1")
        list(Source.personalPlaylist("q", "My techno"), "1")
        list(Source.release("r", "Techno Classics"), "9")
        list(Source.Liked, "1")
        list(Downloads.InPlayer, "1")
        song("1", "Song", "Artist")
        val found = find("techno")
        assertEquals(listOf("s"), found.stations.map { it.stationId })
        assertEquals(listOf("Techno 2024", "My techno"), found.playlists.map { it.name })
        assertEquals(listOf("r"), found.releases.map { it.id })
        assertEquals(listOf(DownloadList.keyOf(Source.Liked)), find("liked").playlists.map { it.id })
    }

    @Test
    fun `the best comes first, then what is liked`() {
        song("1", "Metal", "B")
        song("2", "Metallica Song", "A")
        song("3", "Metallic", "C", liked = true)
        song("4", "Heavy Metal", "D")
        assertEquals(listOf("1", "3", "2", "4"), find("metal").songs.map { it.id })
    }

    @Test
    fun `a typo counts only when little else is found`() {
        song("1", "One", "Metallica")
        song("2", "Metz", "Somebody")
        assertEquals(listOf("1"), find("metalica").songs.map { it.id })
        assertEquals("Metallica", find("metalica").artists.single().name)
        repeat(5) { song("m$it", "Metalica $it", "Cover") }
        assertEquals(5, find("metalica").songs.size)
    }

    @Test
    fun `the top result is what matches best, a station on a tie`() {
        song("1", "Techno", "Artist")
        list(Source.station("s").copy(name = "Techno"), "1")
        assertTrue(topResult(find("techno")) is TopResult.OfStation)
        assertTrue(topResult(find("artist")) is TopResult.OfArtist)
        assertNull(topResult(find("nothing")))
    }

    @Test
    fun `it gives the most that the server gives, and is quick with thousands of songs`() {
        repeat(5_000) { song("$it", "Song number $it of the evening", "Artist ${it % 300}", "Release ${it % 500}") }
        val index = DownloadIndex(Shelf(songs, emptyMap()))
        index.find("warm up")
        val began = System.nanoTime()
        assertEquals(20, index.find("evening").songs.size)
        index.find("evenign numbr")
        val ms = (System.nanoTime() - began) / 1_000_000
        assertTrue("$ms ms", ms < 1_000)
    }

    @Test
    fun `nothing typed finds nothing`() = assertTrue(find("  ").songs.isEmpty())
}
