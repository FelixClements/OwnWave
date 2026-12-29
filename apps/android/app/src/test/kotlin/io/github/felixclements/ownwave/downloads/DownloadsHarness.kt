package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.api.models.CheckedDownload
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.auth.SessionState
import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.data.FileAnswer
import io.github.felixclements.ownwave.data.Net
import io.github.felixclements.ownwave.data.Pauses
import io.github.felixclements.ownwave.outbox.DAY
import io.github.felixclements.ownwave.outbox.MINUTE
import io.github.felixclements.ownwave.outbox.Phone.Companion.START
import io.github.felixclements.ownwave.outbox.Report
import io.github.felixclements.ownwave.outbox.SECOND
import io.github.felixclements.ownwave.outbox.anna
import io.github.felixclements.ownwave.outbox.owner
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

const val MB = 1024 * 1024
const val GB = 1024L * MB

fun song(id: String) = Song(id, "Song $id", releaseId = "r-$id")
fun songs(vararg ids: String) = ids.map(::song)
fun station(id: String) = Source.station(id)

/** A file as the server has it: random bytes, so that no part of one is a part of another. */
class Sound(size: Int, seed: Int, val version: String = "v$seed") {
    val bytes = Random(seed).nextBytes(size)
    val etag = "\"e$seed-$size\""
}

/** Acts like the server of #200, with a connection that has a speed and can break. */
class FakeDownloads(private val now: () -> Long) : DownloadServer {
    val sounds = LinkedHashMap<String, Sound>()
    private var seeds = 0

    /** From before #200. */
    var isOld = false
    var online = true

    /** Answers for a song instead of the usual one, the next first, and those for every song. */
    val instead = HashMap<String, ArrayDeque<FileAnswer>>()
    val always = HashMap<String, FileAnswer>()
    var forAll: FileAnswer? = null

    /** The same for the check and the list of banned songs. */
    var checks: Answer? = null
    var bans: Answer? = null

    /** The connection breaks after so many bytes of an answer. */
    val cuts = HashMap<String, ArrayDeque<Int>>()

    /** It answers a part with the whole file. */
    var ignoresParts = false
    var bytesPerMs = MB / 10

    val banned = HashSet<String>()

    /** What it was asked: "a", "a from 1048576", "check 2", "bans", "cover a". */
    val requests = mutableListOf<String>()
    val times = mutableListOf<Long>()
    val tokens = mutableListOf<String>()
    val files get() = requests.filter { it != "bans" && !it.startsWith("check ") && !it.startsWith("cover ") }
    var tries = 0
    var atOnce = 0
    var mostAtOnce = 0

    /** Called with the song and how much of the answer was read. */
    var onRead: (String, Int) -> Unit = { _, _ -> }

    fun has(vararg ids: String, size: Int = 10_000) = ids.forEach { sounds[it] = Sound(size, ++seeds) }

    private fun asked(what: String, session: Session): Boolean {
        tries++
        if (!online) return false
        requests += what
        times += now()
        tokens += session.token
        return true
    }

    private inner class Sent(override val answer: FileAnswer, private val id: String, private val bytes: ByteArray) : DownloadServer.Incoming {
        private var at = 0
        private val cut = if (bytes.isEmpty()) null else cuts[id]?.removeFirstOrNull()

        override suspend fun read(buffer: ByteArray): Int {
            if (!online || (cut != null && at >= cut)) throw IOException("cut")
            if (at == bytes.size) return -1
            val size = minOf(buffer.size, bytes.size - at, cut?.minus(at) ?: Int.MAX_VALUE)
            delay((size / bytesPerMs).toLong().coerceAtLeast(1))
            if (!online) throw IOException("cut")
            bytes.copyInto(buffer, 0, at, at + size)
            at += size
            onRead(id, at)
            return size
        }

        override fun close() {
            atOnce--
        }
    }

    override suspend fun open(session: Session, trackId: String, quality: String, from: From?): DownloadServer.Incoming {
        atOnce++
        mostAtOnce = maxOf(mostAtOnce, atOnce)
        fun only(answer: FileAnswer) = Sent(answer, trackId, ByteArray(0))
        if (!asked(if (from == null) trackId else "$trackId from ${from.at}", session)) return only(FileAnswer.Other(Answer.None(reached = false)))
        delay(10)
        val sound = sounds["$trackId $quality"] ?: sounds[trackId]
        (instead[trackId]?.removeFirstOrNull() ?: always[trackId] ?: forAll)?.let { return only(it) }
        return when {
            isOld -> only(FileAnswer.TooOld)
            sound == null -> only(FileAnswer.Gone)
            from == null || ignoresParts -> Sent(FileAnswer.Whole(sound.etag, sound.bytes.size.toLong(), sound.version), trackId, sound.bytes)
            from.part.etag != sound.etag -> only(FileAnswer.Another)
            else -> Sent(FileAnswer.Rest(sound.version), trackId, sound.bytes.copyOfRange(from.at.toInt(), sound.bytes.size))
        }
    }

