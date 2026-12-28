package io.github.felixclements.ownwave.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cases of `switches.test.ts` of the web app. */
@OptIn(ExperimentalCoroutinesApi::class)
class SwitchesTest {
    private data class Item(val id: String, val name: String)
    private class Asked(val id: String, val on: Boolean, val answer: CompletableDeferred<Result<Unit>>)

    private val a = Item("a", "A")
    private val b = Item("b", "B")

    /** A server that answers when the test says so. */
    private inner class Server(test: TestScope) {
        val asked = mutableListOf<Asked>()
        val on = mutableSetOf<String>()
        val log = mutableListOf<String>()
        private val scope = CoroutineScope(test.backgroundScope.coroutineContext + Job(test.backgroundScope.coroutineContext[Job]))
        val switches = Switches<Item>(
            scope,
            idOf = { it.id },
            send = { item, on -> Asked(item.id, on, CompletableDeferred()).also(asked::add).answer.await() },
            done = { item, on -> log += "${item.id} ${if (on) "on" else "off"}" },
            failed = { item, on, e -> log += "${item.id} not ${if (on) "on" else "off"}: ${e.message}" },
        )

        fun yes(n: Int) {
            if (asked[n].on) on += asked[n].id else on -= asked[n].id
            asked[n].answer.complete(Result.success(Unit))
        }

        fun no(n: Int) = asked[n].answer.complete(Result.failure(Exception("no")))
        fun shows(id: String, was: Boolean) = switches.waiting.value[id]?.on ?: was
        fun end() = switches.end().also { scope.cancel() }
    }

    @Test fun `show at once, ask once, and are done when the server has answered`() = runTest {
        val s = Server(this)
        s.switches.set(a, true)
        assertTrue(s.shows("a", false))
        runCurrent()
        assertEquals(1, s.asked.size)
        s.yes(0)
        runCurrent()
        assertEquals(listOf("a on"), s.log)
        assertTrue(s.switches.waiting.value.isEmpty())
    }

    @Test fun `go back when the server refuses, and say so once`() = runTest {
        val s = Server(this)
        s.switches.set(a, true)
        runCurrent()
        s.no(0)
        runCurrent()
        assertFalse(s.shows("a", false))
        assertEquals(listOf("a not on: no"), s.log)
        // It can be tried again.
        s.switches.set(a, true)
        runCurrent()
        s.yes(1)
        runCurrent()
        assertEquals("a on", s.log.last())
    }

    @Test fun `end where the user left them, with one request at a time`() {
        val cases = listOf(
            Triple(listOf(true, false), listOf(true, false), false),
            Triple(listOf(true, false, true), listOf(true), true),
            Triple(listOf(true, false, true, false, true, false), listOf(true, false), false),
        )
        for ((presses, sent, end) in cases) {
            runTest {
                val s = Server(this)
                s.switches.set(a, presses.first())
                runCurrent()
                presses.drop(1).forEach { s.switches.set(a, it) }
                runCurrent()
                assertEquals("$presses", end, s.shows("a", false))
                assertEquals("$presses", 1, s.asked.size)
                for (i in sent.indices) {
                    s.yes(i)
                    runCurrent()
                }
                assertEquals("$presses", sent, s.asked.map { it.on })
                assertEquals("$presses", end, "a" in s.on)
                assertTrue(s.switches.waiting.value.isEmpty())
            }
        }
    }

    @Test fun `ask for what the user wants now when the first request fails`() = runTest {
        val s = Server(this)
        s.switches.set(a, true)
        runCurrent()
        s.switches.set(a, false)
        // Without an answer the server may have done it.
        s.no(0)
        runCurrent()
        assertEquals(listOf(true, false), s.asked.map { it.on })
        s.yes(1)
        runCurrent()
        assertEquals(listOf("a off"), s.log)
    }

    @Test fun `do not wait for each other`() = runTest {
        val s = Server(this)
        s.switches.set(a, true)
        s.switches.set(b, true)
        runCurrent()
        assertEquals(listOf("a", "b"), s.asked.map { it.id })
        s.yes(1)
        runCurrent()
        assertEquals(listOf("b on"), s.log)
        assertEquals(setOf("a"), s.switches.waiting.value.keys)
    }

    @Test fun `send nothing more and say nothing once the user has gone`() = runTest {
        val s = Server(this)
        s.switches.set(a, true)
        runCurrent()
        s.switches.set(a, false)
        s.switches.set(b, true)
        runCurrent()
        s.end()
        s.yes(0)
        s.no(1)
        runCurrent()
        s.switches.set(b, false)
        runCurrent()
        assertEquals(2, s.asked.size)
        assertEquals(emptyList<String>(), s.log)
        assertTrue(s.switches.waiting.value.isEmpty())
    }

    @Test fun `a list with what waits has new ones first, once, and not what was taken off`() {
        val c = Item("c", "C")
        fun with(list: List<Item>, vararg changes: Change<Item>) = applied(list, changes.toList()) { it.id }
        assertEquals(listOf(a, b), with(listOf(a, b)))
        assertEquals(listOf(c, b), with(listOf(a, b), Change(c, true), Change(a, false)))
        assertEquals(listOf(a, b), with(listOf(a, b), Change(b.copy(name = "new"), true)))
        assertEquals(listOf("b", "c", "a"), with(listOf(a), Change(c, true), Change(b, true)).map { it.id })
    }
}
