package io.github.felixclements.ownwave.ui.player

import io.github.felixclements.ownwave.playback.Repeat
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpNextTest {
    @Test fun `repeat goes round, and a station has no repeat all`() {
        fun round(station: Boolean) = generateSequence(Repeat.OFF) { nextRepeat(it, station) }.take(4).toList()
        assertEquals(listOf(Repeat.OFF, Repeat.ALL, Repeat.ONE, Repeat.OFF), round(station = false))
        assertEquals(listOf(Repeat.OFF, Repeat.ONE, Repeat.OFF, Repeat.ONE), round(station = true))
        // It is off there, so the first tap switches it on.
        assertEquals(Repeat.ONE, nextRepeat(Repeat.ALL, station = true))
    }

    @Test fun `a dragged song takes the place it is over by half`() {
        assertEquals(0, placeAt(-500f, height = 100, count = 4))
        assertEquals(0, placeAt(49f, height = 100, count = 4))
        assertEquals(1, placeAt(51f, height = 100, count = 4))
        assertEquals(2, placeAt(160f, height = 100, count = 4))
        assertEquals(3, placeAt(5_000f, height = 100, count = 4))
        assertEquals(0, placeAt(10f, height = 0, count = 4))
        assertEquals(listOf("b", "c", "a", "d"), listOf("a", "b", "c", "d").moved(0, 2))
        assertEquals(listOf("d", "a", "b", "c"), listOf("a", "b", "c", "d").moved(3, 0))
    }

    @Test fun `a queued song marks the first row with it, not the row it was queued from`() {
        val playlist = Source.playlist("p", "Mix")
        val list = SongList.whole(playlist, listOf(Song("a", "A", row = "1"), Song("b", "B", row = "2"), Song("a", "A", row = "3")))
        val state = PlayerUiState(TrackUi("", "", null, null, trackId = "a", key = "k"), source = playlist, row = null, isQueued = true)
        assertEquals("1", playingRow(list, state))
    }

    @Test fun `the station that plays stays the same while a song that was queued elsewhere does`() {
        val queued = PlayerUiState(source = Source.Liked, isQueued = true, playing = Source.station("s"))
        assertEquals("s", queued.stationId)
        assertNull(queued.copy(source = Source.station("s"), playing = Source.Liked).stationId)
    }

    @Test fun `names a station as it is called now`() {
        assertEquals("House", Source.station("s").shownName(mapOf("s" to "House")))
        assertEquals("Mix", Source.playlist("p", "Mix").shownName(mapOf("p" to "x")))
        assertEquals("", Source.station("s").shownName(emptyMap()))
        assertEquals("", (null as Source?).shownName(emptyMap()))
    }
}
