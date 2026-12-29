package io.github.felixclements.ownwave.outbox

import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.downloads.chosenOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The outbox of the app: what the user did arrives once, in order, and only as them (ADR 0014). */
@OptIn(ExperimentalCoroutinesApi::class)
class OutboxTest {
    @get:Rule val folder = TemporaryFolder()

    private val file get() = folder.root.resolve("outbox")

    private fun phone(body: suspend TestScope.(Phone) -> Unit) = runTest {
        val phone = Phone(this, file)
        phone.pass(0)
        body(phone)
    }

    // --- Online ----------------------------------------------------------------------------------

    @Test fun `online everything is sent at once`() = phone { p ->
        p.like("a")
        p.play("a")
        p.listen("l1")
        p.pass(0)
        assertEquals(listOf("like a", "play a", "1 listens"), p.server.requests)
        assertEquals(emptyList<Report>(), p.waiting)
        assertEquals(listOf(Triple("anna", "a", Phone.START)), p.server.plays)
        assertEquals("none", p.jobs.last())
    }

    @Test fun `an entry is on the disk, and Android will wake the app, before it is sent`() = phone { p ->
        p.server.gate = CompletableDeferred()
        p.pass(0)
        p.stickDisk()
        p.like("a")
        p.pass(SECOND)
        assertEquals(emptyList<String>(), p.server.requests)
        p.freeDisk()
        p.pass(0)
        assertEquals(listOf("like a"), p.server.requests)
        assertEquals(1, OutboxFile(file).read().entries.size)
        assertEquals("send", p.jobs.last())
    }

    // --- Killed, restarted -----------------------------------------------------------------------

    @Test fun `a like and ten plays without a connection arrive once each, with their times, after a restart`() = phone { p ->
        p.offline()
        p.like("a")
        repeat(10) {
            p.pass(3 * MINUTE)
            p.play("t$it")
            p.listen("l$it", "t$it")
        }
        p.pass(1)
        p.restart()
        p.pass(HOUR)
        assertEquals(emptyList<String>(), p.server.done)
        p.online()
        p.pass(0)
        assertEquals(listOf("like a") + List(10) { "play t$it" }, p.server.done)
        assertEquals(List(10) { Triple("anna", "t$it", Phone.START + (it + 1) * 3 * MINUTE) }, p.server.plays)
        assertEquals(List(10) { "l$it" }, p.server.listens.toList())
        assertEquals("the listens go in one request", listOf("10 listens"), p.server.requests.filter { "listens" in it })
        assertEquals(emptyList<Report>(), p.waiting)
    }

    @Test fun `killed after the server did it and before the app knew, nothing counts twice`() = phone { p ->
        p.offline()
        p.play("a")
        p.listen("l")
        p.like("a")
        p.pass(HOUR)
        repeat(3) {
            p.server.loseAnswers = 1
            p.online("wifi $it")
            p.pass(0)
            p.restart()
            p.pass(0)
        }
        p.pass(HOUR)
        assertEquals(1, p.server.plays.size)
        assertEquals(setOf("l"), p.server.listens)
        assertEquals(setOf("like a"), p.server.on)
        assertEquals(emptyList<Report>(), p.waiting)
    }

    @Test fun `an answer that was lost is asked for again with the same id`() = phone { p ->
        p.server.loseAnswers = 1
        p.play("a")
        p.pass(MINUTE)
        assertEquals("it may have counted, so first whether the server knows ids", listOf("play a", "ask", "play a"), p.server.requests)
        assertEquals(1, p.server.plays.size)
    }

    @Test fun `what is done before the file was read comes after what is in it`() = runTest {
        val first = Phone(this, file).apply { pass(0); offline(); like("a"); pass(1); kill() }
        val p = Phone(this, file)
        p.like("b")
        p.like("a", on = false)
        p.pass(0)
        assertEquals(listOf("like b", "unlike a"), p.server.requests)
        assertEquals(emptyList<String>(), first.server.done)
    }

