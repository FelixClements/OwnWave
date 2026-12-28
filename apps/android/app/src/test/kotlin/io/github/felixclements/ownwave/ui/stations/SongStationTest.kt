package io.github.felixclements.ownwave.ui.stations

import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.api.models.StationSong
import io.github.felixclements.ownwave.ui.common.stationLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.OffsetDateTime

/** A station from a song, wherever a station shows (ADR 0013). */
class SongStationTest {
    private val song = StationSong(id = "t1", title = "Deep Tide", inLibrary = true, artist = "Oxia")
    private val gone = song.copy(inLibrary = false)

    private fun station(song: StationSong? = null, artist: CreditedArtist? = null, genres: List<String> = emptyList()) = Station(
        id = "s1", name = "Deep Tide", kind = Station.Kind.CUSTOM, shared = false, enhance = false, allPlaylists = false,
        trackCount = 40, genres = genres, playlistIds = emptyList(), mainGenres = emptyList(), updatedAt = OffsetDateTime.MIN, song = song, artist = artist,
    )

    @Test fun `cards say what it is`() {
        assertEquals("Song station", stationLabel(station(song)) { it })
        assertEquals("Artist station", stationLabel(station(artist = CreditedArtist("a", "Oxia"))) { it })
        assertEquals("All genres", stationLabel(station()) { it })
        assertEquals("House, Techno", stationLabel(station(genres = listOf("house", "techno"))) { it.replaceFirstChar(Char::uppercase) })
        assertEquals("Your song station", stationKind(station(song)))
        assertEquals("Your artist station", stationKind(station(artist = CreditedArtist("a", "Oxia"))))
        assertEquals("Your station", stationKind(station()))
        assertEquals("Station", stationKind(station().copy(shared = true)))
        assertEquals("Genre station", stationKind(station().copy(kind = Station.Kind.GENRE)))
        assertEquals("Style station", stationKind(station().copy(kind = Station.Kind.GENRE, parentGenre = "house")))
    }

    @Test fun `says that it plays on without its song`() {
        assertNull(songIsGone(song, tracks = 40))
        assertEquals(
            "“Deep Tide” is not in the library right now. The station plays on with songs that sound like it.",
            songIsGone(gone, tracks = 40),
        )
        // Then the page says why there is nothing at all.
        assertNull(songIsGone(gone, tracks = 0))
    }

    @Test fun `says that it repeats quickly when it has only a few songs`() {
        assertNull(fewSongs(10))
        assertNull(fewSongs(0))
        assertEquals("Only 9 songs: few songs in your library sound like this one, so the station repeats quickly.", fewSongs(9))
        assertEquals("Only 1 song: few songs in your library sound like this one, so the station repeats quickly.", fewSongs(1))
    }

    @Test fun `says why it has no songs`() {
        assertEquals("You hid or banned every song of this station.", noSongs(song))
        assertEquals(
            "Neither “Deep Tide” nor a song that sounds like it is in the library right now. The station plays again when they are back.",
            noSongs(gone),
        )
    }
}
