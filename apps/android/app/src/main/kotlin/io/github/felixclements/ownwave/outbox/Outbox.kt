package io.github.felixclements.ownwave.outbox

import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.auth.SessionState
import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.data.MOST_RETRY_AFTER_MS
import io.github.felixclements.ownwave.data.Pauses
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Sends entries to the server of a session, and to no other. */
interface Sender {
    /** One entry, or several listens. */
    suspend fun send(session: Session, entries: List<Entry>): Answer

    /** Whether the server understands the id and the time of a play: then it is done, and a 4xx is a no. */
    suspend fun knowsLatePlays(session: Session): Answer
}

/** Has Android start the app when it is gone. The last call counts. */
interface Waker {
    /** When there is a connection. */
    fun send()

    /** At this time, connection or not. */
    fun clean(atMs: Long)
    fun none()
}

/** What became of a choice or a report of [owner]: the server took it, or refused it for good. Told with a lock held: do not wait. */
class Answered(val owner: Owner, val report: Report, val accepted: Boolean)

/**
 * The one way out for likes, bans, hides, plays and listens (ADR 0014). An entry is on the disk before it
 * is sent, and goes when the server has given a final answer. Online that is at once. Otherwise it waits
 * for a connection, also when the app is gone ([Waker]).
 *
 * - There is one sender ([sending]), and it goes from the first entry to the last. Listens are the
 *   exception: they carry their own time, so all that wait go together, with the first of them.
 * - Entries belong to an [Owner]. Only their session sends them.
 * - [add] can be called from any thread, and does not wait for the disk.
 */