    // --- Order, and changes of mind --------------------------------------------------------------

    @Test fun `the order is kept across kinds`() = phone { p ->
        p.offline()
        p.like("a")
        p.play("b")
        p.ban("c")
        p.hide("s", "d")
        p.play("a")
        p.like("a2", on = false)
        p.pass(HOUR)
        p.online()
        p.pass(0)
        assertEquals(listOf("like a", "play b", "ban c", "hide s d", "play a", "unlike a2"), p.server.done)
    }

    @Test fun `only the last of several changes of the same thing is sent`() = phone { p ->
        p.offline()
        p.like("a")
        p.like("b")
        p.like("a", on = false)
        p.ban("a")
        p.like("a")
        p.hide("s", "a")
        p.hide("t", "a")
        p.hide("s", "a", on = false)
        p.ban("a", on = false)
        p.pass(HOUR)
        p.online()
        p.pass(0)
        assertEquals(listOf("like b", "like a", "hide t a", "show s a", "allow a"), p.server.done)
    }

    @Test fun `taking back a like is sent, because the server can have it from before`() = phone { p ->
        p.offline()
        p.like("a")
        p.like("a", on = false)
        p.pass(1)
        p.server.on += "like a"
        p.online()
        p.pass(0)
        assertEquals(emptySet<String>(), p.server.on)
    }

    @Test fun `one that is being sent stays as it is, and the change comes after it`() = phone { p ->
        val gate = CompletableDeferred<Unit>().also { p.server.gate = it }
        p.like("a")
        p.pass(0)
        p.like("a", on = false)
        p.like("a")
        p.like("a", on = false)
        p.pass(0)
        assertEquals(listOf("like a"), p.server.requests)
        gate.complete(Unit)
        p.pass(0)
        assertEquals(listOf("like a", "unlike a"), p.server.done)
        assertEquals(emptySet<String>(), p.server.on)
    }

    @Test fun `one that failed while the user changed their mind is not sent again`() = phone { p ->
        val gate = CompletableDeferred<Unit>().also { p.server.gate = it }
        p.server.instead += Answer.None(reached = true)
        p.like("a")
        p.pass(0)
        p.like("a", on = false)
        gate.complete(Unit)
        p.pass(MINUTE)
        assertEquals(listOf("like a", "unlike a"), p.server.requests)
    }

    @Test fun `one sender, whoever wakes it`() = phone { p ->
        p.offline()
        repeat(20) { p.like("t$it") }
        p.pass(1)
        val gate = CompletableDeferred<Unit>().also { p.server.gate = it }
        p.online()
        repeat(5) { launch { p.outbox.flush() } }
        p.outbox.hurry()
        p.like("last")
        p.pass(1)
        gate.complete(Unit)
        p.pass(0)
        assertEquals(1, p.server.mostAtOnce)
        assertEquals(List(20) { "like t$it" } + "like last", p.server.requests)
    }

    @Test fun `hundreds of listens go in batches of what the server takes`() = phone { p ->
        p.offline()
        repeat(250) {
            p.play("t$it")
            p.listen("l$it")
        }
        p.pass(HOUR)
        p.online()
        p.pass(0)
        assertEquals(listOf("100 listens", "100 listens", "50 listens"), p.server.requests.filter { "listens" in it })
        assertEquals(250, p.server.listens.size)
        assertEquals(250, p.server.plays.size)
        assertEquals("asked once", 1, p.server.requests.count { it == "ask" })
    }

    // --- Each kind of answer ---------------------------------------------------------------------