    override suspend fun check(session: Session, tracks: List<Pair<String, String?>>): Said<List<CheckedDownload>> {
        check(tracks.size <= DownloadServer.MOST_CHECKED)
        if (!asked("check ${tracks.size}", session)) return Said(Answer.None(reached = false))
        delay(10)
        checks?.let { return Said(it) }
        if (isOld) return Said(Answer.Refused(404))
        return Said(Answer.Done, tracks.map { (id, version) ->
            val sound = sounds[id]
            when {
                sound == null -> CheckedDownload(id, CheckedDownload.State.GONE)
                version != null && version.substringBefore('+') != sound.version.substringBefore('+') -> CheckedDownload(id, CheckedDownload.State.CHANGED)
                else -> CheckedDownload(id, CheckedDownload.State.THERE, version?.let { sound.version })
            }
        })
    }

    override suspend fun bans(session: Session): Said<Set<String>> {
        if (!asked("bans", session)) return Said(Answer.None(reached = false))
        bans?.let { return Said(it) }
        return Said(Answer.Done, banned.toSet())
    }

    override suspend fun cover(session: Session, trackId: String): Said<ByteArray> {
        if (!asked("cover $trackId", session)) return Said(Answer.None(reached = false))
        return Said(Answer.Done, ByteArray(100))
    }
}

/** A phone with a disk, a network and an Android that starts jobs, whose app can be killed and started again. */
@OptIn(ExperimentalCoroutinesApi::class)
class DownloadPhone(private val test: TestScope, val root: File, signedIn: Session? = anna, lists: ((() -> Long) -> ListServer)? = null) {
    var clockOff = 0L
    val sessions = MutableStateFlow(state(signedIn))
    val settings = MutableStateFlow<DownloadSettings?>(DownloadSettings())
    val wifi = Net(1, metered = false, roaming = false)
    val mobile = Net(2, metered = true, roaming = false)
    val network = MutableStateFlow<Net?>(wifi)
    fun trueNow() = START + test.currentTime
    val server = FakeDownloads(::trueNow)

    /** What is on the disk without the downloads. */
    var room = 100 * GB
    val told = mutableListOf<DownloadNotice>()

    private val listServer = lists?.invoke(::trueNow)

    // --- The outbox ---

    /** The likes and hides that wait, and the plays, by station. */
    val waiting = MutableStateFlow(Chosen())
    val chosen = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val known = HashMap<String, Boolean>()
    private val outbox = object : OutboxKnows {
        override val changes get() = merge(chosen, waiting)
        override suspend fun bansOf(session: Session) = chosen.value
        override suspend fun chosenOf(session: Session) = Chosen(
            chosen.value.entries.fold(waiting.value.choices) { all, (id, on) -> all.with(Report.Topic(Report.What.BAN, id, null), on) },
            waiting.value.plays,
        )
        override fun hasDownloads(server: String) = known[server]
        override fun learned(session: Session, answer: Answer) {
            if (answer == Answer.Done) known[session.owner.server] = true
            if (answer is Answer.Refused) known[session.owner.server] = false
        }
    }

    /** What the player would go on with. */
    var resumes = emptySet<String>()

    // --- Android ---

    /** When the job may start. Null: there is none. */
    var jobAt: Long? = null
        private set
    private var jobWifiOnly = true
    private var backoff = 0
    private var running: Job? = null

    /** How often Android woke the app. */
    var starts = 0
        private set

    /** How often Android was asked for a job that starts now. Each ends the one before, also when that runs. */
    var asks = 0
        private set

    private val waker = object : DownloadWaker {
        private var planned: Pair<Long, Boolean>? = null
        override fun now(wifiOnly: Boolean, again: Boolean) = plan(0, wifiOnly, again)
        override fun at(atMs: Long, wifiOnly: Boolean) = plan(atMs, wifiOnly, again = false)
        override fun none() {
            signs.trySend(Unit)
            jobAt = null
            planned = null
        }

        private fun plan(at: Long, wifiOnly: Boolean, again: Boolean) {
            if (planned == at to wifiOnly && !again) return
            planned = at to wifiOnly
            if (at == 0L) asks++
            backoff = 0
            signs.trySend(Unit)
            jobAt = at - clockOff
            jobWifiOnly = wifiOnly
        }
    }

    /** Something may be different for the job. */
    private val signs = Channel<Unit>(Channel.CONFLATED)

    private fun fits(net: Net?) = net != null && if (jobWifiOnly) !net.metered else !net.roaming

