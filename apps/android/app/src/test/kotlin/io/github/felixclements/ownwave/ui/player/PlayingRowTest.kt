package io.github.felixclements.ownwave.ui.player

import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayingRowTest {
    private val playlist = Source.playlist("p", "Mix")
    private val list = SongList.whole(playlist, listOf(Song("a", "A", row = "1"), Song("b", "B", row = "2"), Song("a", "A", row = "3")))

    private fun playing(id: String, source: Source?, row: String?) =
        PlayerUiState(current = TrackUi("", "", null, null, trackId = id), source = source, row = row)

    @Test fun `marks the row that plays, not the same song further up`() {
        assertEquals("3", playingRow(list, playing("a", playlist, "3")))
        // The name of a playlist can change while it plays.
        assertEquals("3", playingRow(list, playing("a", playlist.copy(name = "Old name"), "3")))
    }

    @Test fun `marks the first row of a song that plays from somewhere else`() {
        assertEquals("1", playingRow(list, playing("a", Source.playlist("other", "Mix"), "3")))
        assertEquals("1", playingRow(list, playing("a", Source.station("s"), null)))
        assertNull(playingRow(list, playing("c", playlist, "3")))
        assertNull(playingRow(list, PlayerUiState()))
    }

    @Test fun `Play on a page starts what it shows when the list is over, and goes on or pauses else`() {
        fun presses(state: PlayerUiState) = playsOn(playlist, state)
        val current = playing("a", playlist, "1").copy(playing = playlist)
        assertTrue(presses(current))
        assertTrue(presses(current.copy(isPlaying = true)))
        assertFalse(presses(current.copy(over = true)))
        assertFalse(presses(current.copy(playing = Source.playlist("other", "Mix"))))
    }
}