    @Test fun `a 4xx drops the entry, whatever it is, and the rest goes on`() = phone { p ->
        val made = listOf<Pair<String, () -> Unit>>(
            "like a" to { p.like("a") }, "unlike b" to { p.like("b", on = false) }, "ban c" to { p.ban("c") },
            "hide s d" to { p.hide("s", "d") }, "play e" to { p.play("e") }, "1 listens" to { p.listen("l") },
        )
        for ((name, make) in made) {
            p.server.requests.clear()
            p.server.instead += Answer.Refused(404)
            make()
            p.like("next $name")
            p.pass(DAY)
            assertEquals(listOf(name, "like next $name"), p.server.requests)
        }
        p.restart()
        p.pass(DAY)
        assertEquals("nothing is left after a restart", 2, p.server.requests.size)
    }

    @Test fun `many 4xx in a row are no burst`() = phone { p ->
        p.offline()
        repeat(30) { p.like("t$it") }
        p.pass(1)
        repeat(30) { p.server.instead += Answer.Refused(403) }
        p.online()
        p.pass(10 * SECOND - 1)
        // The edge proxy bans an address after more than 10 with one forgiven every 10 seconds.
        assertEquals(3, p.server.requests.size)
        p.pass(MINUTE)
        assertTrue("${p.server.requests.size}", p.server.requests.size <= 6)
        assertEquals("never the same again", p.server.requests.distinct(), p.server.requests)
        // It says yes again: the rest goes out.
        p.server.instead.clear()
        p.pass(2 * HOUR)
        assertEquals(emptyList<Report>(), p.waiting)
    }

    @Test fun `a 401 is one request, and everything stays`() = phone { p ->
        p.offline()
        p.like("a")
        p.play("b")
        p.listen("l")
        p.pass(1)
        p.server.instead += Answer.SignedOut
        p.online()
        p.pass(0)
        // The session is cleared a moment later. Until then nothing more goes out.
        p.like("c")
        p.outbox.hurry()
        p.pass(HOUR)
        assertEquals(listOf("like a"), p.server.requests)
        assertEquals(4, p.waiting.size)
        p.signIn(null)
        p.pass(5 * DAY)
        p.restart()
        p.pass(DAY)
        assertEquals(1, p.server.requests.size)
        // The same user, with a new token.
        p.signIn(session("anna", token = "new"))
        p.pass(0)
        assertEquals(listOf("like a", "play b", "like c"), p.server.done)
        assertEquals(setOf("l"), p.server.listens)
        assertEquals("the old token was used once", listOf("token-anna"), p.server.users.filter { it != "new" })
        assertEquals(Phone.START, p.server.plays.single().third)
    }

    @Test fun `a 429 holds everything for as long as the server says`() = phone { p ->
        p.server.instead += Answer.Wait(5 * MINUTE)
        p.like("a")
        p.pass(1)
        p.like("b")
        p.outbox.hurry()
        launch { p.outbox.flush() }
        p.network.value = "another network"
        p.pass(5 * MINUTE - 2)
        assertEquals(listOf("like a"), p.server.requests)
        p.pass(2)
        assertEquals(listOf("like a", "like a", "like b"), p.server.requests)
    }

    @Test fun `what the server said counts after a restart too`() = phone { p ->
        p.server.instead += Answer.Wait(5 * MINUTE)
        p.like("a")
        p.pass(MINUTE)
        p.restart()
        p.pass(4 * MINUTE - 1)
        assertEquals(1, p.server.requests.size)
        p.pass(1)
        assertEquals(2, p.server.requests.size)
    }

    @Test fun `a wait that a wrong clock made endless does not hold`() = phone { p ->
        p.clockOff = 400 * DAY
        p.server.instead += Answer.Wait(MINUTE)
        p.like("a")
        p.pass(1)
        p.clockOff = 0
        p.pass(2 * MINUTE)
        assertEquals(setOf("like a"), p.server.on)
    }

    @Test fun `a 429 that says nothing, or zero, is a pause of our own`() = phone { p ->
        repeat(4) { p.server.instead += Answer.Wait(if (it % 2 == 0) null else 0) }
        p.like("a")
        p.pass(9 * SECOND)
        assertEquals(1, p.server.requests.size)
        p.pass(SECOND)
        assertEquals(2, p.server.requests.size)
        p.pass(HOUR)
        assertEquals(5, p.server.requests.size)
    }

