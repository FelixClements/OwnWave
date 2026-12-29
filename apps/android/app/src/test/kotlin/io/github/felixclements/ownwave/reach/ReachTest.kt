package io.github.felixclements.ownwave.reach

import io.github.felixclements.ownwave.data.Pauses
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The one place that knows whether the server can be asked, and why not. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReachTest {
    private val network = MutableStateFlow<Long?>(1)
    private val onlyDownloads = MutableStateFlow<Boolean?>(false)
    private val isExpired = MutableStateFlow(false)

    /** What a server does with a small question. */
    private enum class Server { ANSWERS, REFUSES, HANGS }

    private var server = Server.ANSWERS

    /** The phone keeps the app from the server: the permission for the home network is missing. */
    private var isKept = false
    private val asked = mutableListOf<Long>()

    private fun TestScope.reach(isWatched: Boolean = true) = Reach(backgroundScope, network, onlyDownloads, isExpired, Pauses(10_000, 60_000) { 1.0 }, { currentTime }, { isKept }) {
        asked += currentTime
        when (server) {
            Server.ANSWERS -> true
            Server.REFUSES -> false
            Server.HANGS -> {
                delay(3_000)
                false
            }
        }
    }.also {
        it.watch("the screen", isWatched)
        runCurrent()
    }

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test fun `a start with a network asks nothing, and one without is offline at once`() = runTest {
        assertNull(reach().why.value)
        assertEquals(emptyList<Long>(), asked)
        network.value = null
        assertEquals(Why.NO_NETWORK, reach().why.value)
        pass(600_000)
        assertEquals(emptyList<Long>(), asked)
    }

    @Test fun `the switch and an ended session say so, and nothing is asked while they last`() = runTest {
        val reach = reach()
        onlyDownloads.value = true
        assertEquals(Why.ONLY_DOWNLOADS, reach.current)
        // What still goes out, such as a like, can fail. That is no reason to ask for more.
        server = Server.REFUSES
        reach.noAnswer(isWaitedFor = false)
        pass(60_000)
        assertEquals(emptyList<Long>(), asked)
        isExpired.value = true
        assertEquals(Why.SIGNED_OUT, reach.current)
        // Nobody can sign in without a network.
        network.value = null
        pass(1_100)
        assertEquals(Why.NO_NETWORK, reach.current)
        assertTrue(Why.entries.filter { it.isOffline } == Why.entries - Why.SIGNED_OUT)
    }

    @Test fun `one request that fails switches nothing over`() = runTest {
        val reach = reach()
        reach.noAnswer()
        assertNull(reach.verdict())
        pass(60_000)
        assertNull(reach.why.value)
        assertEquals(1, asked.size)
    }

    @Test fun `a server that refuses is away after a second`() = runTest {
        server = Server.REFUSES
        val reach = reach()
        reach.noAnswer()
        assertEquals(Why.SERVER_AWAY, reach.verdict())
        assertTrue("$currentTime", currentTime <= 1_500)
        // Many that fail together are one question.
        assertEquals(2, asked.size)
    }

    @Test fun `a server that hangs is away five seconds after a request began`() = runTest {
        server = Server.HANGS
        val reach = reach()
        var cancelled = 0
        val waiting = reach.waiting(isWaitedFor = true) { cancelled++ }
        val report = reach.waiting(isWaitedFor = false) { error("What the user did is not cut off") }
        pass(4_900)
        assertNull(reach.why.value)
        pass(200)
        assertEquals(Why.SERVER_AWAY, reach.why.value)
        assertEquals(1, cancelled)
        waiting.close()
        report.close()
    }

    @Test fun `a slow answer is not away`() = runTest {
        val reach = reach()
        val waiting = reach.waiting(isWaitedFor = true) { error("It is on its way") }
        pass(30_000)
        waiting.close()
        assertNull(reach.why.value)
        assertEquals(1, asked.size)
        // A quick one asks for nothing.
        reach.waiting(isWaitedFor = true) {}.close()
        pass(30_000)
        assertEquals(1, asked.size)
    }

    @Test fun `a download that the server takes long to make asks nothing`() = runTest {
        val reach = reach()
        val download = reach.waiting(isWaitedFor = false) { error("It is on its way") }
        pass(30_000)
        assertEquals(0, asked.size)
        download.close()
    }

    @Test fun `it asks less and less often whether the server is back, and only while somebody uses the app`() = runTest {
        server = Server.REFUSES
        val reach = reach()
        reach.noAnswer()
        reach.verdict()
        asked.clear()
        val since = currentTime
        pass(200_000)
        assertEquals(listOf(10_000L, 30_000L, 70_000L, 130_000L, 190_000L), asked.map { it - since })
        reach.watch("the screen", false)
        asked.clear()
        pass(3_600_000)
        assertEquals(emptyList<Long>(), asked)
        assertEquals(Why.SERVER_AWAY, reach.why.value)
        // At once when it is used again.
        server = Server.ANSWERS
        reach.watch("the player", true)
        runCurrent()
        assertNull(reach.why.value)
        assertEquals(1, asked.size)
    }

    @Test fun `another network, a try by hand and an answer to something else each ask at once`() = runTest {
        for (news in listOf<(Reach) -> Unit>({ network.value = network.value!! + 1 }, { it.hurry() }, { it.answered() })) {
            server = Server.REFUSES
            val reach = reach()
            reach.noAnswer()
            assertEquals(Why.SERVER_AWAY, reach.verdict())
            pass(100_000)
            server = Server.ANSWERS
            news(reach)
            runCurrent()
            assertNull(reach.why.value)
        }
    }

    @Test fun `a change of network is not a break`() = runTest {
        val reach = reach()
        network.value = null
        pass(500)
        network.value = 2
        pass(10_000)
        assertNull(reach.why.value)
        assertEquals(emptyList<Long>(), asked)
        network.value = null
        pass(1_100)
        assertEquals(Why.NO_NETWORK, reach.why.value)
    }

    @Test fun `a network without the server behind it is a server that is away`() = runTest {
        network.value = null
        server = Server.REFUSES
        val reach = reach()
        network.value = 2
        pass(100)
        assertEquals(Why.SERVER_AWAY, reach.why.value)
    }

    @Test fun `a connection that comes and goes is trusted again after five quiet seconds`() = runTest {
        val reach = reach()
        network.value = null
        pass(1_100)
        network.value = 2
        runCurrent()
        assertNull("The first time it is back at once", reach.why.value)
        var changes = 0
        backgroundScope.launch { reach.why.collect { changes++ } }
        repeat(10) {
            pass(2_000)
            network.value = null
            pass(2_000)
            network.value = 3L + it
        }
        // One change to offline, and none back until it lasts.
        assertEquals(2, changes)
        assertEquals(Why.NO_NETWORK, reach.why.value)
        pass(5_100)
        assertNull(reach.why.value)
    }

    @Test fun `the network ends while it asks`() = runTest {
        server = Server.HANGS
        val reach = reach()
        reach.noAnswer()
        pass(500)
        network.value = null
        assertEquals(Why.NO_NETWORK, reach.verdict())
        server = Server.ANSWERS
        network.value = 2
        runCurrent()
        assertNull(reach.why.value)
    }

    @Test fun `without anybody a network that returns is believed`() = runTest {
        val reach = reach(isWatched = false)
        network.value = null
        pass(1_100)
        assertEquals(Why.NO_NETWORK, reach.why.value)
        network.value = 2
        pass(1_000)
        assertNull(reach.why.value)
        assertEquals(emptyList<Long>(), asked)
    }

    @Test fun `the switch goes off while the server is away`() = runTest {
        server = Server.REFUSES
        val reach = reach()
        reach.noAnswer()
        reach.verdict()
        onlyDownloads.value = true
        pass(600_000)
        asked.clear()
        server = Server.ANSWERS
        onlyDownloads.value = false
        runCurrent()
        assertNull(reach.why.value)
    }

    @Test fun `the setting is read before anything goes out`() = runTest {
        onlyDownloads.value = null
        val reach = reach()
        var ready = false
        backgroundScope.launch {
            reach.ready()
            ready = true
            awaitCancellation()
        }
        pass(10_000)
        assertEquals(false, ready)
        onlyDownloads.value = true
        runCurrent()
        assertEquals(true, ready)
        assertEquals(Why.ONLY_DOWNLOADS, reach.current)
    }

    @Test fun `a server that the phone keeps the app from is not called away`() = runTest {
        server = Server.HANGS
        isKept = true
        val reach = reach()
        reach.noAnswer()
        assertEquals(Why.NOT_ALLOWED, reach.verdict())
        assertTrue(Why.NOT_ALLOWED.isOffline)
        // As seldom as with one that is away.
        asked.clear()
        val since = currentTime
        pass(200_000)
        assertEquals(Why.NOT_ALLOWED, reach.why.value)
        assertTrue("$asked", asked.size <= 5 && asked.first() - since >= 10_000)
        reach.watch("the screen", false)
        asked.clear()
        pass(3_600_000)
        assertEquals(emptyList<Long>(), asked)
    }

    @Test fun `once it is allowed the server is asked at once`() = runTest {
        server = Server.HANGS
        isKept = true
        val reach = reach()
        reach.noAnswer()
        reach.verdict()
        server = Server.ANSWERS
        isKept = false
        reach.hurry()
        pass(10)
        assertNull(reach.why.value)
    }

    @Test fun `an answer over mobile data ends it, and at home it is there again`() = runTest {
        server = Server.HANGS
        isKept = true
        val reach = reach()
        reach.noAnswer()
        reach.verdict()
        // The same name has another address there.
        server = Server.ANSWERS
        isKept = false
        network.value = 2
        pass(10)
        assertNull(reach.why.value)
        server = Server.HANGS
        isKept = true
        network.value = 1
        pass(60_000)
        reach.noAnswer()
        assertEquals(Why.NOT_ALLOWED, reach.verdict())
        // It is allowed now, and the server is away all the same.
        isKept = false
        reach.hurry()
        pass(3_100)
        assertEquals(Why.SERVER_AWAY, reach.why.value)
    }

    @Test fun `a server that answers is never called not allowed`() = runTest {
        isKept = true
        val reach = reach()
        reach.noAnswer()
        assertNull(reach.verdict())
    }
}
