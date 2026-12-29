package io.github.felixclements.ownwave.ui.stations

import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.api.models.StationPlaylist
import io.github.felixclements.ownwave.api.models.StationRequest
import io.github.felixclements.ownwave.ui.common.Format.quoted
import io.github.felixclements.ownwave.ui.common.stationLabel
import java.time.OffsetDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

/** A station from a playlist of the user, wherever a station shows (ADR 0013). */
class PlaylistStationTest {
    private val station = Station(
        id = "s1", name = "Night drive", kind = Station.Kind.CUSTOM, shared = false, enhance = false, allPlaylists = false,
        trackCount = 1250, genres = emptyList(), playlistIds = emptyList(), mainGenres = emptyList(), updatedAt = OffsetDateTime.MIN,
        personalPlaylist = StationPlaylist("p1", "Night drive"), playlistTrackCount = 1200, similarTrackCount = 50, similarSongs = true,
    )

    @Test fun `cards and its page say what it is`() {
        assertEquals("Playlist station", stationLabel(station) { it })
        assertEquals("Your playlist station", stationKind(station))
    }

    @Test fun `its page says how many songs come from where`() {
        assertEquals("1,200 from the playlist, 50 similar", fromPlaylist(station))
        assertEquals("1,200 from the playlist", fromPlaylist(station.copy(similarSongs = false, similarTrackCount = null)))
    }

    @Test fun `it says why it has no songs`() {
        assertEquals("Night drive is empty. Add songs to it, and this station plays them.", noSongs(StationPlaylist("p1", "Night drive"), songs = 0))
        assertEquals("You hid or banned every song of this station.", noSongs(StationPlaylist("p1", "Night drive"), songs = 3))
    }

    @Test fun `the editor sends a name only when it is another one, so that it goes on following the playlist`() {
        assertEquals(StationRequest(similarSongs = false), playlistStationChange(station, " Night drive ", similarSongs = false))
        assertEquals(StationRequest(name = "Motorway", similarSongs = true), playlistStationChange(station, "Motorway ", similarSongs = true))
    }

    @Test fun `deleting the station says that the playlist stays`() {
        assertEquals("Delete ${quoted("Night drive")}? The playlist stays.", deleteQuestion(station))
        assertEquals("Delete ${quoted("Night drive")}?", deleteQuestion(station.copy(personalPlaylist = null)))
        assertEquals("Delete ${quoted("Night drive")} for everyone?", deleteQuestion(station.copy(personalPlaylist = null, shared = true)))
    }

    @Test fun `deleting the playlist names its station only when there is one`() {
        assertEquals("Its station ${quoted("Motorway")} is deleted too. ", stationGoesToo(station.copy(name = "Motorway")))
        assertEquals("", stationGoesToo(null))
    }
}