    @Test fun `a server that is down is asked less and less, but never given up`() = phone { p ->
        p.offline()
        p.network.value = "wifi" // connected, but the server does not answer
        p.like("a")
        p.pass(HOUR)
        val first = p.server.tries
        assertTrue("$first", first in 5..9)
        p.pass(DAY)
        val day = p.server.tries - first
        assertTrue("$day", day in 20..26)
        p.server.online = true
        p.pass(HOUR)
        assertEquals(setOf("like a"), p.server.on)
    }

    @Test fun `without a network nothing is asked, and it goes on as soon as there is one`() = phone { p ->
        p.offline()
        p.like("a")
        p.pass(0)
        val tried = p.server.tries
        assertTrue(tried <= 1)
        repeat(5) { p.play("t$it") }
        p.pass(7 * DAY)
        assertEquals(tried, p.server.tries)
        p.online()
        p.pass(0)
        assertEquals(6, p.server.done.size)
    }

    @Test fun `a new network and an opened app end a pause`() = phone { p ->
        p.offline()
        p.network.value = "mobile data"
        p.like("a")
        p.pass(5 * HOUR)
        p.server.online = true
        p.network.value = "wifi at home"
        p.pass(0)
        assertEquals(setOf("like a"), p.server.on)
        p.offline()
        p.network.value = "mobile data"
        p.like("b")
        p.pass(5 * HOUR)
        p.server.online = true
        p.outbox.hurry()
        p.pass(0)
        assertEquals(setOf("like a", "like b"), p.server.on)
    }

    @Test fun `an entry that always fails holds back only what is about its song`() = phone { p ->
        p.server.always["gone"] = Answer.Failed(500)
        p.offline()
        p.like("gone")
        p.like("a")
        p.play("gone")
        p.play("b")
        p.ban("gone")
        p.listen("l")
        p.pass(HOUR)
        p.online()
        p.pass(0)
        assertEquals(listOf("like a", "play b"), p.server.done)
        assertEquals(setOf("l"), p.server.listens)
        assertEquals("the others about that song wait for the first", listOf("like gone"), p.server.requests.filter { "gone" in it })
        p.server.always.clear()
        p.pass(HOUR)
        assertEquals(listOf("like a", "play b", "like gone", "play gone", "ban gone"), p.server.done)
    }

    @Test fun `an entry that failed for a week is given up`() = phone { p ->
        p.server.always["gone"] = Answer.Failed(500)
        p.like("gone")
        p.pass(3 * DAY)
        p.restart()
        p.pass(3 * DAY)
        assertEquals(1, p.waiting.size)
        p.pass(DAY + 2 * HOUR)
        assertEquals(emptyList<Report>(), p.waiting)
        assertFalse(p.answered.single().accepted)
        // A server that is not there, or does not work, is another matter.
        p.server.always["b"] = Answer.Failed(502)
        p.like("b")
        p.pass(30 * DAY)
        assertEquals(1, p.waiting.size)
    }

    @Test fun `three failures in a row are the server, and it gets a rest`() = phone { p ->
        p.offline()
        repeat(20) { p.like("t$it") }
        p.pass(1)
        repeat(3) { p.server.instead += Answer.Failed(500) }
        p.online()
        p.pass(1)
        assertEquals(3, p.server.requests.size)
        p.pass(MINUTE)
        assertEquals("in order", List(20) { "like t$it" }, p.server.done)
    }

    @Test fun `one bad listen does not hold back the others`() = phone { p ->
        p.offline()
        repeat(120) { p.listen("l$it") }
        p.pass(1)
        p.server.always["listen l3"] = Answer.Failed(500)
        p.online()
        p.pass(6 * HOUR)
        assertEquals(119, p.server.listens.size)
        assertEquals(1, p.waiting.size)
    }

    // --- A server from before late plays (#200) --------------------------------------------------

