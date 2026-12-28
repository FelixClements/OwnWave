package io.github.felixclements.ownwave.ui.playlists

import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.auth.SessionState
import io.github.felixclements.ownwave.data.FakePlaylists
import io.github.felixclements.ownwave.playback.Song
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PersonalPlaylistsOfUserTest {
    private fun session(user: String, token: String = user) = Session("https://ownwave.example/".toHttpUrl(), token, user, user, isAdmin = false)

    private val anna = session("anna")
    private val ben = session("ben")
    private val servers = mapOf("anna" to FakePlaylists().apply { make("m1", "Anna's", "a") }, "ben" to FakePlaylists())
    private val sessions = MutableStateFlow<SessionState>(SessionState.SignedIn(anna))

    private fun TestScope.users() = PersonalPlaylistsOfUser(sessions, backgroundScope) { of, scope -> PersonalPlaylists(servers.getValue(of.userId).requests, scope) }

    private fun TestScope.withUndo(playlists: PersonalPlaylists): PlaylistMessage {
        playlists.addToPlaylist(ToAdd("B", listOf(Song("b", "B"))))
        runCurrent()
        playlists.adding.value!!.choose(playlists.all.value!!.first())
        runCurrent()
        return playlists.message.value!!
    }

    @Test fun `they outlive a page, as when the phone is turned`() = runTest {
        val users = users()
        val first = users.of(anna)
        withUndo(first)
        assertSame(first, users.of(anna))
        assertEquals("Undo", users.of(anna).message.value?.action)
    }

    @Test fun `they end when the user signs out, and are new for the same user later`() = runTest {
        val users = users()
        val first = users.of(anna)
        val undo = withUndo(first)
        sessions.value = SessionState.SignedOut
        runCurrent()
        assertNull(first.all.value)
        assertNull(first.message.value)
        first.act(undo)
        // A page that is still closing asks once more.
        users.of(anna).refresh()
        runCurrent()
        assertNull(users.of(anna).all.value)
        assertEquals(listOf("a", "b"), servers.getValue("anna").tracks("m1"))
        val again = session("anna", token = "second")
        sessions.value = SessionState.SignedIn(again)
        runCurrent()
        assertNotSame(first, users.of(again))
        assertNull(users.of(again).message.value)
    }

    @Test fun `the next user sees nothing of the one before, also when they are signed in at once`() = runTest {
        val users = users()
        val first = users.of(anna)
        withUndo(first)
        sessions.value = SessionState.SignedIn(ben) // nobody saw that Anna signed out
        val second = users.of(ben)
        runCurrent()
        assertNull(first.all.value)
        assertNull(first.message.value)
        second.refresh()
        runCurrent()
        assertEquals(emptyList<Any>(), second.all.value)
        assertNull(second.message.value)
        assertSame(second, users.of(ben))
    }
}
