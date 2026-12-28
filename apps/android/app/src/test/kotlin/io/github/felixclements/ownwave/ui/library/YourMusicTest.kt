package io.github.felixclements.ownwave.ui.library

import io.github.felixclements.ownwave.api.models.FollowedArtist
import io.github.felixclements.ownwave.api.models.SavedRelease
import io.github.felixclements.ownwave.data.ApiException
import io.github.felixclements.ownwave.data.FakeYourMusic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class YourMusicTest {
    private val server = FakeYourMusic().apply {
        listOf("r1", "r2", "r3").forEach { add(it) }
        listOf("a1", "a2").forEach { artist(it) }
    }
    private val said = mutableListOf<String>()

    private fun TestScope.music() =
        YourMusic(server.requests, CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))) { said += it.filterNot { c -> c in "\u2068\u2069" } }

    private val now = OffsetDateTime.parse("2026-12-28T10:00:00Z")
    private fun release(id: String) = SavedRelease(id, "Title $id", 2, now)
    private fun artist(id: String) = FollowedArtist(id, "Name $id", 3, now)
    private val YourMusic.saved get() = releases.now()?.map { it.id }
    private fun YourMusic.shows(id: String, was: Boolean? = null) = releases.isOn(id, was)

    /** Holds the answers to requests like [what] until the test lets them go. [arrived]: before the server does anything. */
    private fun hold(what: String, arrived: Boolean = false) = CompletableDeferred<Unit>().also { gate ->
        val wait: suspend (String) -> Unit = { if (it == what) gate.await() }
        if (arrived) server.before = wait else server.after = wait
    }

    private suspend fun YourMusic.readPage(id: String) = readRelease(id) { runCatching { server.page(id) } }

    @Test fun `a save shows on the page and in the list at once, first, and is there when the list was read again`() = runTest {
        server.saved["r1"] = 0
        val music = music()
        assertTrue(music.releases.refresh().await())
        val gate = hold("save r2", arrived = true)
        music.releases.set(release("r2"), true)
        assertTrue(music.shows("r2", false))
        assertEquals(listOf("r2", "r1"), music.saved)
        runCurrent()
        assertEquals(listOf("r2", "r1"), music.saved)
        gate.complete(Unit)
        runCurrent()
        assertTrue(music.shows("r2", false))
        assertEquals(listOf("r2", "r1"), music.saved)
        // Read again: with the date of the server.
        assertEquals("releases", server.calls.last())
        assertTrue(music.releases.now()!!.first().savedAt < now)
        music.releases.set(release("r1"), false)
        assertEquals(listOf("r2"), music.saved)
        runCurrent()
        assertEquals(listOf("save r2", "unsave r1"), server.sent)
        assertEquals(emptyList<String>(), said)
    }

    @Test fun `without a list nothing is read, and the page knows all the same`() = runTest {
        val music = music()
        assertNull(music.releases.now())
        music.releases.set(release("r2"), true)
        runCurrent()
        assertEquals(listOf("save r2"), server.calls)
        // The page may still have its answer from before.
        assertTrue(music.shows("r2", false))
        assertNull(music.releases.now())
    }

    @Test fun `a refused change goes back, with a message, and what is true is asked`() = runTest {
        val music = music()
        music.releases.refresh().await()
        server.refuse = { if (it == "save r1") ApiException("The server had a problem (HTTP 500).", 500) else null }
        music.releases.set(release("r1"), true)
        runCurrent()
        assertFalse(music.shows("r1", false))
        assertEquals(emptyList<String>(), music.saved)
        assertEquals(listOf("Could not save “Title r1”: The server had a problem (HTTP 500)."), said)
        said.clear()
        server.refuse = { if (it == "unfollow a1") ApiException("timeout") else null }
        server.followed["a1"] = 0
        music.artists.refresh().await()
        music.artists.set(artist("a1"), false)
        runCurrent()
        assertTrue(music.artists.isOn("a1", null))
        assertEquals(listOf("You still follow “Name a1”: the server cannot be reached"), said)
    }

    @Test fun `each failure is said in its own words`() = runTest {
        val music = music()
        music.artists.set(artist("gone"), true)
        music.releases.set(release("gone"), true)
        runCurrent()
        server.refuse = { ApiException("timeout") }
        music.artists.set(artist("a1"), true)
        music.releases.set(release("r1"), false)
        runCurrent()
        assertEquals(
            listOf(
                "Could not follow “Name gone”: they are not in the library any more",
                "Could not save “Title gone”: it is not in the library any more",
                "Could not follow “Name a1”: the server cannot be reached",
                "“Title r1” is still saved: the server cannot be reached",
            ),
            said,
        )
    }

    @Test fun `a change that was made while its answer got lost shows, once it was asked what is true`() = runTest {
        val music = music()
        server.lose = true
        music.releases.set(release("r1"), true)
        runCurrent()
        assertEquals(setOf("r1"), server.saved.keys)
        assertTrue(music.shows("r1", false))
        assertEquals(listOf("r1"), music.saved)
        // It worked, so nobody hears that it did not.
        assertEquals(emptyList<String>(), said)
        server.lose = true
        music.releases.set(release("r1"), false)
        runCurrent()
        assertEquals(emptyList<String>(), music.saved)
        assertEquals(emptyList<String>(), said)
    }

    @Test fun `a list that was asked for before a change does not undo it`() = runTest {
        server.saved["r1"] = 0
        val music = music()
        val gate = hold("releases")
        val read = music.releases.refresh()
        runCurrent() // The server has made the answer: r1.
        music.releases.set(release("r2"), true)
        music.releases.set(release("r1"), false)
        runCurrent()
        assertEquals(setOf("r2"), server.saved.keys)
        gate.complete(Unit)
        read.await()
        assertEquals(listOf("r2"), music.saved)
        assertFalse(music.shows("r1", true))
        assertTrue(music.shows("r2", false))
    }

    @Test fun `of two lists the one that was asked for last counts`() = runTest {
        server.saved["r1"] = 0
        val music = music()
        val gate = hold("releases")
        val first = music.releases.refresh()
        runCurrent()
        server.after = {}
        server.saved.clear() // on another device
        music.releases.refresh().await()
        gate.complete(Unit)
        assertTrue(first.await())
        assertEquals(emptyList<String>(), music.saved)
    }

    @Test fun `a page that was asked for before a change does not undo it, and one asked for later counts`() = runTest {
        val music = music()
        val gate = CompletableDeferred<Unit>()
        val page = async {
            music.readRelease("r1") { runCatching { server.page("r1") }.also { gate.await() } }
        }
        runCurrent()
        music.releases.set(release("r1"), true)
        runCurrent()
        gate.complete(Unit)
        assertEquals(false, page.await().getOrThrow().saved)
        assertTrue(music.shows("r1", false))
        server.saved.clear() // in a browser
        music.readPage("r1")
        assertFalse(music.shows("r1", true))
        server.saved["r1"] = 9
        music.releases.refresh().await()
        assertTrue(music.shows("r1", false))
    }

    @Test fun `a list that cannot be read keeps what was there`() = runTest {
        server.saved["r1"] = 0
        val music = music()
        server.refuse = { ApiException("timeout") }
        assertFalse(music.releases.refresh().await())
        assertNull(music.saved)
        server.refuse = { null }
        assertTrue(music.releases.refresh().await())
        server.refuse = { ApiException("timeout") }
        assertFalse(music.releases.refresh().await())
        assertEquals(listOf("r1"), music.saved)
    }

    @Test fun `who watches a list hears of each change of it`() = runTest {
        val music = music()
        val seen = mutableListOf<List<String>?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { music.releases.all.collect { l -> l?.map { it.id }.let { if (seen.lastOrNull() != it || seen.isEmpty()) seen += it } } }
        music.releases.refresh().await()
        music.releases.set(release("r1"), true)
        runCurrent()
        music.releases.set(release("r1"), false)
        runCurrent()
        assertEquals(listOf(null, emptyList(), listOf("r1"), emptyList()), seen)
    }

    @Test fun `nothing is sent, shown or said once the user has gone`() = runTest {
        server.saved["r1"] = 0
        val music = music()
        music.releases.refresh().await()
        music.readPage("r1")
        val gate = hold("save r2", arrived = true)
        music.releases.set(release("r2"), true)
        runCurrent()
        music.releases.set(release("r2"), false)
        music.end()
        gate.complete(Unit)
        runCurrent()
        music.releases.set(release("r3"), true)
        music.releases.refresh()
        runCurrent()
        assertEquals(listOf("save r2"), server.sent)
        assertNull(music.saved)
        assertFalse(music.shows("r1", null))
        assertEquals(emptyList<String>(), said)
    }

    // A release that a scan made again

    @Test fun `a save on an open page with the old id goes to the new one, and the page hears that it is wrong`() = runTest {
        val music = music()
        music.releases.refresh().await()
        music.readPage("r1")
        val wrong = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { music.releases.outdated.collect { wrong += it } }
        server.move("r1", "r9")
        music.releases.set(release("r1"), true)
        runCurrent()
        assertEquals(setOf("r9"), server.saved.keys)
        assertEquals(listOf("save r1", "save r9"), server.sent)
        assertEquals(listOf("r1"), wrong)
        assertEquals(listOf("r9"), music.saved)
        // Until the page has moved on, its button says what is true.
        assertTrue(music.shows("r1", false))
        assertTrue(music.shows("r9", null))
        assertEquals("r9", music.movedRelease("r1").getOrThrow())
        assertEquals(emptyList<String>(), said)
    }

    @Test fun `off with the old id is off for the new one`() = runTest {
        server.saved["r1"] = 0
        val music = music()
        music.releases.refresh().await()
        server.move("r1", "r9")
        music.releases.set(release("r1"), false)
        assertEquals(emptyList<String>(), music.saved)
        runCurrent()
        assertFalse(music.shows("r1", true))
        assertTrue(server.saved.isEmpty())
        assertEquals(emptyList<String>(), music.saved)
    }

    @Test fun `a release is found by its songs, on the page of an artist, where most of them are`() = runTest {
        val music = music()
        music.readPage("r1")
        server.library.remove("r1")
        server.add("x", songs = listOf("r1-1"))
        server.add("y", songs = listOf("r1-1", "r1-2", "other"))
        assertEquals("y", music.movedRelease("r1").getOrThrow())
        // It is asked once.
        val calls = server.calls.size
        assertEquals("y", music.movedRelease("r1").getOrThrow())
        assertEquals(calls, server.calls.size)
    }

    @Test fun `a page that Android ended with the app still knows its songs`() = runTest {
        server.move("r1", "r9")
        val music = music()
        assertNull(music.movedRelease("r1").getOrThrow())
        assertEquals("r9", music.movedRelease("r1", ReleaseTrace("oxia", listOf("r1-1", "r1-2"))).getOrThrow())
    }

    @Test fun `a release of a list that was never opened is found by the date of its save`() = runTest {
        server.saved["r1"] = 1
        server.saved["r2"] = 2
        val music = music()
        music.releases.refresh().await()
        server.move("r1", "r9", "Another title")
        assertEquals("r9", music.movedRelease("r1").getOrThrow())
        // The list has it as well by now.
        assertEquals(listOf("r2", "r9"), music.saved)
    }

    @Test fun `a list with the old id is read again once the release was found`() = runTest {
        server.saved["r1"] = 0
        val music = music()
        music.releases.refresh().await()
        server.move("r1", "r9")
        // A card of the list was played: only the service sees that the release has moved.
        assertEquals("r9", music.movedRelease("r1", ReleaseTrace("oxia", listOf("r1-1"))).getOrThrow())
        runCurrent()
        assertEquals(listOf("r9"), music.saved)
        assertEquals(2, server.calls.count { it == "releases" })
    }

    @Test fun `a release that is gone is not found, and one that nobody could ask about is something else`() = runTest {
        server.saved["r1"] = 1
        val music = music()
        music.releases.refresh().await()
        music.readPage("r1")
        server.refuse = { ApiException("timeout") }
        assertTrue(music.movedRelease("r1").isFailure)
        server.refuse = { null }
        server.library.clear()
        assertNull(music.movedRelease("r1").getOrThrow())
        assertNull(music.movedRelease("never seen").getOrThrow())
    }
}
