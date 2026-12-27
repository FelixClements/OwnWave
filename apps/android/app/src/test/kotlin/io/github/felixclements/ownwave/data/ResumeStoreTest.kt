package io.github.felixclements.ownwave.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test fun `unknown artists are not encoded`() {
        assertNull(SongArtists.encode(null))
        assertNull(SongArtists.encode(emptyList()))
        assertEquals(artists, SongArtists.decode(SongArtists.encode(artists)))
        assertEquals(emptyList<CreditedArtist>(), SongArtists.decode(null))
        assertEquals(emptyList<CreditedArtist>(), SongArtists.decode("{}"))
    }
}
