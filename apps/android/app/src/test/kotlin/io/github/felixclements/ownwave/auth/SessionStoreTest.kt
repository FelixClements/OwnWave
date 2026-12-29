package io.github.felixclements.ownwave.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Signing out leaves nothing of the user on the device, whoever asked for it and whatever comes next. */
class SessionStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private object Plain : TokenCipher() {
        override fun encrypt(plain: String) = plain
        override fun decrypt(stored: String) = stored.takeIf { it != "unreadable" }
    }

    /** Writes wait for [gate], as on a slow device. */
    private class SlowStore(private val inner: DataStore<Preferences>) : DataStore<Preferences> by inner {
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            gate?.await()
            return inner.updateData(transform)
        }
    }

    private fun session(user: String, token: String = "token-$user") =
        Session("https://ownwave.example/".toHttpUrl(), token, user, user, isAdmin = false)

    private val anna = session("anna")
    private val ben = session("ben")
    private val token = stringPreferencesKey("token")

    /** Whose things are on the device besides the session: the resume point, the queue and the recent searches. */
    private var belongings = mutableListOf<String>()

    private fun TestScope.file() = SlowStore(PreferenceDataStoreFactory.create(scope = backgroundScope) { folder.root.resolve("session.preferences_pb") })
    private suspend fun TestScope.store(file: DataStore<Preferences>) =
        SessionStore(file, Plain, backgroundScope) { belongings.clear() }.also { it.state.first { s -> s !is SessionState.Loading } }

    @Test fun `a session is there again after a restart`() = runTest {
        val file = file()
        store(file).save(anna)
        belongings += "anna"
        assertEquals(anna, store(file).current)
        assertEquals(listOf("anna"), belongings)
    }

    @Test fun `signing out empties the file when the screen that asked is gone at once`() = runTest {
        val file = file()
        val store = store(file)
        store.save(anna)
        belongings += "anna"
        file.gate = CompletableDeferred()
        // As a screen does: it closes, and its scope ends, as soon as nobody is signed in.
        val screen = launch { store.clear(anna) }
        store.state.first { it is SessionState.SignedOut }
        screen.cancelAndJoin()
        file.gate!!.complete(Unit)
        file.gate = null
        runCurrent()
        assertNull(file.data.first { it[token] == null }[token])
        assertEquals(SessionState.SignedOut, store(file).state.value)
        assertEquals(emptyList<String>(), belongings)
    }

    @Test fun `signing in right after signing out keeps the new session, and nothing of the old user`() = runTest {
        val file = file()
        val store = store(file)
        store.save(anna)
        belongings += "anna"
        val slow = CompletableDeferred<Unit>().also { file.gate = it }
        val out = launch { store.clear(anna) }
        runCurrent()
        val signIn = launch {
            store.save(ben)
            assertEquals(emptyList<String>(), belongings)
            belongings += "ben"
        }
        runCurrent()
        file.gate = null
        slow.complete(Unit)
        out.join()
        signIn.join()
        assertEquals(ben, store.current)
        assertEquals("token-ben", file.data.first()[token])
        assertEquals(listOf("ben"), belongings)
        assertEquals(ben, store(file).current)
    }

    @Test fun `a late 401 or sign-out of an old session leaves the new one alone`() = runTest {
        val file = file()
        val store = store(file)
        store.save(anna)
        store.clear(anna)
        store.save(ben)
        store.clear(anna)
        assertEquals(ben, store.current)
        assertEquals("token-ben", file.data.first()[token])
        // Also the same user with a new token.
        store.save(session("ben", "second"))
        store.clear(ben)
        assertEquals("second", store.current?.token)
    }

    @Test fun `what was left behind is removed at the next start`() = runTest {
        val file = file()
        belongings += "anna"
        store(file)
        runCurrent()
        assertTrue(belongings.isEmpty())
        store(file).save(session("anna", "unreadable"))
        assertEquals(SessionState.SignedOut, store(file).state.value)
        assertNull(file.data.first { it[token] == null }[token])
    }

    @Test fun `a session that the server ended keeps the user and what they have, without the token, also after a restart`() = runTest {
        val file = file()
        val store = store(file)
        store.save(anna)
        belongings += "anna"
        store.expire(anna)
        assertEquals(true, store.isExpired.value)
        assertEquals(anna, store.current)
        assertNull(file.data.first { it[token] == null }[token])
        val again = store(file)
        assertEquals("anna" to "", again.current?.userId to again.current?.token)
        assertEquals(true, again.isExpired.value)
        assertEquals(listOf("anna"), belongings)
        // An answer that comes late, for one that is over already.
        store.expire(ben)
        assertEquals(anna, store.current)
    }

    @Test fun `signing in again as the same user changes nothing but the token`() = runTest {
        val file = file()
        val store = store(file)
        store.save(anna)
        belongings += "anna"
        store.expire(anna)
        val seen = mutableListOf<SessionState>()
        backgroundScope.launch { store.state.collect { seen += it } }
        runCurrent()
        val renewed = session("anna", "second")
        store.save(renewed)
        runCurrent()
        assertEquals(listOf(SessionState.SignedIn(anna), SessionState.SignedIn(renewed)), seen)
        assertEquals(false, store.isExpired.value)
        assertEquals(listOf("anna"), belongings)
        // A 401 to a request with the token before.
        store.expire(anna)
        assertEquals(false, store.isExpired.value)
        assertEquals(renewed, store(file).current)
    }

    @Test fun `somebody else who signs in then finds nothing`() = runTest {
        val file = file()
        val store = store(file)
        store.save(anna)
        belongings += "anna"
        store.expire(anna)
        val seen = mutableListOf<SessionState>()
        backgroundScope.launch { store.state.collect { seen += it } }
        runCurrent()
        file.gate = CompletableDeferred()
        val signIn = launch { store.save(ben) }
        runCurrent()
        assertEquals(SessionState.SignedOut, seen.last())
        assertEquals(emptyList<String>(), belongings)
        file.gate!!.complete(Unit)
        file.gate = null
        signIn.join()
        assertEquals(ben, store.current)
        assertEquals(false, store.isExpired.value)
        assertEquals(ben, store(file).current)
    }

    @Test fun `signing out by hand works after the server ended the session`() = runTest {
        val file = file()
        store(file).save(anna)
        val first = store(file)
        first.expire(anna)
        file.data.first { it[token] == null }
        val store = store(file)
        belongings += "anna"
        store.clear(store.current!!)
        assertEquals(SessionState.SignedOut, store.state.value)
        assertEquals(false, store.isExpired.value)
        assertEquals(emptyList<String>(), belongings)
        assertEquals(SessionState.SignedOut, store(file).state.value)
    }
}
