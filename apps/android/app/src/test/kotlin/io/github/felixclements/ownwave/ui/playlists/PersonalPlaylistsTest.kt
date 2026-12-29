package io.github.felixclements.ownwave.ui.playlists

import io.github.felixclements.ownwave.data.ApiException
import io.github.felixclements.ownwave.data.ChangeError
import io.github.felixclements.ownwave.data.FakePlaylists
import io.github.felixclements.ownwave.data.Place
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.ui.playlists.AddingToPlaylist.Step
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the user is asked and told about their playlists (apps/web/src/pages/personal-playlist.test.tsx). */
@OptIn(ExperimentalCoroutinesApi::class)
class PersonalPlaylistsTest {
    private val server = FakePlaylists()

    private fun TestScope.user() = PersonalPlaylists(server.requests, CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()))

    private fun song(id: String) = Song(id, "Title $id", "Oxia", durationMs = 321_000)
    private fun one(id: String) = ToAdd("Title $id", listOf(song(id)))
    private val release = ToAdd("First", listOf("r0", "r1", "r2", "r3").map(::song))

    /** Without the marks that keep a name in its own direction. */
    private fun String?.plain() = this?.replace("\u2068", "")?.replace("\u2069", "")
    private val PersonalPlaylists.says get() = message.value?.text.plain()
    private val PersonalPlaylists.offers get() = message.value?.action
    private val PersonalPlaylists.names get() = all.value?.map { it.name }

    private fun TestScope.press(user: PersonalPlaylists) {
        user.act(user.message.value!!)
        runCurrent()
    }

    private fun TestScope.ask(user: PersonalPlaylists, what: ToAdd): AddingToPlaylist {
        user.addToPlaylist(what)
        runCurrent()
        return user.adding.value!!
    }

    private fun TestScope.add(user: PersonalPlaylists, what: ToAdd, name: String): AddingToPlaylist = ask(user, what).also { dialog ->
        dialog.choose(user.all.value!!.first { it.name == name })
        runCurrent()
    }

    private fun PersonalPlaylists.step() = adding.value?.let { it.state.value.step(all.value) }

    private fun TestScope.opened(user: PersonalPlaylists, id: String) = user.changesOf(id).also {
        it.open()
        runCurrent()
    }

    // Adding

    @Test fun `the downloads hear of each change, with its new version`() = runTest {
        val heard = mutableListOf<Pair<String, String?>>()
        val user = PersonalPlaylists(server.requests, CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())) { id, now -> heard += id to now?.version }
        ask(user, one("t1")).make("Night")
        runCurrent()
        assertEquals(listOf("n1"), heard.map { it.first }.distinct())
        assertEquals(user.all.value!!.single().version, heard.last().second)
        val before = heard.size
        add(user, one("t2"), "Night")
        assertTrue(heard.size > before)
        assertEquals(user.all.value!!.single().version, heard.last().second)
    }

    @Test fun `without a playlist it asks for a name, makes one and adds in one go`() = runTest {
        val user = user()
        val dialog = ask(user, one("t1"))
        assertEquals(Step.NAME, user.step())
        dialog.make("Night")
        runCurrent()
        assertNull(user.adding.value)
        assertEquals("Added to “Night”", user.says)
        assertEquals("Undo", user.offers)
        assertEquals(listOf("Night"), user.names)
        assertEquals(1, user.all.value!!.single().songCount)
        assertEquals(listOf("t1"), server.tracks("n1"))
    }

    @Test fun `the playlists are offered last used first, and nothing is asked about each`() = runTest {
        server.make("m1", "Old", "a")
        server.make("m2", "New", "b")
        server.make("m3", "Middle")
        val user = user()
        ask(user, one("t1"))
        assertEquals(Step.CHOOSE, user.step())
        assertEquals(listOf("Middle", "New", "Old"), user.names)
        assertEquals(listOf("list"), server.calls.map { it.kind })
        user.adding.value!!.close()
        add(user, one("t1"), "Old")
        assertEquals("Added to “Old”", user.says)
        assertEquals(listOf("Old", "Middle", "New"), user.names)
    }

    @Test fun `what was read before does not show until it is read again`() = runTest {
        server.make("m1", "Mix")
        val user = user()
        user.refresh()
        runCurrent()
        server.before = { CompletableDeferred<Unit>().await() }
        val dialog = ask(user, one("t1"))
        assertFalse(dialog.state.value.ready)
        assertEquals(Step.CHOOSE, user.step())
    }

    @Test fun `it says that the playlists could not be read, and still makes a new one`() = runTest {
        val user = user()
        server.before = { change -> if (!change) throw ApiException("no answer") }
        val dialog = ask(user, one("t1"))
        assertEquals("Could not load your playlists", dialog.state.value.error)
        assertEquals(Step.CHOOSE, user.step())
        dialog.name(true)
        assertEquals(Step.NAME, user.step())
        dialog.make("Night")
        runCurrent()
        assertEquals("Added to “Night”", user.says)
    }

    @Test fun `a filter finds playlists without accents and in other scripts`() = runTest {
        listOf("Crème Brûlée", "Mix 1", "مزيج الليل", "!!!").forEachIndexed { i, name -> server.make("m$i", name) }
        val user = user()
        user.refresh()
        runCurrent()
        fun found(text: String) = user.all.value!!.named(text).map { it.name }
        assertEquals(listOf("Crème Brûlée"), found("creme"))
        assertEquals(listOf("مزيج الليل"), found("الليل"))
        assertEquals(listOf("!!!"), found("!"))
        assertEquals(emptyList<String>(), found("Road trip"))
        assertEquals(4, found(" ").size)
    }

    @Test fun `it asks before it adds a song again`() = runTest {
        server.make("m1", "Mix", "t1")
        val user = user()
        val dialog = add(user, one("t1"), "Mix")
        assertEquals(Step.ASK, user.step())
        assertEquals("“Title t1” is on “Mix” already.", dialog.question.plain())
        assertNull(user.says)
        dialog.close()
        assertEquals(listOf("t1"), server.tracks("m1"))
        add(user, one("t1"), "Mix").addAgain()
        runCurrent()
        assertNull(user.adding.value)
        assertEquals("Added to “Mix”", user.says)
        assertEquals(listOf("t1", "t1"), server.tracks("m1"))
        press(user)
        assertEquals("Removed from “Mix” again", user.says)
        assertEquals(listOf("e1"), server.entries("m1")) // and not the one from before
    }

    @Test fun `it says how many songs of a release were added and how many were not`() = runTest {
        server.make("m1", "Mix", "r1", "r3")
        val user = user()
        add(user, release, "Mix")
        assertEquals("Added 2 songs to “Mix”. 2 were on it already", user.says)
        assertEquals(listOf("r1", "r3", "r0", "r2"), server.tracks("m1"))
        press(user)
        assertEquals("Removed 2 songs from “Mix” again", user.says)
        assertEquals(listOf("r1", "r3"), server.tracks("m1"))
        add(user, release, "Mix")
        val dialog = add(user, release, "Mix")
        assertEquals("All 4 songs of “First” are on “Mix” already.", dialog.question.plain())
    }

    @Test fun `it says what is not in the library any more`() = runTest {
        server.make("m1", "Mix")
        val user = user()
        val dialog = add(user, one("gone1"), "Mix")
        assertEquals("Not added: the song is not in the library any more", dialog.state.value.error)
        dialog.close()
        add(user, ToAdd("First", listOf(song("r0"), song("gone1"))), "Mix")
        assertEquals("Added 1 song to “Mix”. 1 was not in the library any more", user.says)
    }

    @Test fun `it says that the rest of a long addition was refused, and takes back what was added`() = runTest {
        server.make("m1", "Mix")
        val user = user()
        var changes = 0
        server.before = { change -> if (change && ++changes == 2) server.refuse = 503 }
        add(user, ToAdd("Long", List(1500) { song("t$it") }), "Mix")
        assertEquals("Added 1,000 songs to “Mix”. The rest was not added: the library is being scanned; try again in a minute", user.says)
        press(user)
        assertEquals(emptyList<String>(), server.tracks("m1"))
    }

    @Test fun `a new playlist stays when adding to it fails, and is there for the next try`() = runTest {
        val user = user()
        val dialog = ask(user, one("t1"))
        var changes = 0
        server.before = { change -> if (change && ++changes == 2) server.refuse = 503 }
        dialog.make("Night")
        runCurrent()
        assertEquals("“Night” was made, but nothing was added: the library is being scanned; try again in a minute", dialog.state.value.error.plain())
        assertEquals(Step.CHOOSE, user.step())
        dialog.choose(user.all.value!!.single())
        runCurrent()
        assertEquals("Added to “Night”", user.says)
        assertEquals(listOf("Night"), server.names())
        assertEquals(listOf("t1"), server.tracks("n1"))
    }

    @Test fun `the server's words show when it refuses a name, and the same name is taken twice`() = runTest {
        server.make("m1", "Mix")
        val user = user()
        val dialog = ask(user, one("t1"))
        dialog.name(true)
        dialog.make("x".repeat(101))
        runCurrent()
        assertEquals("name must be 1 to 100 characters", dialog.state.value.error)
        assertEquals(Step.NAME, user.step())
        assertNull(dialog.state.value.busy)
        dialog.make("Mix")
        runCurrent()
        assertEquals(listOf("Mix", "Mix"), server.names())
    }

    @Test fun `it says what came of it when the window was closed before the answer`() = runTest {
        server.make("m1", "Mix", "t1")
        val user = user()
        fun closedEarly(what: ToAdd) {
            val answer = CompletableDeferred<Unit>()
            server.before = { change -> if (change) answer.await() }
            add(user, what, "Mix").close()
            server.before = {}
            answer.complete(Unit)
            runCurrent()
            assertNull(user.adding.value)
        }
        closedEarly(one("t1"))
        assertEquals("Not added: “Title t1” is on “Mix” already", user.says)
        closedEarly(one("t2"))
        assertEquals("Added to “Mix”", user.says)
        server.refuse = 503
        closedEarly(one("t3"))
        assertEquals("Not added: the library is being scanned; try again in a minute", user.says)
    }

    @Test fun `an answer that comes late leaves a window that was opened since alone`() = runTest {
        server.make("m1", "Mix")
        val user = user()
        val answer = CompletableDeferred<Unit>()
        server.before = { change -> if (change) answer.await() }
        add(user, one("t1"), "Mix").close()
        val next = ask(user, one("t2"))
        answer.complete(Unit)
        runCurrent()
        assertSame(next, user.adding.value)
        assertEquals("Added to “Mix”", user.says)
    }

    @Test fun `a second press while the server is asked does nothing`() = runTest {
        server.make("m1", "Mix")
        val user = user()
        val dialog = ask(user, one("t1"))
        repeat(2) { dialog.choose(user.all.value!!.single()) }
        runCurrent()
        assertEquals(listOf("add"), server.sent.map { it.kind }.filter { it == "add" })
    }

    // Undo

    @Test fun `undo takes back an addition once`() = runTest {
        server.make("m1", "Mix", "a")
        val user = user()
        add(user, one("t1"), "Mix")
        val message = user.message.value!!
        user.act(message)
        user.act(message)
        runCurrent()
        assertEquals("Removed from “Mix” again", user.says)
        assertNull(user.offers)
        assertEquals(listOf("a"), server.tracks("m1"))
        assertEquals(1, server.calls.count { it.kind == "remove" })
    }

    @Test fun `undo puts one of two entries with the same song back in its old place`() = runTest {
        server.make("m1", "Mix", "a", "b", "a", "c")
        val user = user()
        val list = opened(user, "m1")
        user.remove("m1", list.view.value.songs[2])
        runCurrent()
        assertEquals("Removed “Title a” from “Mix”", user.says)
        assertEquals(listOf("a", "b", "c"), server.tracks("m1"))
        press(user)
        assertEquals("“Title a” is on “Mix” again", user.says)
        assertEquals(listOf("a", "b", "a", "c"), server.tracks("m1"))
        assertEquals(server.entries("m1"), list.view.value.songs.map { it.row })
    }

    @Test fun `undo can be tried again when it fails, and says so`() = runTest {
        server.make("m1", "Mix", "a", "b", "c")
        val user = user()
        val list = opened(user, "m1")
        user.remove("m1", list.view.value.songs[0])
        runCurrent()
        server.refuse = 503
        press(user)
        assertEquals("Not undone: the library is being scanned; try again in a minute", user.says)
        assertEquals(listOf("b", "c"), list.view.value.songs.map { it.id })
        assertEquals("Try again", user.offers)
        press(user)
        assertEquals("“Title a” is on “Mix” again", user.says)
        assertEquals(listOf("a", "b", "c"), server.tracks("m1"))
    }

    @Test fun `undo says that the playlist is gone, and does not offer to try that again`() = runTest {
        server.make("m1", "Mix")
        val user = user()
        add(user, one("t1"), "Mix")
        server.drop("m1")
        press(user)
        assertEquals("Not undone: this playlist no longer exists", user.says)
        assertNull(user.offers)
    }

    @Test fun `undo whose answer is lost is not offered again, because the song could be there twice`() = runTest {
        server.make("m1", "Mix", "a", "b")
        val user = user()
        val list = opened(user, "m1")
        user.remove("m1", list.view.value.songs[0])
        runCurrent()
        server.lose = true
        press(user)
        assertEquals("Not undone: the server gave no answer. The playlist shows what is on it now", user.says)
        assertNull(user.offers)
        assertEquals(listOf("a", "b"), list.view.value.songs.map { it.id })
    }

    // The rest

    @Test fun `what another device removed first is not said to be removed`() = runTest {
        server.make("m1", "Mix", "a", "b")
        val user = user()
        val list = opened(user, "m1")
        val song = list.view.value.songs[0]
        server.edit("m1") { it.drop(1) }
        user.remove("m1", song)
        runCurrent()
        assertNull(user.says)
        assertEquals(listOf("b"), list.view.value.songs.map { it.id })
    }

    @Test fun `a refused move, removal and name are said`() = runTest {
        server.make("m1", "Mix", "a", "b")
        val user = user()
        val list = opened(user, "m1")
        val (a, b) = list.view.value.songs
        server.refuse = 503
        user.move("m1", a, Place(after = b.row))
        runCurrent()
        assertEquals("Not moved: the library is being scanned; try again in a minute", user.says)
        server.refuse = 503
        user.remove("m1", a)
        runCurrent()
        assertEquals("Not removed: the library is being scanned; try again in a minute", user.says)
        val name = user.rename("m1", "x".repeat(101))
        user.sayIfRefused("Not renamed", name) // its window was closed
        runCurrent()
        assertEquals("Not renamed: name must be 1 to 100 characters", user.says)
        assertEquals(listOf("a", "b"), list.view.value.songs.map { it.id })
    }

    @Test fun `the list of playlists follows each change, and says when a name changes`() = runTest {
        server.make("m1", "Mix", "a")
        server.make("m2", "Other")
        val user = user()
        var renamed = 0
        backgroundScope.launch { user.renamed.collect { renamed++ } }
        user.refresh()
        runCurrent()
        assertEquals(listOf("Other", "Mix"), user.names)
        val versions = user.all.value!!.map { it.version }
        add(user, one("b"), "Mix")
        assertEquals(listOf("Mix", "Other"), user.names)
        assertEquals(2, user.all.value!!.first().songCount)
        assertTrue(versions != user.all.value!!.map { it.version })
        assertEquals(0, renamed)
        user.rename("m2", "Night").await()
        runCurrent()
        assertEquals(listOf("Mix", "Night"), user.names)
        assertEquals(1, renamed)
        user.delete("m1").await()
        runCurrent()
        assertEquals(listOf("Night"), user.names)
        assertEquals("Deleted “Mix”", user.says)
        assertEquals(2, renamed)
        user.create("New").await()
        runCurrent()
        assertEquals(listOf("New", "Night"), user.names)
        assertEquals(3, renamed)
    }

    @Test fun `a list that comes late does not put back what an answer has changed since`() = runTest {
        server.make("m1", "Mix")
        val user = user()
        user.refresh()
        runCurrent()
        // The server has read its list, but the answer takes its time.
        val slow = CompletableDeferred<Unit>()
        server.after = { slow.await() }
        user.refresh()
        runCurrent()
        server.after = {}
        user.rename("m1", "Night").await()
        slow.complete(Unit)
        runCurrent()
        assertEquals(listOf("Night"), user.names)
    }

    @Test fun `nothing is left and nothing is said once the user is gone`() = runTest {
        server.make("m1", "Mix", "a")
        server.make("m2", "Other", "a", "b")
        val user = user()
        val list = opened(user, "m2")
        add(user, one("t1"), "Mix")
        val undo = user.message.value!!
        ask(user, one("t2"))
        val answer = CompletableDeferred<Unit>()
        server.before = { answer.await() }
        user.remove("m2", list.view.value.songs[0])
        runCurrent()
        user.end()
        answer.complete(Unit)
        user.act(undo)
        user.refresh()
        user.addToPlaylist(one("t3"))
        runCurrent()
        assertNull(user.message.value)
        assertNull(user.adding.value)
        assertNull(user.all.value)
        assertNull(list.view.value.playlist)
        assertEquals(emptyList<Song>(), list.view.value.songs)
        assertEquals(listOf("a", "t1"), server.tracks("m1")) // the undo of the user before did nothing
    }

    @Test fun `making a playlist without a network says so`() = runTest {
        val user = user()
        server.before = { throw ApiException("Unable to resolve host") }
        val e = runCatching { user.create("Night").await() }.exceptionOrNull() as ChangeError
        assertEquals("the server cannot be reached", e.message)
    }
}