    @Test fun `on an old server a play counts when it happens, as always, and nothing is asked`() = phone { p ->
        p.server.knowsLate = false
        repeat(5) {
            p.play("t$it")
            p.pass(3 * MINUTE)
        }
        assertEquals(List(5) { "play t$it" }, p.server.requests)
        assertEquals(List(5) { Phone.START + it * 3 * MINUTE }, p.server.plays.map { it.third })
    }

    @Test fun `late plays wait for an old server to be updated, and hold nothing back`() = phone { p ->
        p.server.knowsLate = false
        p.offline()
        repeat(10) { p.play("t$it") }
        p.like("t0")
        p.listen("l")
        p.pass(HOUR)
        p.online()
        p.pass(0)
        assertEquals(listOf("ask", "like t0", "1 listens"), p.server.requests)
        assertEquals("no wake-up for them", "clean", p.jobs.last().substringBefore(' '))
        // Plays of now go on as always, and one 404 a day is all it costs.
        repeat(8) {
            p.play("now $it")
            p.outbox.hurry()
            p.pass(3 * HOUR)
        }
        assertEquals(8, p.server.plays.size)
        assertTrue(p.server.requests.count { it == "ask" } <= 2)
        p.server.knowsLate = true
        p.pass(DAY)
        p.like("b") // whatever wakes it
        p.pass(0)
        assertEquals(10, p.server.plays.count { it.third in Phone.START..Phone.START + 1 })
        assertEquals(emptyList<Report>(), p.waiting)
    }

    @Test fun `the no is remembered over a restart`() = phone { p ->
        p.server.knowsLate = false
        p.offline()
        p.play("a")
        p.pass(HOUR)
        p.online()
        repeat(6) {
            p.pass(HOUR)
            p.restart()
        }
        p.pass(0)
        assertEquals(listOf("ask"), p.server.requests.filter { it == "ask" })
        assertEquals(emptyList<Any>(), p.server.plays)
    }

    @Test fun `a server that was rolled back gets no late plays`() = phone { p ->
        p.offline()
        p.play("a")
        p.pass(HOUR)
        p.online()
        p.pass(0)
        assertEquals(1, p.server.plays.size)
        p.server.knowsLate = false
        p.offline()
        p.play("b")
        p.pass(2 * HOUR)
        p.online()
        p.pass(DAY)
        assertEquals(1, p.server.plays.size)
        assertEquals(1, p.waiting.size)
    }

    @Test fun `a play that an old server may have counted is not sent again, also after its update`() = phone { p ->
        p.server.knowsLate = false
        p.server.loseAnswers = 1
        p.play("a")
        p.pass(0)
        p.restart()
        p.pass(HOUR)
        assertEquals(emptyList<Report>(), p.waiting)
        p.server.knowsLate = true
        p.pass(2 * DAY)
        p.outbox.hurry()
        p.pass(HOUR)
        assertEquals(1, p.server.plays.size)
    }

    @Test fun `what the downloads learned about the server is not asked again, and the other way round`() = phone { p ->
        assertNull(p.outbox.hasDownloads(anna.owner.server))
        p.outbox.learned(anna, Answer.Failed(500))
        assertNull(p.outbox.hasDownloads(anna.owner.server))
        p.outbox.learned(anna, Answer.Refused(404))
        assertEquals(false, p.outbox.hasDownloads(anna.owner.server))
        p.offline()
        p.play("a")
        p.pass(HOUR)
        p.online()
        p.pass(0)
        assertEquals(emptyList<String>(), p.server.requests)
        p.outbox.learned(anna, Answer.Done)
        assertEquals(true, p.outbox.hasDownloads(anna.owner.server))
        p.outbox.hurry()
        p.pass(0)
        assertEquals(listOf("play a"), p.server.requests)
        p.pass(DAY)
        assertNull("a server can be rolled back", p.outbox.hasDownloads(anna.owner.server))
        p.offline()
        p.play("b")
        p.pass(HOUR)
        p.online()
        p.pass(0)
        assertEquals("asked by the outbox, known to the downloads", true, p.outbox.hasDownloads(anna.owner.server))
    }