class Outbox(
    private val file: OutboxFile,
    private val scope: CoroutineScope,
    /** Runs one thing at a time, in the order it is given. */
    private val disk: CoroutineDispatcher,
    private val sessions: StateFlow<SessionState>,
    private val sender: Sender,
    /** Names the network that is there, or null without one. */
    private val network: StateFlow<Any?>,
    private val waker: Waker,
    private val now: () -> Long = System::currentTimeMillis,
    private val pauses: Pauses = Pauses(),
    private val onAnswered: (Answered) -> Unit = {},
) {
    private val lock = Any()
    private val _entries = MutableStateFlow<List<Entry>>(emptyList())

    /** All that wait, of every user, in order. */
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    private val _choices = MutableStateFlow(Choices())

    /** What waits of the user who is signed in. */
    val choices: StateFlow<Choices> = _choices.asStateFlow()

    private val loaded = CompletableDeferred<Unit>()
    private val notes = HashMap<String, String>()

    /** What is not on the disk yet. */
    private val put = LinkedHashMap<String, Entry>()
    private val gone = LinkedHashSet<String>()
    private val noted = HashMap<String, String?>()

    /** Made since the app was started, so a play among them is one of now for a while. */
    private val made = HashSet<String>()
    private var onTheWay: Set<String> = emptySet()

    /** Signed out by the user: nothing of it is kept, also not what the player still says. */
    private var ended: Session? = null

    private val sending = Mutex()

    /** The server does not know its token any more. */
    private var dead: Session? = null
    private var refusals = 0
    private var batch = MOST_LISTENS

    private val work = Channel<Unit>(Channel.CONFLATED)

    /** Counts what makes it worth trying again before a pause is over. */
    private val news = MutableStateFlow(0)

    private val session get() = (sessions.value as? SessionState.SignedIn)?.session

    init {
        scope.launch(disk) { load() }
        scope.launch {
            sessions.collect {
                choose()
                scope.launch(disk) { save() }
                onNews()
            }
        }
        scope.launch { network.collect { if (it != null) onNews() } }
        scope.launch { for (x in work) sendAll() }
    }

    // --- What waits ------------------------------------------------------------------------------

    /** Keeps [report], and sends it as soon as that is possible. */
    fun add(session: Session, report: Report) {
        val id = (report as? Report.Heard)?.listen?.id ?: UUID.randomUUID().toString()
        synchronized(lock) {
            if (session == ended) return
            made += id
            val entry = Entry(id, session.owner, now(), report)
            _entries.update { it + entry }
            put[id] = entry
            tidy()
        }
        work.trySend(Unit)
    }

    /** Returns when the server has the last word on this, or it was dropped. */
    suspend fun arrived(session: Session, switch: Report.Switch) {
        entries.first { all -> all.none { it.owner == session.owner && (it.report as? Report.Switch)?.topic == switch.topic } }
    }

    fun choicesOf(session: Session): Choices = synchronized(lock) { Choices.of(entries.value, session.owner) }

    /** Returns when what was saved is known. */
    suspend fun loaded() = loaded.await()

    /** Whether it waits for the server to be updated, see [knowsLate]. */
    fun waitsForUpdate(entry: Entry): Boolean = synchronized(lock) { entry.report is Report.Play && !isNew(entry) && knowsLate(entry.owner.server) == false }

    private fun load() {
        val saved = file.read()
        synchronized(lock) {
            saved.notes.forEach { (name, value) -> notes.putIfAbsent(name, value) }
            _entries.value = saved.entries + _entries.value
            tidy()
        }
        loaded.complete(Unit)
        work.trySend(Unit)
    }

    /** Puts [entry] where it was before, unless it was taken out meanwhile. */
    private fun change(entry: Entry) = synchronized(lock) {
        if (_entries.value.none { it.id == entry.id }) return
        _entries.update { all -> all.map { if (it.id == entry.id) entry else it } }
        put[entry.id] = entry
        tidy()
    }

    private fun drop(ids: Collection<String>) = synchronized(lock) {
        remove(ids.toSet())
        tidy()
    }

    /** Takes out what has a later one about the same thing, and what is too much. What is being sent stays as it is. */
    private fun tidy() {
        val topics = HashSet<Pair<Owner, Report.Topic>>()
        val old = _entries.value.asReversed().filter { it.report is Report.Switch && !topics.add(it.owner to it.report.topic) }
        remove(old.mapTo(HashSet()) { it.id } - onTheWay)
        val tooMany = _entries.value.size - MOST
        if (tooMany > 0) {
            // Statistics first, then the history. What the user chose is the last to go.
            val order = _entries.value.filter { it.id !in onTheWay }.sortedBy { if (it.report is Report.Heard) 0 else if (it.report is Report.Play) 1 else 2 }
            remove(order.take(tooMany).mapTo(HashSet()) { it.id })
        }
        choose()
        scope.launch(disk) { save() }
    }

    private fun remove(ids: Set<String>) {
        if (ids.isEmpty()) return
        _entries.update { all -> all.filter { it.id !in ids } }
        put.keys.removeAll(ids)
        made.removeAll(ids)
        gone += ids
    }

    private fun choose() = synchronized(lock) { _choices.value = Choices.of(_entries.value, session?.owner) }

    private fun note(name: String, value: String?) = synchronized(lock) {
        if (value == null) notes.remove(name) else notes[name] = value
        noted[name] = value
        scope.launch(disk) { save() }
    }

    private fun save() {
        val (put, gone, noted) = synchronized(lock) {
            Triple(put.values.toList(), gone.toList(), noted.toMap()).also {
                put.clear()
                gone.clear()
                noted.clear()
            }
        }
        if (put.isNotEmpty() || gone.isNotEmpty() || noted.isNotEmpty()) file.write(put, gone, noted)
        plan()
    }

    /** Everything until now is on the disk, and Android knows when to start the app. */
    private suspend fun saved() = withContext(disk) { save() }

    private fun plan() {
        if (!loaded.isCompleted || sessions.value is SessionState.Loading) return
        val owner = session?.owner
        val all = entries.value
        when {
            all.isEmpty() -> waker.none()
            all.any { it.owner == owner && !waitsForUpdate(it) } -> waker.send()
            // Nobody else will: the app may not be opened again.
            else -> waker.clean(maxOf(all.minOf { it.at } + KEEP_MS, (synchronized(lock) { notes[OLD] }?.toLongOrNull() ?: 0) + SURE_MS))
        }
    }

    // --- When to send ----------------------------------------------------------------------------

    private fun onNews() {
        news.update { it + 1 }
        work.trySend(Unit)
    }

    /** The user opened the app: a pause is over, unless the server asked for it. */
    fun hurry() = onNews()

    /** Tries now, for a job of Android. Returns whether something is left to send. */
    suspend fun flush(): Boolean {
        round()
        saved()
        val owner = session?.owner
        return entries.value.any { it.owner == owner && !waitsForUpdate(it) }
    }

    private suspend fun sendAll() {
        while (true) {
            val seen = news.value
            val pause = round() ?: return
            // Without a network there is nothing to try. Android says when there is one.
            val news = if (network.value == null) news.first { it != seen } else withTimeoutOrNull(pause) { news.first { it != seen } }
            if (news != null) pauses.reset()
        }
    }

    /**
     * The user signs out: sends what waits, for a short time, and then drops it. What the player says
     * after this is dropped too.
     */
    suspend fun signOut(session: Session) {
        withTimeoutOrNull(LAST_TRY_MS) { round() }
        synchronized(lock) {
            ended = session
            drop(_entries.value.filter { it.owner == session.owner }.map { it.id })
        }
        saved()
    }

    // --- Sending ---------------------------------------------------------------------------------

    /** Sends what can be sent. Returns how long to wait before the next try, or null when there is nothing to wait for. */
    private suspend fun round(): Long? = sending.withLock {
        loaded.await()
        val session = (sessions.first { it !is SessionState.Loading } as? SessionState.SignedIn)?.session
        dropOld()
        if (session == null || session == dead) return null
        toldToWait(session)?.let { return it }
        val held = HashSet<String>()
        var failures = 0
        while (true) {
            val step = next(session.owner, held) ?: break
            val answer = send(session, step, held)
            if (answer == Answer.SignedOut) {
                dead = session
                return null
            }
            // The answer still counts for what was sent. The rest is for when they are back.
            val stays = this.session == session
            when (answer) {
                Answer.Done, Answer.SignedOut -> {
                    failures = 0
                    refusals = 0
                    pauses.reset()
                }
                is Answer.Refused -> if (step.isNotEmpty() && ++refusals >= MOST_IN_A_ROW) return pauses.next()
                is Answer.Failed -> if (++failures >= MOST_IN_A_ROW) return pauses.next()
                is Answer.Wait -> {
                    val pause = maxOf(answer.ms ?: 0, pauses.next())
                    note(WAIT + session.owner.server, "${now() + pause}")
                    return pause
                }
                is Answer.None -> return if (stays) pauses.next() else null
            }
            if (!stays) return null
        }
        if (held.isEmpty()) null else pauses.next()
    }

    /** The next entries to send, or none of them to ask first whether the server knows late plays. Null at the end. */
    private fun next(owner: Owner, held: Set<String>): List<Entry>? = synchronized(lock) {
        for (entry in _entries.value) {
            if (entry.owner != owner || entry.about in held) continue
            when (entry.report) {
                is Report.Switch -> return listOf(entry)
                is Report.Heard -> return _entries.value.asSequence()
                    .filter { it.owner == owner && it.report is Report.Heard && it.about !in held }.take(batch).toList()
                is Report.Play -> {
                    if (isNew(entry)) return listOf(entry)
                    val knows = knowsLate(owner.server)
                    if (knows == true) return listOf(entry)
                    if (knows == null && QUESTION !in held) return emptyList()
                }
            }
        }
        null
    }

    /** Entries about the same song wait for each other. A listen is on its own. */
    private val Entry.about get() = when (report) {
        is Report.Switch -> report.trackId
        is Report.Play -> report.trackId
        is Report.Heard -> "listen $id"
    }

    /** A play that counts now, on any server. */
    private fun isNew(play: Entry) = play.id in made && !play.tried && now() - play.at in 0..NEW_MS

    private suspend fun send(session: Session, step: List<Entry>, held: MutableSet<String>): Answer {
        if (step.isEmpty()) return ask(session).also { if (it is Answer.Failed) held += QUESTION }
        val ids = step.mapTo(HashSet()) { it.id }
        val single = step.singleOrNull()
        synchronized(lock) {
            // The user can have changed their mind since.
            if (_entries.value.count { it.id in ids } != ids.size) return Answer.Done
            onTheWay = ids
            // On an old server it would count again.
            if (single?.report is Report.Play && knowsLate(session.owner.server) != true) change(single.copy(tried = true))
        }
        try {
            saved()
            val answer = sender.send(session, step)
            when {
                answer == Answer.Done || answer is Answer.Refused -> settle(step, answer == Answer.Done)
                single == null && answer is Answer.Failed -> batch = (step.size / 2).coerceAtLeast(1)
                answer is Answer.Failed -> {
                    held += single!!.about
                    failed(single, answer.code)
                }
                single?.report is Report.Play && (answer is Answer.Wait || answer == Answer.None(reached = false)) -> change(single)
            }
            if (answer == Answer.Done && step.first().report is Report.Heard) batch = (batch * 2).coerceAtMost(MOST_LISTENS)
            return answer
        } finally {
            synchronized(lock) {
                onTheWay = emptySet()
                tidy()
            }
        }
    }

    /** Nobody sees it gone before they are told what became of it, see [choicesOf]. */
    private fun settle(step: List<Entry>, accepted: Boolean) = synchronized(lock) {
        drop(step.map { it.id })
        step.forEach { onAnswered(Answered(it.owner, it.report, accepted)) }
    }

    /** Such as a like of a song that is no longer in the library. Only a 500 is about the entry: the others say that the server is not there. */
    private fun failed(entry: Entry, code: Int) {
        if (code != 500) return
        val now = now()
        val since = entry.failing
        when {
            since == null -> change(entry.copy(tried = entry.tried || entry.report is Report.Play, failing = now))
            now - since > GIVE_UP_MS -> settle(listOf(entry), accepted = false)
        }
    }

    // --- What the server knows and wants ---------------------------------------------------------

    /**
     * A server from before late plays counts each play when it arrives, so only a play of now goes there.
     * It is asked before late plays are sent: again after ten minutes, because it can be rolled back, and
     * after a no only the next day, because that is a 4xx. Null: it has to be asked.
     */
    private fun knowsLate(server: String): Boolean? = synchronized(lock) {
        val (knows, at) = notes[LATE + server]?.split(' ')?.takeIf { it.size == 2 } ?: return null
        val age = now() - (at.toLongOrNull() ?: return null)
        (knows == YES).takeIf { age in 0..if (it) YES_MS else NO_MS }
    }

    private suspend fun ask(session: Session): Answer = sender.knowsLatePlays(session).also { learned(session, it) }

    /** Downloads came to the server together with late plays, and ask the same. See [knowsLate]. */
    fun hasDownloads(server: String): Boolean? = knowsLate(server)

    /** What `/api/downloads/check` answered, to the downloads too. */
    fun learned(session: Session, answer: Answer) {
        val server = session.owner.server
        if (answer == Answer.Done) note(LATE + server, "$YES ${now()}")
        if (answer is Answer.Refused) {
            note(LATE + server, "$NO ${now()}")
            // It may have counted these already, and would do so again after an update.
            drop(entries.value.filter { it.owner == session.owner && it.report is Report.Play && it.tried }.map { it.id })
        }
    }

    /** What is left of the time the server asked for, also before a restart of the app. More than a day is a clock that was changed. */
    private fun toldToWait(session: Session): Long? =
        synchronized(lock) { notes[WAIT + session.owner.server] }?.toLongOrNull()?.minus(now())?.takeIf { it in 1..MOST_RETRY_AFTER_MS }

    /**
     * Drops what is older than the server takes. The clock of the phone can be wrong for a moment, so
     * they go when it says the same at least an hour later.
     */
    private fun dropOld() = synchronized(lock) {
        val now = now()
        val old = _entries.value.filter { now - it.at > KEEP_MS }.map { it.id }
        val since = notes[OLD]?.toLongOrNull()
        when {
            old.isEmpty() -> if (since != null) note(OLD, null)
            since == null || since > now -> note(OLD, "$now")
            now - since >= SURE_MS -> {
                drop(old)
                note(OLD, null)
            }
        }
    }

    companion object {
        /** All entries of all users: weeks of playing all day, in less than two megabytes. */
        const val MOST = 5_000

        /** The most listens that the server takes at once. */
        const val MOST_LISTENS = 100

        /** After so many failures in a row it is not the entry. */
        private const val MOST_IN_A_ROW = 3

        /** Until then a play counts as one of now. */
        private const val NEW_MS = 60_000L
        private const val KEEP_MS = 90 * 24 * 3_600_000L
        private const val SURE_MS = 3_600_000L
        private const val GIVE_UP_MS = 7 * 24 * 3_600_000L
        private const val LAST_TRY_MS = 5_000L
        private const val YES_MS = 600_000L
        private const val NO_MS = 24 * 3_600_000L

        private const val QUESTION = "?"
        private const val YES = "yes"
        private const val NO = "no"

        // Notes, the first two for each server.
        private const val LATE = "late "
        private const val WAIT = "wait "
        private const val OLD = "old"
    }
}
