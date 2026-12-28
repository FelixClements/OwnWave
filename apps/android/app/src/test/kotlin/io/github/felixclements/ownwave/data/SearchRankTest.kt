package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.Artist
import io.github.felixclements.ownwave.api.models.PersonalPlaylistHit
import io.github.felixclements.ownwave.api.models.ReleaseHit
import io.github.felixclements.ownwave.api.models.SearchHit
import io.github.felixclements.ownwave.api.models.SearchHit.Reason
import io.github.felixclements.ownwave.api.models.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The cases of `search.test.ts`: the same search has the same top result on the web. */
class SearchRankTest {
    private fun hit(title: String, reason: Reason = Reason.STATION, subtitle: String? = "30 tracks") =
        SearchHit(id = "station:$title", title = title, browsable = false, playable = true, reason = reason, subtitle = subtitle, stationId = title)

    private fun song(title: String, rank: Int? = null) = Track(id = title, title = title, matchRank = rank)
    private fun artist(name: String, rank: Int? = null) = Artist(id = name, name = name, matchRank = rank)
    private fun release(title: String, rank: Int) = ReleaseHit(id = title, title = title, songCount = 3, matchRank = rank)

    private fun playlist(name: String, rank: Int) = PersonalPlaylistHit(id = name, name = name, songCount = 3, matchRank = rank)

    private fun top(found: Found): Pair<String, String>? = when (val t = topResult(found)) {
        null -> null
        is TopResult.OfStation -> "station" to t.hit.title
        is TopResult.OfPlaylist -> "playlist" to t.playlist.name
        is TopResult.OfArtist -> "artist" to t.artist.name
        is TopResult.OfRelease -> "release" to t.release.title
        is TopResult.OfSong -> "song" to t.song.title
    }

    @Test fun `how well a station matches, on the scale of the API`() {
        val cases = listOf(
            Triple("techno", hit("Techno"), 0),
            Triple("beyonce", hit("Beyoncé"), 0),
            Triple(" deep   HOUSE ", hit("Deep House"), 0),
            Triple("ac/dc", hit("AC/DC"), 0),
            Triple("deep", hit("Deep House"), 1),
            Triple("hou", hit("Deep House"), 2),
            Triple("echno", hit("Techno"), 4), // inside a word, where songs are not found at all
            // By what goes with its name.
            Triple("techno", hit("Bunker", Reason.GENRE, "30 tracks · House, Techno"), 2),
            Triple("queen rock you", hit("Rock", Reason.GENRE, "30 tracks · Rock"), 4), // only a part of the text
            Triple("techno", hit("Bunker", Reason.GENRE, null), 4),
            Triple("workout", hit("Gym", Reason.PLAYLIST), 3),
            Triple("oxia", hit("Late Night", Reason.ARTIST), 3),
            Triple("!!!", hit("Anything"), 4),
        )
        for ((text, station, rank) in cases) assertEquals("$text: ${station.title}", rank, stationRank(text, station))
    }

    @Test fun `a station is not exact when the server left out words to find it`() {
        assertEquals(1, stationRank("techno radio", hit("Techno"), "techno"))
        assertEquals(0, stationRank("Techno", hit("Techno"), "techno"))
    }

    @Test fun `the top result is what matches best, of any kind`() {
        val all = Found("deep", stations = listOf(hit("So Deep")), artists = listOf(artist("Deep Purple", 1)), releases = listOf(release("In the Deep", 2)), songs = listOf(song("Deeper", 1)))
        assertEquals("artist" to "Deep Purple", top(all))
        assertEquals("song" to "Deep", top(all.copy(songs = listOf(song("Deep", 0)))))
        assertEquals("release" to "Deep", top(all.copy(releases = listOf(release("Deep", 0)))))
        assertEquals("station" to "Deep", top(all.copy(stations = listOf(hit("Deep")))))
    }

    @Test fun `it is a station on a tie, then an artist, a release and a song`() {
        val all = Found("deep", stations = listOf(hit("Deep")), artists = listOf(artist("Deep", 0)), releases = listOf(release("Deep", 0)), songs = listOf(song("Deep", 0)))
        assertEquals("station", top(all)?.first)
        assertEquals("artist", top(all.copy(stations = emptyList()))?.first)
        assertEquals("release", top(all.copy(stations = emptyList(), artists = emptyList()))?.first)
        assertEquals("song", top(all.copy(stations = emptyList(), artists = emptyList(), releases = emptyList()))?.first)
    }

    @Test fun `it is a playlist of the user before an artist, but after a station`() {
        val all = Found("deep", stations = listOf(hit("Deep")), playlists = listOf(playlist("Deep", 0)), artists = listOf(artist("Deep", 0)))
        assertEquals("station", top(all)?.first)
        assertEquals("playlist" to "Deep", top(all.copy(stations = emptyList())))
        assertEquals("artist", top(all.copy(stations = emptyList(), playlists = listOf(playlist("Deep Night", 1))))?.first)
    }

    @Test fun `it is never a typo match when something matches as typed`() {
        assertEquals("song" to "Red Dune Song", top(Found("dune", artists = listOf(artist("Tune", 4)), songs = listOf(song("Red Dune Song", 3)))))
        assertEquals("station" to "Late Night", top(Found("dune", stations = listOf(hit("Late Night", Reason.ARTIST)), artists = listOf(artist("Tune", 4)))))
    }

    @Test fun `it is the best station, also when the server puts another one first`() {
        assertEquals("station" to "House", top(Found("house", stations = listOf(hit("Late Night", Reason.PLAYLIST), hit("House")))))
    }

    @Test fun `it knows the text the server looked for`() {
        val found = Found("techno radio", stations = listOf(hit("Techno")), songs = listOf(song("Techno Radio", 0)))
        assertEquals("song", top(found.copy(searched = "techno"))?.first)
    }

    @Test fun `it is never a banned song`() {
        val banned = { s: Track -> s.id == "Deep" }
        assertEquals("song" to "Deeper", top(Found("deep", songs = listOf(song("Deep", 0), song("Deeper", 1)), banned = banned)))
        assertNull(top(Found("deep", songs = listOf(song("Deep", 0)), banned = banned)))
    }

    @Test fun `it is nothing without a match, or when nobody says how well something matches`() {
        assertNull(top(Found("x")))
        assertNull(top(Found("x", songs = listOf(song("x")), artists = listOf(artist("x")))))
    }
}
