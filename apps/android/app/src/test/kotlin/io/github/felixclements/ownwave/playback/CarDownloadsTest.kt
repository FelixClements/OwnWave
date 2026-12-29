package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.artwork.ArtworkUris
import io.github.felixclements.ownwave.downloads.DownloadIndex
import io.github.felixclements.ownwave.downloads.DownloadList
import io.github.felixclements.ownwave.downloads.DownloadedSong
import io.github.felixclements.ownwave.downloads.Kept
import io.github.felixclements.ownwave.downloads.Shelf
import io.github.felixclements.ownwave.downloads.Turn
import io.github.felixclements.ownwave.downloads.lastStation
import io.github.felixclements.ownwave.downloads.startable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarDownloadsTest {
    private fun id(n: Int) = "11111111-1111-1111-1111-%012d".format(n)
    private fun song(n: Int, isHere: Boolean = true) =
        DownloadedSong(Song(id(n), "Song $n", "Artist", "Album", releaseId = id(90)), Kept("$n", 1, "v", "high", 0).takeIf { isHere })

    private val lists = mutableListOf<DownloadList>()
    private val songs = (listOf(song(1), song(2), song(3, isHere = false))).associateBy { it.id }
    private var turns = emptyMap<String, Map<String, Turn>>()
    private val shelf get() = Shelf(songs, lists.associateBy { it.key }, turns = turns)
    private fun download(source: Source, vararg songs: Int) = DownloadList(source, songs.map(::id)).also { lists += it }
    private val car = CarDownloads(CarTexts("Your music", "Liked songs", "Playlists", "Releases", "Stations by playlist", "No name", madeForYou = "Made for you"))
    private fun children(node: String, seesYourMusic: Boolean = true) = car.children(shelf, node, seesYourMusic)

    private fun all() {
        download(Source.station(id(10)).copy(name = "Techno"), 1, 3)
        download(Source.station(id(11)).copy(name = "Empty"), 3)
        download(Source.Liked, 1, 2)
        download(Source.personalPlaylist(id(12), "Mix"), 2)
        download(Source.playlist(id(13), "From Spotify"), 1, 2, 3)
        download(Source.release(id(14), "Album"), 1)
        download(Source.release(id(15), "Not here"), 3)
    }

    @Test fun `the root has the stations first, and what is yours`() {
        all()
        assertEquals(listOf("stations", "your-music"), children("root").map { it.mediaId })
        assertTrue(children("root").all { it.browsable && !it.playable })
    }

    @Test fun `stations and lists that have songs here are there, and nothing that cannot play`() {
        all()
        assertEquals(listOf(BrowseEntry("station:${id(10)}", "Techno", "1 song", browsable = false, playable = true, ArtworkUris.track(id(1)))), children("stations"))
        assertEquals(listOf("list:liked", "your-music:playlists", "your-music:releases"), children("your-music").map { it.mediaId })
        assertEquals(listOf("From Spotify", "Mix"), children(CarTree.PLAYLISTS).map { it.title })
        assertEquals("2 songs", children(CarTree.PLAYLISTS).first().subtitle)
        assertEquals(listOf("list:release:${id(14)}"), children(CarTree.RELEASES).map { it.mediaId })
        assertEquals(ArtworkUris.release(id(14)), children(CarTree.RELEASES).single().artworkUri)
    }

    private fun daily(n: Int, name: String, type: String, vararg songs: Int) =
        DownloadList(Source.station(id(n)).copy(name = name), songs.map(::id), mark = "false;;[];false;null;null;null;daily:$type|5|50").also { lists += it }

    @Test fun `downloaded daily stations have their folder, before your music, and are with the stations too`() {
        all()
        daily(20, "Techno daily mix", "daily_mix", 1)
        daily(21, "Rediscover", "rediscover", 3)
        assertEquals(listOf("stations", "made-for-you", "your-music"), children("root").map { it.mediaId })
        assertEquals(listOf("station:${id(20)}"), children("made-for-you").map { it.mediaId })
        assertTrue("station:${id(20)}" in children("stations").map { it.mediaId })
        assertEquals(listOf("stations"), children("root", seesYourMusic = false).map { it.mediaId })
    }

    @Test fun `no folder for daily stations that have no song here`() {
        all()
        daily(21, "Rediscover", "rediscover", 3)
        assertEquals(listOf("stations", "your-music"), children("root").map { it.mediaId })
        assertEquals(emptyList<String>(), children("made-for-you").map { it.mediaId })
    }

    @Test fun `voice finds the daily stations that can play`() {
        all()
        daily(20, "Techno daily mix", "daily_mix", 1)
        daily(21, "Rediscover", "rediscover", 3)
        assertEquals(listOf(DailyStation(id(20), "Techno daily mix", "daily_mix", null)), car.daily(shelf))
        download(Source.personalPlaylist(id(22), "My daily mix"), 3)
        assertNull("nothing of it is here", car.named(shelf, "my daily mix", true))
        download(Source.personalPlaylist(id(23), "My Daily Mix"), 1)
        assertEquals(PlayedFrom(Source.PERSONAL_PLAYLIST, id(23)), car.named(shelf, "play my daily mix", true))
        assertNull(car.named(shelf, "play my daily mix", false))
    }

    @Test fun `every list that shows can be started`() {
        all()
        val shown = children("your-music").filter { it.playable } + children(CarTree.PLAYLISTS) + children(CarTree.RELEASES)
        assertEquals(4, shown.size)
        shown.forEach { entry -> assertTrue(entry.mediaId, MediaIds.parseList(entry.mediaId)?.let { from -> lists.any { it.source.type == from.type && it.source.id == from.id } } == true) }
    }

    @Test fun `a folder that was open when the connection went has the stations`() {
        all()
        for (node in listOf("recent", "genres", "genre:techno", "playlists", "playlist:${id(8)}")) assertEquals(node, listOf("Techno"), children(node).map { it.title })
    }

    @Test fun `folders without anything do not show, and who may not see your music does not`() {
        download(Source.station(id(10)).copy(name = "Techno"), 1)
        assertEquals(listOf("stations"), children("root").map { it.mediaId })
        all()
        assertEquals(listOf("stations"), children("root", seesYourMusic = false).map { it.mediaId })
    }

    @Test fun `search and voice find downloads that can play, stations first`() {
        all()
        download(Source.playlist(id(16), "Techno Mix"), 2)
        fun found(text: String, sees: Boolean = true) = car.found(shelf, DownloadIndex(shelf).find(text), sees)
        assertEquals(listOf("station:${id(10)}", "list:playlist:${id(16)}"), found("techno").map { it.mediaId })
        assertEquals(listOf("station:${id(10)}"), found("techno", sees = false).map { it.mediaId })
        assertEquals("nothing of it is here", emptyList<BrowseEntry>(), found("not here"))
        assertEquals(PlayedFrom(Source.STATION, id(10)), car.forVoice(shelf, DownloadIndex(shelf).find("techno"), true))
        assertEquals("a better match goes first", PlayedFrom(Source.PLAYLIST, id(16)), car.forVoice(shelf, DownloadIndex(shelf).find("techno mix"), true))
        assertEquals(PlayedFrom(Source.LIKED), car.forVoice(shelf, DownloadIndex(shelf).find("liked songs"), true))
        assertNull(car.forVoice(shelf, DownloadIndex(shelf).find("empty"), true))
        assertNull(car.forVoice(shelf, DownloadIndex(shelf).find("liked songs"), false))
    }

    @Test fun `the last station is the one that was heard last, or the first one`() {
        assertNull(shelf.lastStation())
        val first = download(Source.station(id(10)).copy(name = "A"), 1)
        val last = download(Source.station(id(20)).copy(name = "B"), 2)
        download(Source.station(id(30)).copy(name = "Nothing here"), 3)
        assertEquals(last.source.id, shelf.lastStation())
        turns = mapOf(first.key to mapOf(id(1) to Turn(5, true)))
        assertEquals(first.source.id, shelf.lastStation())
    }

    @Test fun `a card of Home can start what has a song here, and nothing else`() {
        all()
        val keys = shelf.startable()
        fun has(source: Source) = DownloadList.keyOf(source) in keys
        assertTrue(has(Source.station(id(10))) && has(Source.playlist(id(13), "another name")) && has(Source.personalPlaylist(id(12), "")))
        assertFalse("no song of it is here", has(Source.station(id(11))))
        assertFalse("not downloaded", has(Source.station(id(19))))
        // The release of the songs here, though only the playlists were downloaded.
        assertTrue(has(Source.release(id(90), "Album")))
        assertFalse(has(Source.release(id(15), "Not here")))
    }
}
