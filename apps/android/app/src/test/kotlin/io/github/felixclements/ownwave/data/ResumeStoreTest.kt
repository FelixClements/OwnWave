package io.github.felixclements.ownwave.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.felixclements.ownwave.api.models.CreditedArtist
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

    @Test fun `unknown artists are not encoded`() {
        assertNull(SongArtists.encode(null))
        assertNull(SongArtists.encode(emptyList()))
        assertEquals(artists, SongArtists.decode(SongArtists.encode(artists)))
        assertEquals(emptyList<CreditedArtist>(), SongArtists.decode(null))
        assertEquals(emptyList<CreditedArtist>(), SongArtists.decode("{}"))
    }
}
