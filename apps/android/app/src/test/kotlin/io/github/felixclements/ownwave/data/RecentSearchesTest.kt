package io.github.felixclements.ownwave.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The cases of `recent-searches.test.ts`, and what is the app's own: signing out. */
class RecentSearchesTest {
    @get:Rule val folder = TemporaryFolder()

    private var signedIn: String? = null
    private fun TestScope.file(): DataStore<Preferences> = PreferenceDataStoreFactory.create(scope = backgroundScope) { folder.root.resolve("s.preferences_pb") }
    private fun store(file: DataStore<Preferences>) = RecentSearches(file) { signedIn }
    private suspend fun RecentSearches.now(user: String) = of(user).first()
    private suspend fun RecentSearches.add(user: String, vararg texts: String) {
        signedIn = user
        texts.forEach { remember(user, it) }
    }

    @Test fun `are the last ones first, each once, for their user`() = runTest {
        val s = store(file())
        s.add("a", "daft punk", "oxia", "  Daft   Punk ")
        assertEquals(listOf("Daft Punk", "oxia"), s.now("a"))
        assertEquals(emptyList<String>(), s.now("b"))
    }

    @Test fun `are 10 at most, and not longer than a search can be`() = runTest {
        val s = store(file())
        repeat(15) { s.add("a", "text $it") }
        assertEquals((14 downTo 5).map { "text $it" }, s.now("a"))
        s.add("a", "x".repeat(5000))
        assertEquals(200, s.now("a")[0].length)
        s.add("a", "   ")
        assertEquals(10, s.now("a").size)
    }

    @Test fun `can be removed, one or all`() = runTest {
        val file = file()
        val s = store(file)
        s.add("a", "one", "two", "three")
        s.forget("a", "TWO ")
        assertEquals(listOf("three", "one"), s.now("a"))
        s.add("b", "other")
        signedIn = "a"
        s.forgetAll("a")
        assertEquals(emptyList<String>(), s.now("a"))
        assertEquals(listOf("other"), s.now("b"))
        s.clear()
        assertTrue(file.data.first().asMap().isEmpty())
    }

    @Test fun `survive a damaged entry`() = runTest {
        val file = file()
        val s = store(file)
        for ((stored, kept) in listOf(
            """{"v":1""" to emptyList(),
            """{"a":1}""" to emptyList(),
            "null" to emptyList(),
            "\"text\"" to emptyList(),
            """[1, null, "ok", {}, "", "  ", "OK"]""" to listOf("ok"),
        )) {
            file.edit { it[stringPreferencesKey("searches.a")] = stored }
            assertEquals(stored, kept, s.now("a"))
            s.add("a", "new")
            assertEquals(listOf("new") + kept, s.now("a"))
        }
    }

    @Test fun `a search that is written after its user signed out leaves nothing behind`() = runTest {
        val file = file()
        val s = store(file)
        s.add("a", "one")
        signedIn = null
        s.clear()
        s.remember("a", "two")
        assertTrue(file.data.first().asMap().isEmpty())
        // Nor once someone else is signed in.
        signedIn = "b"
        s.remember("a", "two")
        assertTrue(file.data.first().asMap().isEmpty())
    }
}
