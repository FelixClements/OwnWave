package io.github.felixclements.ownwave.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.playback.ListQueue
import io.github.felixclements.ownwave.playback.Queued
import io.github.felixclements.ownwave.playback.Repeat
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResumeStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val point = ResumePoint("s", "t", "Title", "A; B", "Album", 1_000, 500)
    private val artists = listOf(CreditedArtist("1", "Ann \"Q\", Ü"), CreditedArtist("2", "B"))

    @Test fun `the saved song keeps its credited artists`() = runTest {
        val store = ResumeStore(PreferenceDataStoreFactory.create(scope = backgroundScope) { folder.root.resolve("a.preferences_pb") })
        assertNull(store.load())
        store.save(point.copy(artists = artists, similar = true))
        assertEquals(point.copy(artists = artists, similar = true), store.load())
        store.save(point)
        assertEquals(point, store.load())
    }

    @Test fun `a song saved by an older app, or with unreadable artists, still resumes`() = runTest {
        val data = PreferenceDataStoreFactory.create(scope = backgroundScope) { folder.root.resolve("b.preferences_pb") }
        data.edit {
            it[stringPreferencesKey("station")] = "s"
            it[stringPreferencesKey("track")] = "t"
            it[stringPreferencesKey("artist")] = "A; B"
        }
        val old = ResumePoint("s", "t", title = null, artist = "A; B", album = null, durationMs = null, positionMs = 0)
        assertEquals(old, ResumeStore(data).load())
        data.edit { it[stringPreferencesKey("artists")] = "not json" }
        assertEquals(old, ResumeStore(data).load())
    }

    private val list = ListPoint(Source.playlist("p", "Mix"), row = "r7", place = 7, began = "r2", seed = -5)

    @Test fun `a list is saved with what finds the place again`() = runTest {
        val store = ResumeStore(PreferenceDataStoreFactory.create(scope = backgroundScope) { folder.root.resolve("c.preferences_pb") })
        for (l in listOf(
            list,
            ListPoint(Source.Liked, "t", 0),
            ListPoint(Source.Recent, "t 1", 3, began = "t 1"),
            ListPoint(Source.allTracks("daft \"punk\" |"), "t", 5_000),
            ListPoint(Source.search("x"), "t", 0),
            ListPoint(Source.personalPlaylist("m1", "Mix"), "e2", 1),
        )) {
            store.save(point.copy(stationId = null, list = l))
            assertEquals(point.copy(stationId = null, list = l), store.load())
        }
        // Back to a station: nothing of the list stays.
        store.save(point)
        assertEquals(point, store.load())
        store.clear()
        assertNull(store.load())
    }

    @Test fun `a release is saved like any list, and each song with the release it is on`() = runTest {
        val data = PreferenceDataStoreFactory.create(scope = backgroundScope) { folder.root.resolve("r.preferences_pb") }
        val store = ResumeStore(data)
        val p = point.copy(stationId = null, releaseId = "r1", list = ListPoint(Source.release("r1", "Long | \"Title\""), "t", 3))
        store.save(p)
        assertEquals(p, store.load())
        assertEquals("r1", store.load()!!.song().releaseId)
        store.save(point)
        assertNull(store.load()!!.releaseId)
        // An app from before releases saves another song, and leaves what it does not know.
        store.save(point.copy(releaseId = "r1"))
        data.edit { it[stringPreferencesKey("track")] = "t2" }
        assertNull(store.load()!!.releaseId)
    }

    @Test fun `an older app finds nothing to resume in a list, and what it saves after that counts`() = runTest {
        val data = PreferenceDataStoreFactory.create(scope = backgroundScope) { folder.root.resolve("d.preferences_pb") }
        val store = ResumeStore(data)
        store.save(point)
        store.save(point.copy(stationId = null, list = list))
        // It reads the station first, and gives up without one.
        assertNull(data.data.first()[stringPreferencesKey("station")])
        data.edit {
            it[stringPreferencesKey("station")] = "s2"
            it[stringPreferencesKey("track")] = "t2"
        }
        assertEquals("s2", store.load()!!.stationId)
        assertNull(store.load()!!.list)
    }

    @Test fun `a list this app does not know is nothing to resume`() = runTest {
        val data = PreferenceDataStoreFactory.create(scope = backgroundScope) { folder.root.resolve("e.preferences_pb") }
        val store = ResumeStore(data)
        store.save(point.copy(stationId = null, list = list))
        data.edit { it[stringPreferencesKey("list_type")] = "from_a_later_app" }
        assertNull(store.load())
    }

    @Test fun `a list that was over is not over any more for what an older app played of it`() = runTest {
        val data = PreferenceDataStoreFactory.create(scope = backgroundScope) { folder.root.resolve("o.preferences_pb") }
        val store = ResumeStore(data)
        store.save(point.copy(stationId = null, positionMs = 0, list = ListPoint(Source.Liked, "t", 0, over = true)))
        assertEquals(true, store.load()!!.list!!.over)
        // It does not know this value, and leaves it where it is.
        data.edit { it[longPreferencesKey("position_ms")] = 9_000 }
        assertEquals(false, store.load()!!.list!!.over)
        data.edit {
            it[longPreferencesKey("position_ms")] = 0
            it[stringPreferencesKey("list_row")] = "t2"
        }
        assertEquals(false, store.load()!!.list!!.over)
    }

    @Test fun `unknown artists are not encoded`() {
        assertNull(SongArtists.encode(null))
        assertNull(SongArtists.encode(emptyList()))
        assertEquals(artists, SongArtists.decode(SongArtists.encode(artists)))
        assertEquals(emptyList<CreditedArtist>(), SongArtists.decode(null))
        assertEquals(emptyList<CreditedArtist>(), SongArtists.decode("{}"))
    }

    // --- Queued songs ---------------------------------------------------------------------------

    private fun file(name: String, scope: CoroutineScope) =
        PreferenceDataStoreFactory.create(scope = scope) { folder.root.resolve("$name.preferences_pb") }

    private val queued = listOf(
        Queued(Song("1", "One \"1\" | ü", "A; B", "Album", 1_000, artists, liked = true, key = "k1", releaseId = "r1"), Source.release("r1", "Album")),
        Queued(Song("1", "One", key = "k2"), Source.station("s")),
        Queued(Song("2", "Two", banned = true, similar = true, key = "k3"), Source.Recent),
        Queued(Song("3", "Three", key = "k4"), Source.allTracks("daft \"punk\" |")),
    )

    @Test fun `queued songs and repeat are kept, each with what it was queued from`() = runTest {
        val store = ResumeStore(file("p1", backgroundScope), file("q1", backgroundScope))
        assertEquals(SavedQueue(), store.loadQueue())
        for (repeat in Repeat.entries) {
            store.saveQueue(SavedQueue(queued, repeat))
            assertEquals(SavedQueue(queued, repeat), store.loadQueue())
        }
        // Without a song that plays: that is the next one, not nothing.
        assertNull(store.load())
        store.clear()
        assertEquals(SavedQueue(), store.loadQueue())
    }

    @Test fun `a queued song that plays is saved with the place of its source`() = runTest {
        val store = ResumeStore(file("p2", backgroundScope), file("q2", backgroundScope))
        val playing = point.copy(key = "k1", from = Source.playlist("p", "Mix"), liked = true)
        for (p in listOf(
            playing,
            playing.copy(stationId = null, list = list.copy(mixed = ListQueue.Mark("r 5 |", 5))),
            playing.copy(stationId = null, list = ListPoint(Source.Liked, "", -1)),
            playing.copy(stationId = null),
        )) {
            store.save(p)
            assertEquals(p, store.load())
        }
        // It was saved as the one that plays before the queue was saved without it.
        store.saveQueue(SavedQueue(queued))
        assertEquals(listOf("k2", "k3", "k4"), store.loadQueue().queued.map { it.key })
        store.save(point)
        assertEquals(point, store.load())
        assertEquals(4, store.loadQueue().queued.size)
    }

    @Test fun `what an older app saves after that does not become a queued song`() = runTest {
        val data = file("p3", backgroundScope)
        val store = ResumeStore(data, file("q3", backgroundScope))
        store.save(point.copy(stationId = null, list = list.copy(mixed = ListQueue.Mark("r5", 5)), key = "k1", from = Source.Liked))
        // It knows none of the new entries, so it leaves them.
        data.edit {
            it[stringPreferencesKey("track")] = "t2"
            it[longPreferencesKey("list_seed")] = 9
        }
        val old = store.load()!!
        assertNull(old.key)
        assertNull(old.from)
        assertEquals(9L, old.list!!.seed)
        assertNull(old.list.mixed)
        data.edit { it[stringPreferencesKey("station")] = "s2" }
        assertEquals(ResumePoint("s2", "t2", "Title", "A; B", "Album", 1_000, 500), store.load())
    }

    @Test fun `what cannot be read is left out, and the rest stays`() = runTest {
        val data = file("q4", backgroundScope)
        val store = ResumeStore(file("p4", backgroundScope), data)
        store.saveQueue(SavedQueue(queued.take(2)))
        val text = data.data.first()[stringPreferencesKey("queued")]!!
        data.edit {
            it[stringPreferencesKey("queued")] = text.replace("\"station\"", "\"from_a_later_app\"").replaceFirst("[{", "[7,{\"id\":\"x\"},{\"new\":[1],")
            it[stringPreferencesKey("repeat")] = "TWICE"
        }
        assertEquals(SavedQueue(queued.take(1)), store.loadQueue())
        data.edit { it[stringPreferencesKey("queued")] = "not json" }
        assertEquals(SavedQueue(), store.loadQueue())
    }

    @Test fun `one song goes from a page to the player as text`() {
        queued.forEach { assertEquals(it, QueueJson.decode(QueueJson.encode(it))) }
        val new = Queued(Song("1", "One"), Source.search("x"))
        assertEquals(new, QueueJson.decode(QueueJson.encode(new)))
        assertNull(QueueJson.decode(null))
        assertNull(QueueJson.decode("[]"))
    }

    // --- Similar songs after a list -------------------------------------------------------------

    private val song = Song("x", "Song \"X\"", "A", "Album", 200_000, artists, liked = true, releaseId = "r1")
    private val follow = SimilarSongs("run1", Source.similar(list.source, "Mix"), listOf(Song("w", "W"), song, Song("y", "Y")))

    /** The list at its last song from the start, and a similar song on its way. */
    private val after = point.copy(stationId = null, positionMs = 0, list = list, counted = listOf("t", "w"), follow = follow, beyond = Beyond(song, 7_000))

    @Test fun `a similar song is saved with those around it, and the list at its last song`() = runTest {
        val resume = PreferenceDataStoreFactory.create(scope = backgroundScope) { folder.root.resolve("s1.preferences_pb") }
        val queue = PreferenceDataStoreFactory.create(scope = backgroundScope) { folder.root.resolve("s2.preferences_pb") }
        val store = ResumeStore(resume, queue)
        store.save(after)
        // The app was ended before the other file was written: the song that plays is there all the same.
        assertEquals(after.copy(follow = follow.copy(songs = listOf(song))), store.load())
        store.saveQueue(SavedQueue(similar = follow))
        assertEquals(after, store.load())
        assertEquals(SavedQueue(similar = follow), store.loadQueue())
        assertEquals(song, store.load()!!.song())
        assertEquals(7_000L, store.load()!!.startMs)
        assertEquals(follow.source, store.load()!!.playedFrom)
        // A queued song in between, and the last song of the list with what was found.
        val queued = after.copy(trackId = "q", key = "k", from = Source.similar(list.source, "Mix"), positionMs = 9_000, beyond = Beyond(song))
        val last = after.copy(positionMs = 9_000, beyond = null)
        for (p in listOf(queued, queued.copy(beyond = Beyond(null)), last, last.copy(follow = null), last.copy(follow = null, counted = emptyList()))) {
            store.save(p)
            assertEquals(p, store.load())
        }
        // What belongs to another list is left out.
        store.saveQueue(SavedQueue(similar = follow.copy(id = "run2")))
        store.save(last)
        assertEquals(emptyList<Song>(), store.load()!!.follow!!.songs)
        // The position is saved every few seconds, so that file stays small.
        assertTrue(folder.root.resolve("s1.preferences_pb").length() < 3_000)
        store.save(point)
        assertEquals(point, store.load())
        store.clear()
        assertNull(store.load())
        assertEquals(SavedQueue(), store.loadQueue())
    }

    @Test fun `an older app goes on with the list, and what it saves after that counts`() = runTest {
        val data = PreferenceDataStoreFactory.create(scope = backgroundScope) { folder.root.resolve("s3.preferences_pb") }
        val store = ResumeStore(data)
        val position = longPreferencesKey("position_ms")
        store.saveQueue(SavedQueue(similar = follow))
        store.save(after)
        // What an older app reads.
        val prefs = data.data.first()
        assertEquals("t", prefs[stringPreferencesKey("track")])
        assertEquals("playlist", prefs[stringPreferencesKey("list_type")])
        assertEquals("r7", prefs[stringPreferencesKey("list_row")])
        assertEquals(0L, prefs[position])
        // It plays that song on.
        data.edit { it[position] = 3_000 }
        assertEquals(point.copy(stationId = null, positionMs = 3_000, list = list, counted = after.counted), store.load())
        // Then the list was over: of a list with one song, that is the same song.
        data.edit {
            it[position] = 0
            it[stringPreferencesKey("list_over")] = "r7"
        }
        assertNull(store.load()!!.beyond)
        assertEquals("t", store.load()!!.song().id)
        // Or it went to another song of the list, or to another list.
        for (key in listOf("track", "list_row", "list_id")) {
            store.save(after)
            data.edit { it[stringPreferencesKey(key)] = "other" }
            assertNull(key, store.load()!!.follow)
            assertEquals(key, emptyList<String>(), store.load()!!.counted)
        }
        store.save(after)
        data.edit { it[stringPreferencesKey("after")] = "{broken" }
        assertEquals(point.copy(stationId = null, positionMs = 0, list = list), store.load())
    }

    @Test fun `a similar song in the queue is for an older app a song of the list`() {
        val queued = Queued(Song("x", "X", key = "k"), Source.similar(Source.release("r1", "Album"), "Album"))
        val text = QueueJson.encode(listOf(queued))
        assertEquals(listOf(queued), QueueJson.decodeList(text))
        assertTrue(text, "\"type\":\"release\",\"id\":\"r1\"" in text)
    }
}