    init {
        test.backgroundScope.launch {
            while (true) {
                withTimeoutOrNull(jobAt?.minus(trueNow())?.takeIf { running == null && it > 0 } ?: Long.MAX_VALUE) { signs.receive() }
                val now = running
                val at = jobAt
                if (now != null && !fits(network.value)) {
                    endJob()
                } else if (now == null && at != null && at <= trueNow() && fits(network.value) && scope.coroutineContext[Job]!!.isActive) {
                    starts++
                    running = scope.launch {
                        val again = downloads.run()
                        if (again) later() else jobAt = null
                        delay(SECOND)
                        running = null
                        downloads.ended(again)
                        signs.trySend(Unit)
                    }
                }
            }
        }
    }

    private fun later() {
        jobAt = trueNow() + ((5 * MINUTE) shl backoff++).coerceAtMost(300 * MINUTE)
    }

    // --- The app ---

    private lateinit var scope: CoroutineScope
    lateinit var downloads: Downloads
        private set

    init {
        start()
        test.backgroundScope.launch { network.collect { signs.trySend(Unit) } }
    }

    fun start() {
        signs.trySend(Unit)
        val dispatcher = StandardTestDispatcher(test.testScheduler)
        scope = CoroutineScope(test.backgroundScope.coroutineContext + dispatcher + Job(test.backgroundScope.coroutineContext[Job]))
        val disk = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (diskStuck) stuck += { dispatcher.dispatch(context, block) } else dispatcher.dispatch(context, block)
            }
        }
        downloads = Downloads(
            root, scope, disk = disk, io = dispatcher, sessions, settings, network, server, outbox, waker,
            tell = { told += it }, now = { trueNow() + clockOff }, pauses = Pauses(2_000, 60_000) { 1.0 },
            free = { if (room > 50 * GB) room else room - root.walkBottomUp().filter { it.isFile }.sumOf { it.length() } },
            resumes = { resumes },
            refresh = listServer?.let { ListRefresh(it) { trueNow() + clockOff } },
        )
    }

    /** The disk takes its time, while everything else goes on. */
    private var diskStuck = false
    private val stuck = mutableListOf<() -> Unit>()

    fun stickDisk() {
        diskStuck = true
    }

    fun freeDisk() {
        diskStuck = false
        stuck.forEach { it() }
        stuck.clear()
        pass(1)
    }

    /** Android ends the job, which it can at any time. The app stays. */
    fun endJob() {
        running!!.cancel()
        running = null
        later()
        downloads.ended(again = true)
        signs.trySend(Unit)
    }

    /** The process is gone, without a word. Android starts a job that ran again. */
    fun kill() {
        scope.cancel()
        if (running != null) jobAt = trueNow()
        running = null
    }

    fun restart() {
        kill()
        start()
        pass(1)
    }

    fun signIn(session: Session?) {
        sessions.value = state(session)
        pass(1)
    }

    fun pass(ms: Long) {
        test.testScheduler.advanceTimeBy(ms)
        test.testScheduler.runCurrent()
    }

    /** Waits for [Downloads], which wait for nobody else here. */
    fun <T> wait(block: suspend Downloads.() -> T): T {
        var result: Result<T>? = null
        scope.launch { result = runCatching { downloads.block() } }
        pass(0)
        return result!!.getOrThrow()
    }

    /** The same for what takes some time. */
    fun <T> takes(block: suspend () -> T): T {
        var result: Result<T>? = null
        scope.launch { result = runCatching { block() } }
        while (true) result?.let { return it.getOrThrow() } ?: pass(100)
    }

    /** Something that happens while something else waits. */
    fun sideways(block: suspend () -> Unit) {
        scope.launch { block() }
    }

    fun put(source: Source, vararg ids: String, by: Session = anna) = wait { change(by) { put(source, songs(*ids)) } }
    fun remove(source: Source) = wait { change(anna) { remove(source) } }

    // --- What came of it ---

    val shelf get() = downloads.state.value.shelf
    val status get() = downloads.state.value.status
    val here get() = shelf.songs.values.filter { it.file != null }.map { it.id }

    fun bytesOf(id: String): ByteArray? = wait { fileOf(id) }?.also { check(downloads.isWhole(it)) }?.file?.readBytes()

    /** The files of songs on the disk, of everybody. */
    val onDisk get() = root.walk().filter { it.isFile && !it.name.startsWith("list") && !it.name.startsWith("cover") }.toList()

    /** Everything that is wanted is here, byte by byte, and nothing else is. */
    fun assertAllHere(vararg ids: String) {
        for (id in ids) check(bytesOf(id)?.contentEquals(server.sounds.getValue(id).bytes) == true) { "$id is not here as the server has it: ${shelf.songs[id]}" }
        check(here.toSet() == ids.toSet()) { "here: $here" }
        check(onDisk.size == ids.size) { "on the disk: $onDisk" }
    }

    companion object {
        fun state(session: Session?) = session?.let(SessionState::SignedIn) ?: SessionState.SignedOut
        const val LONG = DAY - 1
    }
}
