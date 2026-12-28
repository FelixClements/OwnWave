package io.github.felixclements.ownwave.ui.player

import io.github.felixclements.ownwave.playback.MediaIds
import io.github.felixclements.ownwave.playback.Repeat
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongStart
import io.github.felixclements.ownwave.playback.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the pages say about the song that plays and what follows it (ADR 0010, rules 22 to 35). */
class WhatPlaysTest {
    private val list = Source.release("r", "Blue")
    private val similar = Source.similar(list, "Blue")
    private val station = Source.station("s")

    private fun ref(source: Source, key: String? = null) = MediaIds.parseTrack(MediaIds.track(Song("a", "A", key = key), source))

    @Test fun `a song of the list plays from the list, with the name the service knows`() {
        assertEquals(list, origin(ref(list), own = null, shown = list))
        assertEquals(Origin(from = list, source = list, playing = list), origins(ref(list), own = null, shown = list, fresh = true))
    }

    @Test fun `a similar song plays from the similar songs, and links to the page of the list`() {
        val origins = origins(ref(similar), own = similar, shown = similar, fresh = true)
        assertEquals("Similar to Blue", origins.source?.name)
        assertEquals(similar, origins.playing)
    }

    @Test fun `a row of the list that comes while similar songs play is of the list`() {
        // "Repeat all" was switched on: the list starts again after this song.
        assertEquals(list, origin(ref(list), own = null, shown = similar))
    }

    @Test fun `a song that plays on in its new station is shown as from there, and stays a similar song`() {
        assertEquals(Origin(from = similar, source = station, playing = station), origins(ref(similar), own = similar, shown = station, fresh = true))
        val ofList = origins(ref(list), own = null, shown = station, fresh = true)
        assertEquals(Source.RELEASE to station, ofList.from?.type to ofList.source)
    }

    @Test fun `extras of the song before do not say what this one plays from`() {
        // A list was started after a station, and the player is faster than the extras.
        val origins = origins(ref(list), own = null, shown = station, fresh = false)
        assertEquals(Source.RELEASE to "r", origins.source?.let { it.type to it.id })
        assertEquals(origins.source, origins.playing)
        // The other way round.
        assertEquals(station, origins(ref(station), own = null, shown = list, fresh = false).playing)
        assertTrue(origins(ref(similar), own = similar, shown = list, fresh = false).playing!!.isSimilar)
    }

    @Test fun `a queued song is from where it was queued, and what it interrupts stays`() {
        assertEquals(
            Origin(from = Source.Liked, source = Source.Liked, playing = similar),
            origins(ref(Source.Liked, key = "k"), own = Source.Liked, shown = similar, fresh = true),
        )
        // A song that was queued while a station plays is not from that station.
        assertEquals(Source.Liked, origins(ref(Source.Liked, key = "k"), own = Source.Liked, shown = station, fresh = true).source)
    }

    @Test fun `nothing plays from nothing`() {
        assertEquals(Origin(null, null, null), origins(null, own = null, shown = null, fresh = true))
    }

    @Test fun `play on the page of the list starts it while similar songs play`() {
        val state = PlayerUiState(source = similar, playing = similar)
        assertFalse(playsOn(list, state))
        assertTrue(state.beyond)
        assertNull(state.stationId)
    }

    // --- Up next ---------------------------------------------------------------------------------

    private val onList = PlayerUiState(source = list, playing = list)
    private val onSimilar = PlayerUiState(source = similar, playing = similar)
    private val next = listOf(TrackUi("", "", null, null))

    @Test fun `says what follows the list`() {
        assertEquals("They load while the last song plays.", afterList(onList, playOn = true))
        assertEquals("They follow when the list ends.", afterList(onList.copy(more = true), playOn = true))
        assertEquals("No similar songs were found.", afterList(onList.copy(noneSimilar = true), playOn = true))
        assertNull(afterList(onList.copy(similarNext = next), playOn = true))
        assertEquals("More load as you listen.", afterList(onSimilar, playOn = true))
        assertEquals("No more similar songs were found.", afterList(onSimilar.copy(noneSimilar = true), playOn = true))
    }

    @Test fun `says that nothing follows with the setting off`() {
        assertEquals("Playback stops when the list ends.", afterList(onList, playOn = false))
        assertEquals("Playback stops after this song.", afterList(onSimilar, playOn = false))
    }

    @Test fun `says that nothing follows while repeat is on`() {
        assertEquals("Not while repeat is on.", afterList(onList.copy(repeat = Repeat.ALL), playOn = true))
        assertEquals("Not while repeat is on.", afterList(onList.copy(repeat = Repeat.ONE), playOn = true))
        assertEquals("Not while repeat is on.", afterList(onSimilar.copy(repeat = Repeat.ALL), playOn = true))
        // Next goes on with similar songs then.
        assertEquals("More load as you listen.", afterList(onSimilar.copy(repeat = Repeat.ONE), playOn = true))
    }

    @Test fun `says why the list has no next song`() {
        assertEquals("This is the last song of the list.", noNext(onList))
        assertEquals("More tracks load as you listen.", noNext(onList.copy(more = true)))
        assertEquals("More tracks load as you listen.", noNext(PlayerUiState(source = station, playing = station, more = true)))
        // Only a queued song.
        assertEquals("This is the last song.", noNext(PlayerUiState(source = Source.Liked, isQueued = true)))
        assertNull(noNext(onList.copy(upNext = next)))
        assertNull(noNext(onList.copy(queued = next)))
        assertNull(noNext(onSimilar))
        assertEquals("More tracks load as you listen.", noNext(onList.copy(queued = next, more = true)))
    }

    // --- Start station ---------------------------------------------------------------------------

    @Test fun `says how a station started`() {
        assertEquals("Started the station “Nude”", started(SongStart.STARTED, "Nude"))
        assertEquals("Started the station “Nude”. This song plays on.", started(SongStart.PLAYS_ON, "Nude"))
        assertEquals("The station “Nude” plays already", started(SongStart.PLAYING, "Nude"))
        assertEquals("The station “Nude” has nothing to play: you banned or hid all of its songs", started(SongStart.EMPTY, "Nude"))
    }
}
