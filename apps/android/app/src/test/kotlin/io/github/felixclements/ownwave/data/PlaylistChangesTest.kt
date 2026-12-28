package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.PersonalPlaylist
import io.github.felixclements.ownwave.data.FakePlaylists.Entry
import io.github.felixclements.ownwave.playback.Song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cases of apps/web/src/lib/playlist-changes.test.ts. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistChangesTest {
    private val server = FakePlaylists()
    private val told = mutableListOf<PersonalPlaylist?>()

    private fun many(n: Int) = List(n) { "t$it" }
    private fun song(id: String) = Song(id, "Title $id", "Oxia", durationMs = 321_000)
    private fun songs(ids: List<String>) = ids.map(::song)

    private fun TestScope.changesOf(id: String = "m1") = PlaylistChanges(server.requestsOf(id), backgroundScope) { told += it }

    private fun TestScope.opened(id: String = "m1") = changesOf(id).also {
        it.open()
        runCurrent()
        assertTrue(it.shows.gone || it.shows.playlist != null)
    }

    private val PlaylistChanges.shows get() = view.value
    private val PlaylistChanges.shown get() = shows.songs.map { it.id }
    private val PlaylistChanges.keys get() = shows.songs.map { it.row }

    /** Every order that shows from here on, without repeats after each other. */
    private fun TestScope.ordersOf(list: PlaylistChanges): List<String> {
        val orders = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            list.view.collect { v -> v.songs.joinToString("") { it.id }.let { if (orders.lastOrNull() != it) orders += it } }
        }
        orders.clear()
        return orders
    }

    /** Holds back answers until the test lets them go, one by one. */
    private inner class Held(private val scope: TestScope) {
        val waiting = ArrayDeque<CompletableDeferred<Unit>>()

        init {
            server.before = { change -> if (change) CompletableDeferred<Unit>().also { waiting += it }.await() }
        }

        fun let() {
            scope.runCurrent()
            waiting.removeFirst().complete(Unit)
            scope.runCurrent()
        }

        fun stop() {
            server.before = {}
            waiting.forEach { it.complete(Unit) }
            waiting.clear()
        }
    }

    private suspend fun failure(change: Deferred<*>): ChangeError {
        val e = runCatching { change.await() }.exceptionOrNull()
        assertTrue("$e", e is ChangeError)
        return e as ChangeError
    }

    /** Runs [other] once, just before the server makes the change with this number. */
    private fun justBefore(n: Int, other: () -> Unit) {
        var count = 0
        server.before = { change -> if (change && ++count == n) other() }
    }

    private fun inFront() = server.edit("m1") { listOf(Entry("other", "x")) + it }

    private fun TestScope.assertUpToDate(list: PlaylistChanges) {
        runCurrent()
        assertEquals(server.entries("m1"), list.keys)
        assertEquals(server.tracks("m1"), list.shown)
        assertEquals(server.entries("m1").size, list.shows.playlist?.songCount)
    }

    // Moves

    @Test fun `moves show at once, wait for each other, and end in the order the server has`() = runTest {
        server.make("m1", "Mix", "a", "b", "c", "d")
        val list = opened()
        val answers = Held(this)
        val orders = ordersOf(list)
        val first = list.move("e1", Place(after = "e3"))
        assertEquals(listOf("b", "c", "a", "d"), list.shown)
        val second = list.move("e4", Place(first = true))
        val third = list.move("e2", Place(after = "e1"))
        assertEquals(listOf("d", "c", "a", "b"), list.shown)
        runCurrent()
        assertEquals(1, server.sent.size)
        answers.let()
        answers.let()
        assertEquals(listOf("d", "c", "a", "b"), list.shown)
        answers.let()
        awaitAll(first, second, third)
        assertEquals(listOf("d", "c", "a", "b"), server.tracks("m1"))
        assertUpToDate(list)
        // Never a step back on the way.
        assertEquals(listOf("bcad", "dbca", "dcab"), orders)
    }

    @Test fun `moves of one entry that wait are sent as one`() = runTest {
        server.make("m1", "Mix", "a", "b", "c", "d", "e")
        val list = opened()
        val answers = Held(this)
        val moves = mutableListOf(list.move("e1", Place(after = "e2")))
        runCurrent()
        assertEquals(1, server.sent.size)
        for (after in listOf("e3", "e4", "e5")) moves += list.move("e1", Place(after = after))
        answers.stop()
        moves.awaitAll()
        assertEquals(listOf(Place(after = "e2"), Place(after = "e5")), server.sent.map { it.place })
        assertEquals(listOf("b", "c", "d", "e", "a"), server.tracks("m1"))
        assertUpToDate(list)
    }

    @Test fun `moves during an addition do not jump back, and the new song stays`() = runTest {
        server.make("m1", "Mix", "a", "b", "c")
        val list = opened()
        val answers = Held(this)
        val added = list.add(songs(listOf("x")))
        val moved = list.move("e1", Place(after = "e3"))
        assertEquals(listOf("b", "c", "a"), list.shown)
        answers.let()
        assertEquals(listOf("b", "c", "a", "x"), list.shown)
        answers.let()
        added.await()
        moved.await()
        assertEquals(listOf("b", "c", "a", "x"), server.tracks("m1"))
        assertUpToDate(list)
    }

    private fun impossible(gone: String) = runTest {
        server.make("m1", "Mix", "a", "b", "c", "d")
        val list = opened()
        val answers = Held(this)
        val moved = list.move("e1", Place(after = "e3"))
        val next = list.move("e4", Place(first = true))
        runCurrent()
        assertEquals(1, answers.waiting.size)
        server.edit("m1") { l -> l.filter { it.id != gone } }
        answers.stop()
        assertFalse(failure(moved).again)
        next.await() // still means something
        assertUpToDate(list)
        assertEquals("d", list.shown.first())
    }

    @Test fun `a move of an entry that another device removed (404) reads the playlist again`() = impossible("e1")

    @Test fun `a move behind an entry that another device removed (409) reads the playlist again`() = impossible("e3")

    @Test fun `moves that a scan refuses (503) go back, with those that wait, and can be tried again`() = runTest {
        server.make("m1", "Mix", "a", "b", "c")
        val list = opened()
        server.refuse = 503
        val refused = listOf(list.move("e1", Place(after = "e3")), list.move("e2", Place(after = "e1")))
        assertEquals(listOf("c", "a", "b"), list.shown)
        val errors = refused.map { failure(it) }
        assertEquals(listOf(true, true), errors.map { it.again })
        assertEquals("the library is being scanned; try again in a minute", errors.first().message)
        assertEquals(1, server.sent.size)
        assertEquals(listOf("a", "b", "c"), list.shown)
        assertEquals(listOf("a", "b", "c"), server.tracks("m1"))
        list.move("e1", Place(after = "e3")).await()
        assertEquals(listOf("b", "c", "a"), list.shown)
    }

    @Test fun `a move whose answer is lost shows what the server has`() = runTest {
        server.make("m1", "Mix", "a", "b", "c")
        val list = opened()
        server.lose = true
        assertFalse(failure(list.move("e1", Place(after = "e3"))).again)
        assertEquals(listOf("b", "c", "a"), list.shown)
        assertEquals(listOf("b", "c", "a"), server.tracks("m1"))
        server.refuse = 500 // and here it did nothing
        assertTrue(failure(list.move("e1", Place(first = true))).again)
        assertEquals(listOf("b", "c", "a"), list.shown)
    }

    @Test fun `moves are made on top of what another device did since`() = runTest {
        server.make("m1", "Mix", "a", "b", "c")
        val list = opened()
        server.edit("m1") { (a, b, c) -> listOf(c, a, Entry("other", "x"), b) }
        list.move("e1", Place(after = "e2")).await()
        assertEquals(listOf("c", "x", "b", "a"), server.tracks("m1"))
        assertUpToDate(list)
    }

    // Removing and adding

    @Test fun `removing takes the entry and not the song, and counts at once`() = runTest {
        server.make("m1", "Mix", "a", "b", "a")
        val list = opened()
        val removed = list.remove(listOf("e3"))
        assertEquals(listOf("a", "b"), list.shown)
        assertEquals(2, list.shows.playlist?.songCount)
        assertEquals(642.0, list.shows.playlist!!.durationSeconds, 0.0)
        assertEquals(listOf(Run(listOf("a"), Place(after = "e2"))), removed.await())
        assertEquals(listOf("e1", "e2"), server.entries("m1"))
    }

    @Test fun `songs are put back in their place at once, as entries that can be moved behind`() = runTest {
        server.make("m1", "Mix", "a", "b", "c", "d")
        val list = opened()
        val run = list.remove(listOf("e2")).await().single()
        val answers = Held(this)
        val back = list.add(songs(run.trackIds), run.place, again = true)
        assertEquals(listOf("a", "b", "c", "d"), list.shown)
        assertEquals(listOf(false, true, false, false), list.shows.songs.map { it.isPending })
        val moved = list.move("e4", Place(after = list.keys[1]))
        assertEquals(listOf("a", "b", "d", "c"), list.shown)
        answers.stop()
        back.await()
        moved.await()
        assertEquals(listOf("a", "b", "d", "c"), server.tracks("m1"))
        assertUpToDate(list)
        assertFalse(list.shows.songs.any { it.isPending })
    }

    @Test fun `a song that was shown early is taken out again when it is refused`() = runTest {
        server.make("m1", "Mix", "a", "b")
        val list = opened()
        server.refuse = 503
        val back = list.add(songs(listOf("x")), Place(first = true), again = true)
        assertEquals(listOf("x", "a", "b"), list.shown)
        failure(back)
        assertEquals(listOf("a", "b"), list.shown)
        assertEquals(2, list.shows.playlist?.songCount)
    }

    @Test fun `adding says what was added, was there and is missing`() = runTest {
        server.make("m1", "Mix", "a")
        val answer = changesOf().add(songs(listOf("a", "b", "gone1", "b"))).await()
        assertEquals(listOf("e2"), answer.added)
        assertEquals(listOf("a", "b"), answer.alreadyThere)
        assertEquals(listOf("gone1"), answer.missing)
        assertNull(answer.stopped)
        assertEquals(emptyList<String>(), server.reads) // nobody looks at this playlist
    }

    @Test fun `more than 1000 songs are sent in parts, in order`() = runTest {
        server.make("m1", "Mix", "a", "z")
        val list = opened()
        val answer = list.add(songs(many(2300)), Place(after = "e1"), again = true).await()
        assertEquals(listOf(1000, 1000, 300), server.sent.map { it.ids.size })
        assertEquals(listOf("a") + many(2300) + "z", server.tracks("m1"))
        assertUpToDate(list)
        list.remove(answer.added).await()
        assertEquals(listOf("a", "z"), server.tracks("m1"))
        assertUpToDate(list)
    }

    @Test fun `what was added stays when a later part is refused`() = runTest {
        server.make("m1", "Mix")
        justBefore(2) { server.refuse = 503 }
        val answer = changesOf().add(songs(many(1500))).await()
        assertEquals(1000, answer.added.size)
        assertEquals(true, answer.stopped?.again)
    }

    @Test fun `each answer tells what the list of playlists needs to know`() = runTest {
        server.make("m1", "Mix", "a")
        changesOf().add(songs(listOf("b"))).await()
        assertEquals(listOf(Triple("m1", 2, "1-2")), told.map { Triple(it?.id, it?.songCount, it?.version) })
    }

    // What another device does between the check and the answer

    private fun showsAfterAMove(other: () -> Unit) = runTest {
        server.make("m1", "Mix", "a", "b", "c", "d")
        val list = opened()
        justBefore(1, other)
        list.move("e1", Place(after = "e4")).await()
        assertUpToDate(list)
        assertEquals("a", server.tracks("m1").last())
    }

    @Test fun `a song in front that came in between shows after a move`() = showsAfterAMove(::inFront)

    @Test fun `another order that came in between shows after a move`() =
        showsAfterAMove { server.edit("m1") { listOf(it[2], it[0], it[1], it[3]) } }

    @Test fun `a file that was deleted in between shows after a move`() = showsAfterAMove { server.forget("c") }

    @Test fun `what came in between shows after an addition, a removal and a new name`() = runTest {
        server.make("m1", "Mix", "a", "b", "c")
        val list = opened()
        for (change in listOf({ list.add(songs(listOf("y"))) }, { list.remove(listOf("e2")) }, { list.rename("Other") })) {
            justBefore(1) { server.edit("m1") { it.drop(1) + it.first() } }
            change().await()
            assertUpToDate(list)
        }
    }

    @Test fun `what came in between is read before the next of three moves is sent`() {
        for (n in 1..3) runTest {
            server.make("m1", "Mix", "a", "b", "c", "d", "e")
            server.calls.clear()
            val ids = server.entries("m1")
            val list = opened()
            val orders = ordersOf(list)
            justBefore(n, ::inFront)
            awaitAll(
                list.move(ids[0], Place(after = ids[1])),
                list.move(ids[3], Place(first = true)),
                list.move(ids[2], Place(after = ids[4])),
            )
            assertUpToDate(list)
            // The third move is the last of all: the other song is in front of "d" only when it came after it.
            assertEquals(if (n == 3) listOf("x", "d", "b", "a", "e", "c") else listOf("d", "x", "b", "a", "e", "c"), server.tracks("m1"))
            // What the user did stays in place while that is read.
            assertEquals(listOf("bacde", "dbace", "dbaec"), orders.map { it.replace("x", "") }.distinct())
            val nth = server.calls.withIndex().filter { it.value.kind == "move" }[n - 1].index
            assertEquals("0,200", server.calls[nth + 1].text)
        }
    }

    @Test fun `what came in between is read once, and not at all when there was nothing`() = runTest {
        server.make("m1", "Mix", "a", "b", "c")
        val list = opened()
        awaitAll(
            list.move("e1", Place(after = "e2")), list.add(songs(listOf("y", "a"))), list.remove(listOf("e2")), list.add(songs(listOf("y"))),
            list.remove(listOf("e2")), list.rename("Other"), list.add(songs(many(1500))),
        )
        assertEquals(listOf("0,200", "0,1"), server.reads)
        justBefore(1, ::inFront)
        list.move("e3", Place(first = true)).await()
        assertUpToDate(list)
        assertEquals(listOf("0,1", "0,200"), server.reads.subList(2, 4))
        assertEquals(4, server.reads.count { it.startsWith("0,") })
    }

    @Test fun `what came between two parts of an addition of more than 1000 songs shows`() = runTest {
        server.make("m1", "Mix", "a", "z")
        val list = opened()
        justBefore(2, ::inFront)
        list.add(songs(many(1500))).await()
        assertUpToDate(list)
        assertEquals("x", list.shown.first())
    }

    @Test fun `what came in between shows after an undo, which puts the song back at once`() = runTest {
        server.make("m1", "Mix", "a", "b", "c")
        val list = opened()
        val run = list.remove(listOf("e2")).await().single()
        val orders = ordersOf(list)
        justBefore(1, ::inFront)
        list.add(songs(listOf("b")), run.place, again = true).await()
        assertUpToDate(list)
        assertEquals(listOf("x", "a", "b", "c"), list.shown)
        assertEquals(listOf("abc", "xabc"), orders)
    }

    @Test fun `what came in between never makes a page bring a song twice`() = runTest {
        server.make("m1", "Mix", *many(450).toTypedArray())
        val list = opened()
        justBefore(1, ::inFront)
        list.move("e1", Place(after = "e3")).await()
        list.loadMore()
        runCurrent()
        assertTrue(list.shown.size >= 400)
        assertEquals(server.tracks("m1").take(list.shown.size), list.shown)
    }

    @Test fun `what came in between is found out later when it cannot be read now`() = runTest {
        server.make("m1", "Mix", *many(450).toTypedArray())
        val list = opened()
        server.before = { change ->
            if (!change && server.sent.isNotEmpty()) throw ApiException("no answer")
            if (change && server.sent.size == 1) inFront()
        }
        list.move("e1", Place(after = "e3")).await()
        runCurrent()
        assertEquals(listOf("t1", "t2", "t0"), list.shown.take(3)) // what the user did stays
        list.move("e1", Place(after = "e2")).await() // this one follows on the last, but the song in front is still missing
        server.before = {}
        list.loadMore()
        runCurrent()
        assertEquals("x", list.shown.first())
        assertEquals(server.tracks("m1").take(list.shown.size), list.shown)
    }

    @Test fun `a server that does not say what was before gives nothing to read for`() = runTest {
        server.old = true
        server.make("m1", "Mix", "a", "b", "c")
        val list = opened()
        list.move("e1", Place(after = "e3")).await()
        assertEquals(listOf("b", "c", "a"), list.shown)
        assertEquals(listOf("0,200", "0,1"), server.reads)
    }

    // A long playlist

    @Test fun `a long playlist is read by the page, and changes on the way keep the pages in step`() = runTest {
        server.make("m1", "Mix", *many(450).toTypedArray())
        val list = opened()
        assertTrue(list.shows.more)
        assertFalse(list.shows.reading)
        assertEquals(200, list.shown.size)
        list.remove(listOf("e10", "e20")).await()
        list.move("e1", Place(after = "e200")).await()
        list.loadMore()
        assertTrue(list.shows.reading)
        runCurrent()
        assertEquals(398, list.shown.size)
        list.loadMore()
        runCurrent()
        assertFalse(list.shows.more)
        assertUpToDate(list)
        assertEquals(448, list.keys.toSet().size)
    }

    @Test fun `a long playlist is read again from its start when it changed between two pages`() = runTest {
        server.make("m1", "Mix", *many(450).toTypedArray())
        val list = opened()
        server.edit("m1") { it.drop(1) + it.first() }
        list.loadMore()
        runCurrent()
        assertEquals(server.tracks("m1").take(400), list.shown)
        assertEquals("0,200", server.reads[server.reads.size - 2])
    }

    @Test fun `a playlist that changes all the time is not read for ever`() = runTest {
        server.make("m1", "Mix", *many(450).toTypedArray())
        val list = opened()
        server.before = { change -> if (!change) server.edit("m1") { it.drop(1) + it.first() } }
        list.loadMore()
        runCurrent()
        assertFalse(list.shows.reading)
        assertTrue(server.reads.size < 10)
        assertEquals(list.keys.size, list.keys.toSet().size)
    }

    @Test fun `a page that fails says so, and is asked for again when told to`() = runTest {
        server.make("m1", "Mix", *many(250).toTypedArray())
        val list = opened()
        server.before = { throw ApiException("no answer") }
        list.loadMore()
        runCurrent()
        assertTrue(list.shows.readFailed)
        server.before = {}
        list.loadMore()
        runCurrent()
        assertEquals(250, list.shown.size)
        assertFalse(list.shows.readFailed)
    }

    @Test fun `a song added behind the part that is loaded does not show, but counts`() = runTest {
        server.make("m1", "Mix", *many(250).toTypedArray())
        val list = opened()
        list.add(songs(listOf("x"))).await()
        assertEquals(200, list.shown.size)
        assertTrue(list.shows.more)
        assertEquals(251, list.shows.playlist?.songCount)
    }

    // Opening

    @Test fun `opening again asks only whether it changed`() = runTest {
        server.make("m1", "Mix", *many(30).toTypedArray())
        val list = opened()
        val songs = list.shows.songs
        list.open()
        runCurrent()
        assertEquals(listOf("0,200", "0,1"), server.reads)
        assertSame(songs, list.shows.songs)
        server.edit("m1") { it.drop(1) }
        list.open()
        runCurrent()
        assertEquals(29, list.shown.size)
    }

    @Test fun `a playlist that is gone says so, also when a change finds that out`() = runTest {
        assertTrue(opened().shows.gone)
        assertEquals(listOf(null), told)
        server.make("m2", "Mix", "a", "b")
        val list = opened("m2")
        server.drop("m2")
        val errors = listOf(list.move("e1", Place(after = "e2")), list.remove(listOf("e1"))).map { failure(it) }
        assertEquals(listOf(false, false), errors.map { it.again })
        assertTrue(list.shows.gone)
        assertEquals(emptyList<String>(), list.shown)
        assertEquals("this playlist no longer exists", failure(list.add(songs(listOf("x")))).message)
    }

    @Test fun `opening says that it failed, and tries again`() = runTest {
        server.make("m1", "Mix", "a")
        server.before = { throw ApiException("no answer") }
        val list = changesOf()
        list.open()
        runCurrent()
        assertNotNull(list.shows.error)
        server.before = {}
        list.open()
        runCurrent()
        assertEquals(listOf("a"), list.shown)
        assertNull(list.shows.error)
    }

    @Test fun `a new name shows at once, and the old one is back when it is refused`() = runTest {
        server.make("m1", "Mix")
        val list = opened()
        val done = list.rename("Night")
        assertEquals("Night", list.shows.playlist?.name)
        done.await()
        val refused = list.rename("x".repeat(101))
        assertEquals(101, list.shows.playlist?.name?.length)
        assertEquals("name must be 1 to 100 characters", failure(refused).message)
        assertEquals("Night", list.shows.playlist?.name)
    }

    @Test fun `a playlist is deleted, also when another device was first`() = runTest {
        server.make("m1", "Mix")
        changesOf("m1").delete().await()
        assertFalse(server.has("m1"))
        val list = changesOf("m2")
        list.delete().await()
        assertTrue(list.shows.gone)
        assertEquals(listOf(null, null), told)
    }

    @Test fun `nobody hears anything once the user is gone`() = runTest {
        server.make("m1", "Mix", "a", "b")
        val list = opened()
        told.clear()
        val answers = Held(this)
        val changes = listOf(list.move("e1", Place(after = "e2")), list.remove(listOf("e2")))
        var ended = false
        val waits = async {
            changes.forEach { it.await() }
            ended = true
        }
        runCurrent()
        assertEquals(1, server.sent.size)
        list.dispose()
        answers.stop()
        runCurrent()
        assertTrue(waits.isCancelled && changes.all { it.isCancelled })
        assertFalse(ended)
        assertEquals(emptyList<PersonalPlaylist?>(), told)
        assertEquals(1, server.sent.size)
        assertTrue(list.rename("Other").isCancelled)
    }

    // Only here: a phone loses its network more often than a desk.

    @Test fun `without a network a change goes back and can be tried again`() = runTest {
        server.make("m1", "Mix", "a", "b")
        val list = opened()
        server.before = { throw ApiException("no route to host") }
        val e = failure(list.move("e1", Place(after = "e2")))
        assertEquals("the server cannot be reached", e.message)
        assertTrue(e.again)
        assertEquals(listOf("a", "b"), list.shown)
        // Doing this one twice could put the song on it twice, and nobody knows whether the server did it.
        assertFalse(failure(list.add(songs(listOf("a")), again = true)).again)
        server.before = {}
        list.move("e1", Place(after = "e2")).await()
        assertUpToDate(list)
    }
}
