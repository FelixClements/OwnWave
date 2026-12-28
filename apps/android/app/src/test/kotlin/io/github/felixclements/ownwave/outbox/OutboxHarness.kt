package io.github.felixclements.ownwave.outbox

import io.github.felixclements.ownwave.api.models.Listen
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.auth.SessionState
import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.data.Pauses
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import kotlin.coroutines.CoroutineContext

const val SECOND = 1_000L
const val MINUTE = 60 * SECOND
const val HOUR = 60 * MINUTE
const val DAY = 24 * HOUR

fun session(user: String, token: String = "token-$user", server: String = "https://ownwave.example/") =
    Session(server.toHttpUrl(), token, user, user, isAdmin = false)

val anna = session("anna")
val ben = session("ben")

/** Acts like the real one: a known id counts once, and one from before #200 counts every play, now. */
class FakeServer(private val now: () -> Long) : Sender {
    /** Whether it knows late plays (#200). */
    var knowsLate = true

    /** Answers instead of the usual one, the next first. */
    val instead = ArrayDeque<Answer>()

    /** Always these for reports about a song. */
    val always = HashMap<String, Answer>()
    var online = true

    /** The server did it, but the answer is lost. */
    var loseAnswers = 0
    var gate: CompletableDeferred<Unit>? = null

    /** How often the app tried to reach it. */
    var tries = 0

    /** Every request that reached it: "like a", "unlike a", "play a", "2 listens", "ask". */
    val requests = mutableListOf<String>()
    val users = mutableListOf<String>()

    /** What it has stored: plays with their time, by who. */
    val plays = mutableListOf<Triple<String, String, Long>>()
    private val playIds = HashSet<String>()
    val listens = LinkedHashSet<String>()

    /** What is on: "like a", "ban a", "hide s a". */
    val on = LinkedHashSet<String>()

    /** What was done, without repeats of a play. */
    val done = mutableListOf<String>()
    var atOnce = 0
    var mostAtOnce = 0

    private suspend fun request(name: String, session: Session, about: String?, store: () -> Unit): Answer {
        tries++
        if (online) {
            requests += name
            users += session.token
        }
        atOnce++
        mostAtOnce = maxOf(mostAtOnce, atOnce)
        try {
            gate?.await()
            if (!online) return Answer.None(reached = false)
            instead.removeFirstOrNull()?.let { if (it != Answer.Done) return it }
            always[about]?.let { return it }
            store()
            if (loseAnswers > 0) {
                loseAnswers--
                return Answer.None(reached = true)
            }
            return Answer.Done
        } finally {
            atOnce--
        }
    }

    override suspend fun send(session: Session, entries: List<Entry>): Answer = when (val report = entries.first().report) {
        is Report.Switch -> request(name(report), session, report.trackId) {
            val what = name(report.copy(on = true))
            if (report.on) on += what else on -= what
            done += name(report)
        }
        is Report.Play -> request("play ${report.trackId}", session, report.trackId) {
            val entry = entries.single()
            if (!knowsLate) {
                plays += Triple(session.userId, report.trackId, now())
                done += "play ${report.trackId}"
            } else if (playIds.add(entry.id)) {
                plays += Triple(session.userId, report.trackId, entry.at)
                done += "play ${report.trackId}"
            }
        }
        is Report.Heard -> request("${entries.size} listens", session, entries.firstOrNull { "listen ${it.id}" in always }?.let { "listen ${it.id}" }) {
            listens += entries.map { it.id }
        }
    }

    override suspend fun knowsLatePlays(session: Session): Answer = request("ask", session, "ask") {}
        .let { if (it == Answer.Done && !knowsLate) Answer.Refused(404) else it }

    private fun name(s: Report.Switch) = when (s.what) {
        Report.What.LIKE -> if (s.on) "like ${s.trackId}" else "unlike ${s.trackId}"
        Report.What.BAN -> if (s.on) "ban ${s.trackId}" else "allow ${s.trackId}"
        Report.What.HIDE -> if (s.on) "hide ${s.stationId} ${s.trackId}" else "show ${s.stationId} ${s.trackId}"
    }
}

/** A phone with an app that can be killed and started again, on a disk and a network. */
@OptIn(ExperimentalCoroutinesApi::class)
class Phone(private val test: TestScope, private val file: File, signedIn: Session? = anna) {
    /** How far the clock of the phone is off. */
    var clockOff = 0L
    val sessions = MutableStateFlow(state(signedIn))
    val network = MutableStateFlow<Any?>("wifi")

    fun trueNow() = START + test.currentTime
    val server = FakeServer(::trueNow)

    /** What the app asked Android to wake it for. */
    val jobs = mutableListOf<String>()
    private val waker = object : Waker {
        override fun send() = plan("send")
        override fun clean(atMs: Long) = plan("clean ${(atMs - START) / HOUR}h")
        override fun none() = plan("none")
        private fun plan(what: String) {
            if (jobs.lastOrNull() != what) jobs += what
        }
    }

    private lateinit var scope: CoroutineScope
    lateinit var outbox: Outbox
        private set
    val answered = mutableListOf<Answered>()

    init {
        start()
    }

    fun start() {
        val dispatcher = StandardTestDispatcher(test.testScheduler)
        scope = CoroutineScope(test.backgroundScope.coroutineContext + dispatcher + Job(test.backgroundScope.coroutineContext[Job]))
        val disk = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (diskStuck) stuck += block else dispatcher.dispatch(context, block)
            }
        }
        outbox = Outbox(OutboxFile(file), scope, disk, sessions, server, network, waker, { trueNow() + clockOff }, Pauses { 1.0 }) { answered += it }
    }

    /** The process is gone, without a word. */
    fun kill() = scope.cancel()

    fun restart() {
        kill()
        start()
    }

    /** The disk takes its time, while everything else goes on. */
    private var diskStuck = false
    private val stuck = mutableListOf<Runnable>()

    fun stickDisk() {
        diskStuck = true
    }

    fun freeDisk() {
        diskStuck = false
        stuck.forEach(Runnable::run)
        stuck.clear()
    }

    fun signIn(session: Session?) {
        sessions.value = state(session)
    }

    fun offline() {
        network.value = null
        server.online = false
    }

    fun online(network: String = "wifi") {
        server.online = true
        this.network.value = network
    }

    fun pass(ms: Long) {
        test.testScheduler.advanceTimeBy(ms)
        test.testScheduler.runCurrent()
    }

    fun like(track: String, on: Boolean = true, by: Session = anna) = outbox.add(by, Report.Switch(Report.What.LIKE, track, on))
    fun ban(track: String, on: Boolean = true, by: Session = anna) = outbox.add(by, Report.Switch(Report.What.BAN, track, on))
    fun hide(station: String, track: String, on: Boolean = true) = outbox.add(anna, Report.Switch(Report.What.HIDE, track, on, station))
    fun play(track: String, by: Session = anna) = outbox.add(by, Report.Play(track, "s"))
    fun listen(id: String, track: String = "a", by: Session = anna) = outbox.add(by, Report.Heard(listenOf(id, track)))

    val waiting get() = outbox.entries.value.map { it.report }

    companion object {
        const val START = 1_800_000_000_000
        private fun state(session: Session?) = session?.let(SessionState::SignedIn) ?: SessionState.SignedOut
    }
}

fun listenOf(id: String, track: String = "a") = Listen(
    id = id,
    trackId = track,
    startedAt = Instant.ofEpochMilli(Phone.START).atOffset(ZoneOffset.UTC),
    secondsHeard = 12.5,
    endReason = Listen.EndReason.NEXT,
    fromType = "station",
    fromId = "s",
)