    @Test fun `the question can fail like any request`() = phone { p ->
        p.offline()
        p.play("a")
        p.like("b")
        p.pass(HOUR)
        p.server.always["ask"] = Answer.Failed(500)
        p.online()
        p.pass(0)
        assertEquals(listOf("like b"), p.server.done)
        p.server.always.clear()
        p.pass(MINUTE)
        assertEquals(listOf("like b", "play a"), p.server.done)
    }

    // --- Whose it is -----------------------------------------------------------------------------

    @Test fun `another user never sends them, nor the same name on another server`() = phone { p ->
        p.offline()
        p.like("a")
        p.play("a")
        p.pass(HOUR)
        p.signIn(ben)
        p.online()
        p.like("b", by = ben)
        p.pass(DAY)
        p.signIn(session("anna", server = "https://other.example/"))
        p.pass(DAY)
        assertEquals(listOf("like b"), p.server.requests)
        p.signIn(anna)
        p.pass(0)
        assertEquals(listOf("like b", "like a", "play a"), p.server.done)
        assertEquals("anna", p.server.plays.single().first)
    }

    @Test fun `someone else signs in while a request runs`() = phone { p ->
        val gate = CompletableDeferred<Unit>().also { p.server.gate = it }
        p.like("a")
        p.like("b")
        p.pass(0)
        p.signIn(ben)
        gate.complete(Unit)
        p.pass(HOUR)
        assertEquals(listOf("token-anna"), p.server.users)
        assertEquals(listOf(Report.Switch(Report.What.LIKE, "b", true)), p.waiting)
    }

    @Test fun `signing out sends the rest first, and leaves nothing`() = phone { p ->
        p.server.instead += Answer.None(reached = false)
        p.like("a")
        p.play("b")
        p.pass(1)
        val out = async { p.outbox.signOut(anna) }
        p.pass(0)
        assertTrue(out.isCompleted)
        assertEquals(setOf("like a"), p.server.on)
        assertEquals(1, p.server.plays.size)
        // The player stops a moment later, and nothing of that stays.
        p.listen("late")
        p.pass(1)
        assertEquals(emptyList<Report>(), p.waiting)
        assertEquals(0, OutboxFile(file).read().entries.size)
    }

    @Test fun `signing out without a connection is quick, and leaves nothing`() = phone { p ->
        p.offline()
        p.like("a")
        p.like("b", by = ben)
        p.pass(HOUR)
        val began = currentTime
        p.outbox.signOut(anna)
        assertEquals(began, currentTime)
        // A server that does not say a word.
        p.server.gate = CompletableDeferred()
        p.like("c", by = session("anna", token = "again"))
        p.outbox.signOut(session("anna", token = "again"))
        assertTrue("${currentTime - began}", currentTime - began <= 5 * SECOND)
        assertEquals("only what is of the other user", listOf("ben"), OutboxFile(file).read().entries.map { it.owner.userId })
    }

    // --- Time and size ---------------------------------------------------------------------------

    @Test fun `entries are dropped after 90 days, whoever they are of, without a connection`() = phone { p ->
        p.offline()
        p.like("old")
        p.pass(1)
        p.signIn(null)
        p.pass(1)
        assertEquals("clean ${90 * 24}h", p.jobs.last())
        p.kill()
        p.pass(89 * DAY)
        p.start()
        p.pass(1)
        p.like("new", by = ben)
        p.pass(1)
        assertEquals(2, p.waiting.size)
        p.kill()
        p.pass(DAY + HOUR)
        // Android wakes the app, twice: see the next test.
        p.start()
        p.outbox.flush()
        p.kill()
        p.pass(2 * HOUR)
        p.start()
        p.outbox.flush()
        assertEquals(listOf("ben"), p.outbox.entries.value.map { it.owner.userId })
    }

