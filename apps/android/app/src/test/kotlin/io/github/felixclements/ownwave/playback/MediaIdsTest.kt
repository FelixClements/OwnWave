package io.github.felixclements.ownwave.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaIdsTest {
    @Test fun `station ids round trip`() {
        assertEquals("s1", MediaIds.parseStation(MediaIds.station("s1")))
        assertNull(MediaIds.parseStation("track:t1|station:s1"))
        assertNull(MediaIds.parseStation("station:"))
    }

    @Test fun `track ids round trip with and without a station`() {
        assertEquals(MediaIds.TrackRef("t1", "s1"), MediaIds.parseTrack(MediaIds.track("t1", "s1")))
        assertEquals(MediaIds.TrackRef("t1", null), MediaIds.parseTrack(MediaIds.track("t1", null)))
        assertNull(MediaIds.parseTrack("station:s1"))
        assertNull(MediaIds.parseTrack("track:"))
    }

    @Test fun `a queued track knows what it is played from`() {
        assertEquals(PlayedFrom("station", "s1"), MediaIds.parseTrack(MediaIds.track("t1", "s1"))!!.from)
        assertEquals(PlayedFrom("library"), MediaIds.parseTrack(MediaIds.track("t1", null))!!.from)
    }

    private val song = Song("t1", "Song", row = "t1 2026-12-27T10:00:00Z")

    @Test fun `a song of a list knows its list and its row`() {
        fun ref(source: Source) = MediaIds.parseTrack(MediaIds.track(song, source))!!
        assertEquals(PlayedFrom("liked"), ref(Source.Liked).from)
        assertEquals(PlayedFrom("library"), ref(Source.allTracks("a|b:c")).from)
        assertEquals(PlayedFrom("library"), ref(Source.Recent).from)
        assertEquals(PlayedFrom("artist", "a1"), ref(Source.artist("a1", "A")).from)
        assertEquals(PlayedFrom("playlist", "p1"), ref(Source.playlist("p1", "P")).from)
        assertEquals(PlayedFrom("search"), ref(Source.search("x")).from)
        listOf(Source.Liked, Source.playlist("p1", "P")).forEach {
            assertEquals("t1", ref(it).trackId)
            assertEquals("t1 2026-12-27T10:00:00Z", ref(it).row)
            // Without a station: `/played` and "Not in this station" go by this.
            assertNull(ref(it).stationId)
        }
    }

    @Test fun `a song of a release, also one that was queued from it, knows the release`() {
        val release = Source.release("r1", "R")
        val ref = MediaIds.parseTrack(MediaIds.track(song, release))!!
        assertEquals(PlayedFrom("release", "r1") to song.row, ref.from to ref.row)
        assertNull(ref.stationId)
        assertEquals(PlayedFrom("release", "r1"), MediaIds.parseTrack(MediaIds.track(song.copy(key = "k1"), release))!!.from)
    }

    @Test fun `a song of a personal playlist knows its entry`() {
        val id = MediaIds.track(Song("t1", "One", row = "e2"), Source.personalPlaylist("m1", "Mix"))
        assertEquals("track:t1|personal_playlist:m1|e2", id)
        assertEquals(MediaIds.TrackRef("t1", null, PlayedFrom("personal_playlist", "m1"), "e2"), MediaIds.parseTrack(id))
    }

    @Test fun `a station's song is written as before`() {
        assertEquals("track:t1|station:s1", MediaIds.track(song, Source.station("s1")))
        assertNull(MediaIds.parseTrack("track:t1|station:s1")!!.row)
    }

    @Test fun `a type that is not known does not become one`() {
        assertEquals(PlayedFrom("library"), MediaIds.parseTrack("track:t1|foo:1|r")!!.from)
        assertNull(MediaIds.parseTrack("track:t1|foo")!!.stationId)
        assertEquals(PlayedFrom("library"), MediaIds.parseTrack("track:t1|station:")!!.from)
    }

    @Test fun `a similar song is a listen of its own type, and not a row of the list`() {
        val similar = Source.similar(Source.release("r1", "R"), "R")
        val ref = MediaIds.parseTrack(MediaIds.track(Song("t1", "One"), similar))!!
        assertEquals(PlayedFrom("similar"), ref.from)
        assertEquals(true, ref.isSimilar)
        assertNull(ref.stationId)
        // Queued from there it is a queued song, and still of that type.
        val queued = MediaIds.parseTrack(MediaIds.track(Song("t1", "One", key = "k1"), similar))!!
        assertEquals(PlayedFrom("similar") to false, queued.from to queued.isSimilar)
        assertNull(MediaIds.parseList("list:similar"))
    }

    @Test fun `track uri gives the track id back and nothing else does`() {
        assertEquals("t1", MediaIds.trackIdFromUri(MediaIds.trackUri("t1")))
        assertNull(MediaIds.trackIdFromUri("https://example.com/track/t1"))
        assertNull(MediaIds.trackIdFromUri("ownwave://track/t1/x"))
        assertNull(MediaIds.trackIdFromUri("ownwave://track/"))
    }

    @Test fun `a song the user queued says what it was queued from, and which entry it is`() {
        fun ref(source: Source) = MediaIds.parseTrack(MediaIds.track(song.copy(key = "k1", round = 2), source))!!
        assertEquals(MediaIds.TrackRef("t1", "s1", key = "k1"), ref(Source.station("s1")))
        assertEquals(PlayedFrom("station", "s1"), ref(Source.station("s1")).from)
        for (source in listOf(Source.Liked, Source.Recent, Source.search("a|b:c"), Source.artist("a1", "A"), Source.playlist("p1", "P"))) {
            assertEquals(MediaIds.TrackRef("t1", null, PlayedFrom(source.type, source.id), row = null, key = "k1"), ref(source))
        }
    }

    @Test fun `a list that repeats tells its rounds apart`() {
        for (source in listOf(Source.Liked, Source.playlist("p1", "P"))) {
            val again = MediaIds.parseTrack(MediaIds.track(song.copy(round = 3), source))!!
            assertEquals(3, again.round)
            assertNull(again.key)
            assertEquals(MediaIds.parseTrack(MediaIds.track(song, source)), again.copy(round = 0))
        }
    }

    @Test fun `a list to play is one that Android Auto shows, and nothing else`() {
        val id = "11111111-1111-1111-1111-111111111111"
        for (list in listOf(PlayedFrom("liked"), PlayedFrom("release", id), PlayedFrom("personal_playlist", id))) {
            assertEquals(list, MediaIds.parseList(MediaIds.list(list.type, list.id)))
        }
        for (other in listOf("list:", "list:liked:$id", "list:release", "list:release:", "list:release:../1", "list:artist:$id", "list:library", "station:$id", "track:$id", id)) {
            assertNull(other, MediaIds.parseList(other))
        }
        // No other kind of id is taken for a list, or the other way around.
        assertNull(MediaIds.parseStation(MediaIds.list("release", id)))
        assertNull(MediaIds.parseTrack(MediaIds.list("release", id)))
    }
}