    @Test fun `a clock that is wrong for a moment drops nothing`() = phone { p ->
        p.offline()
        p.like("a")
        p.play("b")
        p.pass(HOUR)
        p.clockOff = 3650 * DAY
        p.restart()
        p.pass(5 * MINUTE)
        p.like("c")
        p.outbox.flush()
        p.clockOff = 0
        p.pass(HOUR)
        p.outbox.flush()
        p.clockOff = 3650 * DAY
        p.outbox.flush()
        p.clockOff = 0
        p.online()
        p.pass(0)
        assertEquals(listOf("like a", "play b", "like c"), p.server.done)
        assertEquals("the time it had", Phone.START, p.server.plays.single().third)
    }

    @Test fun `a full outbox drops listens first, then plays, and what the user chose last`() = phone { p ->
        p.offline()
        p.like("first")
        repeat(Outbox.MOST) {
            p.play("t$it")
            if (it < 100) p.listen("l$it")
        }
        p.pass(1)
        assertEquals(Outbox.MOST, p.waiting.size)
        assertEquals(Report.Switch(Report.What.LIKE, "first", true), p.waiting.first())
        assertEquals(Report.Play("t1", "s"), p.waiting[1])
        assertEquals(p.waiting, OutboxFile(file).read().entries.map { it.report })
    }

    // --- What the app shows ----------------------------------------------------------------------

    @Test fun `knows what the user chose while it waits, also after a restart, and only for them`() = phone { p ->
        p.offline()
        p.like("a")
        p.like("b", on = false)
        p.ban("c")
        p.hide("s", "d")
        p.pass(1)
        p.restart()
        p.pass(1)
        val chosen = p.outbox.choices.value
        assertEquals(listOf(true, false, null), listOf("a", "b", "c").map(chosen::liked))
        assertEquals(true, chosen.banned("c"))
        assertEquals(true, chosen.hidden("s", "d"))
        assertNull(chosen.hidden("t", "d"))
        p.signIn(ben)
        p.pass(1)
        assertNull(p.outbox.choices.value.liked("a"))
        assertNull(p.outbox.choicesOf(ben).liked("a"))
        assertEquals(true, p.outbox.choicesOf(anna).liked("a"))
    }

    @Test fun `knows for the downloads what the server may not know yet, by station and only of one user`() = phone { p ->
        p.offline()
        p.like("a")
        p.play("a")
        p.play("b")
        p.outbox.add(anna, Report.Play("c", null))
        p.play("d", by = ben)
        p.pass(1)
        p.restart()
        p.pass(1)
        val of = backgroundScope.async { p.outbox.chosenOf(anna) to p.outbox.chosenOf(ben) }
        p.pass(1)
        val (hers, his) = of.getCompleted()
        assertEquals(mapOf("s" to setOf("a", "b")), hers.plays)
        assertEquals(true, hers.choices.liked("a"))
        assertEquals(mapOf("s" to setOf("d")), his.plays)
        assertNull(his.choices.liked("a"))
    }

    @Test fun `tells what the server took and what it refused`() = phone { p ->
        p.like("a")
        p.pass(1)
        p.server.instead += Answer.Refused(404)
        p.hide("s", "b")
        assertEquals("at once", true, p.outbox.choices.value.hidden("s", "b"))
        p.pass(1)
        assertEquals(listOf(true, false), p.answered.map { it.accepted })
        assertNull(p.outbox.choices.value.hidden("s", "b"))
    }

    @Test fun `tells when a choice has arrived`() = phone { p ->
        p.offline()
        p.hide("s", "a")
        val arrived = async { p.outbox.arrived(anna, Report.Switch(Report.What.HIDE, "a", true, "s")) }
        p.pass(HOUR)
        assertFalse(arrived.isCompleted)
        p.online()
        p.pass(0)
        assertTrue(arrived.isCompleted)
    }
}
