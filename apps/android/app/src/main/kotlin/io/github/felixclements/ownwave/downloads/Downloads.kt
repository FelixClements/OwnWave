package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.api.models.CheckedDownload
import io.github.felixclements.ownwave.api.models.Quality
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.auth.SessionState
import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.data.FileAnswer
import io.github.felixclements.ownwave.data.MOST_RETRY_AFTER_MS
import io.github.felixclements.ownwave.data.Net
import io.github.felixclements.ownwave.data.Pauses
import io.github.felixclements.ownwave.outbox.Owner
import io.github.felixclements.ownwave.outbox.owner
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32

data class DownloadSettings(val wifiOnly: Boolean = true, val quality: Quality = Quality.HIGH)

/** Has Android start the app for [Downloads.run]. The last call counts. */
interface DownloadWaker {
    /** As soon as there is a network that may be used. [again]: also when that was asked before, and is in a pause. */
    fun now(wifiOnly: Boolean, again: Boolean)

    /** At this time, or later. */
    fun at(atMs: Long, wifiOnly: Boolean)
    fun none()
}

/** What the downloads and the outbox know together. */
interface OutboxKnows {
    /** Emits when [bansOf] may have changed. */
    val changes: Flow<*>

    /** The bans, and those that were taken back, that the server does not know yet. */
    suspend fun bansOf(session: Session): Map<String, Boolean>

    /** Whether the server has downloads, which came together with late plays. Null: it has to be asked. */
    fun hasDownloads(server: String): Boolean?
    fun learned(session: Session, answer: Answer)
}

enum class DownloadStatus {
    /** All that can be here is here. */
    IDLE, RUNNING, PAUSED,

    /** For Wi-Fi, or any network. */
    WAITS,

    /** Less than 500 MB would be left. */
    FULL,

    /** The server cannot be reached, or fails. */
    AWAY,

    /** The server is from before downloads. */
    TOO_OLD,
}

data class DownloadsState(
    /** Whose downloads these are. Null: nobody is signed in, or they are not read yet. */
    val owner: Owner? = null,
    val shelf: Shelf = Shelf(),
    val status: DownloadStatus = DownloadStatus.IDLE,
    /** What the downloads of other users on this phone take. */
    val others: Long = 0,
) {
    /** What the songs and their covers take. */
    val used: Long by lazy { shelf.songs.values.sumOf { it.file?.size ?: 0 } + shelf.covers.values.sum() }
}

/** Songs that are here, of those that are wanted. */
data class DownloadProgress(val done: Int = 0, val total: Int = 0)

enum class DownloadNotice {
    /** Stopped, because there is too little space. */
    FULL,

    /** The list was damaged beyond repair. */
    LOST,
}

/**
 * The songs on the phone (ADR 0014). Pages say which stations and lists are wanted ([change]), and this
 * keeps one file for each of their songs: it downloads what is missing, removes what no list wants, and
 * asks once a day what changed. The player asks for a file ([fileOf]).
 *
 * - All of it is in a [Shelf] in memory, and each change is a line on the disk ([DownloadsFile]). A file
 *   counts only when the line that names it is there, and files that no line names are removed.
 * - It works only in [run], which Android calls through a job. [DownloadWaker] says when, by what is on
 *   the shelf: so nothing is forgotten when the app is killed.
 * - Every user has a folder of their own ([Owner]). To remove everything it gets another name first, so
 *   that is done at once also when the app is killed right after.
 */
class Downloads(
    private val root: File,
    private val scope: CoroutineScope,
    /** Runs one thing at a time, in the order it is given. */
    private val disk: CoroutineDispatcher,
    private val io: CoroutineDispatcher,
    private val sessions: StateFlow<SessionState>,
    /** Null until they were read. */
    private val settings: StateFlow<DownloadSettings?>,
    private val network: StateFlow<Net?>,
    private val server: DownloadServer,
    private val outbox: OutboxKnows,
    private val waker: DownloadWaker,
    private val tell: (DownloadNotice) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val pauses: Pauses = Pauses(firstMs = 2_000, mostMs = 60_000),
    private val free: (File) -> Long = File::getUsableSpace,
) {
    /** The downloads of [session], while it is signed in. */
    private class Opened(val session: Session, val dir: File) {
        val file = DownloadsFile(File(dir, LIST))

        /** The last one, also after they were closed: a late change must not write that there is nothing. */
        var shelf = Shelf()

        /** What is not on the disk yet, and the files that go when it is. */
        val changes = ArrayList<DownloadChange>()
        val unused = ArrayList<String>()

        /** Everything was removed. */
        var closed = false
    }

    private val lock = Any()
    private var opened: Opened? = null
    private val _state = MutableStateFlow(DownloadsState())
    val state: StateFlow<DownloadsState> = _state.asStateFlow()
    private val _progress = MutableStateFlow(DownloadProgress())
    val progress: StateFlow<DownloadProgress> = _progress.asStateFlow()

    /** The last session that [opened] was changed for. */
    private val settled = MutableStateFlow<SessionState>(SessionState.Loading)

    /** Signed out by the user, or its token is over: nothing is downloaded for it any more. */
    private var ended: Session? = null
    private var dead: Session? = null

    /** The player needs the connection for itself. */
    private val streaming = MutableStateFlow(false)

    // --- While it runs, under the lock ---

    private val runs = Mutex()
    private var isRunning = false

    /** Something came that should not wait for the next try. */
    private var hurried = false

    /** The setting that the job was planned with. */
    private var ranWifiOnly: Boolean? = null

    /** The server could not be reached: Android tries again, with pauses that grow. */
    private var isAway = false
    private var stop: Stop? = null
    private val transfers = HashMap<String, Job>()

    /** Bytes that are still to come. */
    private val reserved = HashMap<String, Long>()

    /** Songs that wait for a moment. */
    private val notBefore = HashMap<String, Long>()
    private val tries = HashMap<String, Int>()
    private val maybeGone = LinkedHashSet<String>()
    private var failures = 0
    private var refusals = 0
    private var longWaits = 0
    private var holds = 0
    private var movedAt = 0L

    /** Counts what can give a worker something to do. */
    private val news = MutableStateFlow(0)

    private enum class Stop {
        /** The rest is for the time that the shelf says. */
        LATER,

        /** The server or the network is not there. */
        AGAIN,
    }

    private val shelf get() = _state.value.shelf

    init {
        scope.launch(io) { root.listFiles { it -> it.name.startsWith(GONE) }?.forEach { it.deleteRecursively() } }
        scope.launch {
            sessions.collect { state ->
                settle((state as? SessionState.SignedIn)?.session)
                settled.value = state
                synchronized(lock) { plan() }
            }
        }
        scope.launch { outbox.changes.collect { chosenBans() } }
        scope.launch { network.collect { synchronized(lock) { showStatus() } } }
        scope.launch {
            var before: DownloadSettings? = null
            settings.filterNotNull().collect {
                if (before != null && before?.wifiOnly != it.wifiOnly) hurry() else synchronized(lock) { plan() }
                before = it
                notifyNews()
            }
        }
    }

    // --- Whose they are --------------------------------------------------------------------------

    private suspend fun settle(session: Session?) {
        val wanted = synchronized(lock) { session?.takeIf { it != ended } }
        val before = synchronized(lock) { opened }
        if (wanted != null && before?.session == wanted) return
        close()
        if (wanted != null) open(wanted)
    }

    private fun close() = synchronized(lock) {
        opened = null
        transfers.values.forEach { it.cancel() }
        _state.update { DownloadsState() }
        notifyNews()
        plan()
    }

    private suspend fun open(session: Session) {
        val o = Opened(session, dirOf(session.owner))
        val read = withContext(disk) {
            if (!o.dir.isDirectory && !o.dir.mkdirs()) null else try {
                o.file.read()
            } catch (_: IOException) {
                // Nothing is removed for a disk that does not answer now.
                null
            }
        } ?: return
        val (mended, unknown, lost) = withContext(disk) { mend(o.dir, read) }
        synchronized(lock) {
            // Somebody else can be there by now.
            if (session == ended || (sessions.value as? SessionState.SignedIn)?.session != session) return
            opened = o
            o.shelf = read.shelf
            _state.value = DownloadsState(session.owner, read.shelf)
            commit(mended)
            o.unused += unknown
            showStatus()
        }
        saved(o)
        chosenBans()
        if (lost) tell(DownloadNotice.LOST)
        scope.launch(io) { countOthers(o) }
    }

    /** What the list says and what is there can differ: the app was killed, a file was deleted or damaged. */
    private fun mend(dir: File, read: DownloadsFile.Read): Triple<DownloadChange, List<String>, Boolean> {
        val shelf = read.shelf
        val there = dir.list().orEmpty().toHashSet().apply { removeAll { it.startsWith(LIST) } }
        fun whole(file: Kept) = file.name in there && File(dir, file.name).length() == file.size
        val songs = HashMap<String, DownloadedSong>()
        for (song in shelf.songs.values) {
            val file = song.file
            val part = song.part
            val noFile = file != null && !whole(file)
            val noPart = part != null && part.name !in there
            if (noFile || noPart) songs[song.id] = song.copy(file = if (noFile) null else file, part = if (noPart) null else part)
        }
        // Lines that were damaged: a song that no list has, and one that only its list knows.
        val listed = shelf.lists.values.flatMapTo(HashSet()) { it.songs }
        for (id in listed) if (id !in shelf.songs) songs[id] = DownloadedSong(Song(id, title = ""))
        val unlisted = shelf.songs.keys - listed
        val lists = if (unlisted.isEmpty()) emptyList() else {
            val before = shelf.lists[DownloadList.keyOf(Recovered)]?.songs.orEmpty()
            listOf(DownloadList(Recovered, before + unlisted))
        }
        val covers = shelf.covers.filter { (key, size) -> size > 0 && coverName(key) !in there }.mapValues { null }
        val known = shelf.songs.values.flatMapTo(HashSet()) { listOfNotNull(it.file?.name, it.part?.name) }
        shelf.covers.keys.mapTo(known, ::coverName)
        val unknown = there.filter { it !in known }
        return Triple(DownloadChange(songs = songs.values, lists = lists, covers = covers), unknown, read.damaged && shelf.lists.isEmpty() && unknown.isNotEmpty())
    }

    private fun dirOf(owner: Owner): File {
        val hash = MessageDigest.getInstance("SHA-256").digest("${owner.server}\n${owner.userId}".toByteArray())
        return File(root, hash.take(16).joinToString("") { "%02x".format(it) })
    }

    private fun countOthers(o: Opened) {
        val bytes = otherDirs(o).sumOf { dir -> dir.listFiles().orEmpty().sumOf { it.length() } }
        synchronized(lock) { if (opened === o) _state.update { it.copy(others = bytes) } }
    }

    private fun otherDirs(o: Opened) = root.listFiles { it -> it != o.dir && !it.name.startsWith(GONE) }.orEmpty()

    /** Returns when the downloads of who is signed in are known. */
    private suspend fun ready() {
        settled.first { it !is SessionState.Loading && it == sessions.value }
    }

    // --- What the pages ask ----------------------------------------------------------------------

    class Edit {
        internal val lists = LinkedHashMap<String, Pair<DownloadList, List<Song>>>()
        internal val gone = HashSet<String>()

        /** Keeps [songs], in this order, for a station or a list. They take the place of those it had. */
        fun put(source: Source, songs: List<Song>) {
            val list = DownloadList(source, songs.map { it.id }.distinct())
            gone -= list.key
            lists[list.key] = list to songs
        }

        /** The songs go, unless another list has them too. */
        fun remove(source: Source) {
            val key = DownloadList.keyOf(source)
            lists -= key
            gone += key
        }
    }

    /**
     * Changes which lists are kept, all in one: a song that moves from one to another keeps its file.
     * Returns when it is on the disk. False: [session] is no longer signed in.
     */
    suspend fun change(session: Session, edit: Edit.() -> Unit): Boolean {
        ready()
        val asked = Edit().apply(edit)
        val bans = outbox.bansOf(session)
        val o = withContext(disk) {
            synchronized(lock) {
                val o = opened?.takeIf { it.session == session } ?: return@synchronized null
                val songs = LinkedHashMap<String, DownloadedSong>()
                for ((_, all) in asked.lists.values) for (song in all) {
                    // Only what tells about the song, and nothing of its place in a queue.
                    val told = song.copy(row = song.id, round = 0, key = null, similar = false)
                    val known = shelf.songs[song.id]
                    val next = (known ?: DownloadedSong(told)).copy(song = told).banned(bans[song.id] ?: song.banned)
                    if (next != known) songs[song.id] = next
                }
                commit(without(asked.gone, DownloadChange(songs = songs.values, lists = asked.lists.values.map { it.first })), plans = false)
                // With the same lock: the job can start at once, and would take this for news.
                hurry()
                o
            }
        } ?: return false
        saved(o)
        return true
    }

    /** [change] without these lists, and without the songs and covers that nothing wants after it. */
    private fun without(goneLists: Set<String>, change: DownloadChange, goneSongs: Set<String> = emptySet()): DownloadChange {
        val next = shelf + change.copy(goneLists = goneLists)
        val listed = next.lists.values.flatMapTo(HashSet()) { it.songs }
        val gone = next.songs.keys.filter { it !in listed || it in goneSongs }.toSet()
        val covers = next.songs.values.filter { it.id !in gone }.mapTo(HashSet()) { it.cover }
        return change.copy(goneLists = goneLists, goneSongs = gone, covers = change.covers + (next.covers.keys - covers).associateWith { null })
    }

    /** Stops until [resume], also after a restart. What is here stays, and plays. */
    fun pause() = synchronized(lock) {
        commit(DownloadChange(notes = mapOf(PAUSED to "1")))
        stopRun(Stop.LATER)
        plan()
    }

    fun resume() = synchronized(lock) {
        commit(DownloadChange(notes = mapOf(PAUSED to null)), plans = false)
        hurry()
    }

    /** The user wants these again that failed, or all that did. */
    fun retry(ids: Set<String>? = null) = synchronized(lock) {
        val again = shelf.songs.values.filter { (ids == null || it.id in ids) && (it.refused || it.later != null) }
        commit(DownloadChange(songs = again.map { it.copy(refused = false, later = null, failures = 0) }), plans = false)
        hurry()
    }

    /** All downloads of who is signed in, and what they were for. */
    suspend fun removeAll() {
        val session = synchronized(lock) { opened?.session } ?: return
        remove(session.owner)
        synchronized(lock) {
            if (opened?.session != session) return
            opened = null
        }
        _state.update { DownloadsState() }
        open(session)
    }

    /** The downloads of other users: they are not here to do it. */
    suspend fun removeOthers() {
        val o = synchronized(lock) { opened } ?: return
        withContext(disk) { otherDirs(o).forEach(::putAway) }
        withContext(io) { deleteGone() }
        countOthers(o)
    }

    /** The user signs out: nothing of theirs stays. */
    suspend fun signOut(session: Session) {
        synchronized(lock) { ended = session }
        remove(session.owner)
        close()
    }

    private suspend fun remove(owner: Owner) {
        withContext(disk) {
            synchronized(lock) {
                opened?.takeIf { it.session.owner == owner }?.closed = true
                transfers.values.forEach { it.cancel() }
            }
            putAway(dirOf(owner))
        }
        // It can take a moment, and is done at the next start if not now.
        scope.launch(io) { deleteGone() }
    }

    private fun putAway(dir: File) {
        if (dir.exists() && !dir.renameTo(File(root, GONE + UUID.randomUUID()))) dir.deleteRecursively()
    }

    private fun deleteGone() {
        root.listFiles { it -> it.name.startsWith(GONE) }?.forEach { it.deleteRecursively() }
    }

    // --- Bans ------------------------------------------------------------------------------------

    private suspend fun chosenBans() {
        val session = synchronized(lock) { opened?.session } ?: return
        val bans = outbox.bansOf(session)
        bans.forEach { (id, on) -> setBanned(session.owner, id, on) }
    }

    /** What the user did, or what became of it on the server. */
    fun setBanned(owner: Owner, trackId: String, on: Boolean): Unit = synchronized(lock) {
        if (opened?.session?.owner != owner) return
        val song = shelf.songs[trackId]?.takeIf { it.banned != on || it.song.banned != on } ?: return
        commit(DownloadChange(songs = listOf(song.copy(song = song.song.copy(banned = on)).banned(on))))
    }

    private fun DownloadedSong.banned(on: Boolean) = if (on) copy(banned = true, file = null, part = null, changed = false) else copy(banned = false)

    // --- What the player asks --------------------------------------------------------------------

    /** A song that is here as a whole. */
    class Local(val trackId: String, val file: File, val kept: Kept)

    suspend fun fileOf(trackId: String): Local? {
        ready()
        return synchronized(lock) { opened?.let { local(it, trackId) } }
    }

    private fun local(o: Opened, trackId: String): Local? = shelf.songs[trackId]?.file?.let { Local(trackId, File(o.dir, it.name), it) }

    /** Whether it is here, for a caller that cannot wait. */
    fun has(trackId: String): Boolean = shelf.songs[trackId]?.file != null

    /** Whether all bytes are as they came. It reads the whole file. */
    fun isWhole(local: Local): Boolean = try {
        local.file.length() == local.kept.size && crcOf(local.file) == local.kept.crc
    } catch (_: IOException) {
        false
    }

    /** The file is damaged, or gone: it is downloaded again. */
    fun broken(local: Local): Unit = synchronized(lock) {
        val song = shelf.songs[local.trackId]?.takeIf { it.file == local.kept } ?: return
        commit(DownloadChange(songs = listOf(song.copy(file = null, changed = false))))
    }

    /** While this is true, downloads leave the connection to the player. */
    fun playerNeedsNetwork(needs: Boolean) {
        streaming.value = needs
    }

    /** The saved cover of a song or a release, by its id. */
    fun coverOf(id: String): File? = synchronized(lock) {
        val key = shelf.songs[id]?.cover ?: id
        opened?.takeIf { (shelf.covers[key] ?: 0) > 0 }?.let { File(it.dir, coverName(key)) }
    }

    // --- The shelf and the disk ------------------------------------------------------------------

    /** With the lock. It counts at once, and is on the disk after [saved]. Without [plans] the caller asks for a job. */
    private fun commit(change: DownloadChange, plans: Boolean = true) {
        val o = opened ?: return
        if (change.isEmpty) return
        val before = shelf
        val next = before + change
        for (id in change.songs.map { it.id } + change.goneSongs) {
            val names = listOfNotNull(next.songs[id]?.file?.name, next.songs[id]?.part?.name)
            before.songs[id]?.let { o.unused += listOfNotNull(it.file?.name, it.part?.name) - names.toSet() }
            if (next.songs[id]?.isMissing != true) transfers[id]?.cancel()
        }
        change.covers.forEach { (key, size) -> if (size == null) o.unused += coverName(key) }
        o.changes += change
        o.shelf = next
        _state.update { it.copy(shelf = next) }
        scope.launch(disk) { save(o) }
        notifyNews()
        if (plans) plan()
        showStatus()
    }

    private suspend fun saved(o: Opened) = withContext(disk) { save(o) }

    private fun save(o: Opened) {
        val (changes, unused) = synchronized(lock) {
            (o.changes.toList() to o.unused.toList()).also {
                o.changes.clear()
                o.unused.clear()
            }
        }
        if (o.closed) return
        fun write() = changes.isEmpty() || o.file.write(changes) { synchronized(lock) { o.shelf } }
        val written = write()
        unused.forEach { File(o.dir, it).delete() }
        // A full disk has room again after that, perhaps.
        if (!written) write()
    }

    private fun note(name: String): Long? = shelf.notes[name]?.toLongOrNull()

    // --- When to run -----------------------------------------------------------------------------

    /** What is left of a pause until [until]. More than a day is a clock that was changed. */
    private fun left(until: Long?): Long = until?.minus(now())?.takeIf { it in 1..MOST_RETRY_AFTER_MS } ?: 0

    private fun held(): Long = maxOf(left(note(WAIT)), left(note(OLD)), left(note(FULL)))

    private fun isCheckDue() = note(CHECKED)?.let { now() - it !in 0 until CHECK_EVERY_MS } ?: true

    /** How long until there is something to do, or null for never. */
    private fun dueIn(): Long? {
        if (shelf.songs.isEmpty() || shelf.notes[PAUSED] != null || opened?.session == dead) return null
        val missing = shelf.songs.values.filter { it.isMissing && !it.refused }
        val first = when {
            isCheckDue() || missing.any { left(it.later) == 0L } -> 0
            else -> minOf(note(CHECKED)!! + CHECK_EVERY_MS - now(), missing.minOfOrNull { left(it.later) } ?: Long.MAX_VALUE)
        }
        return maxOf(first, held())
    }

    /** With the lock. Has Android start the app when there is something to do. */
    private fun plan(again: Boolean = false) {
        if (isRunning) return
        val now = now()
        val wifiOnly = settings.value?.wifiOnly
        val due = if (opened == null) null else dueIn()
        when {
            // It is not known yet what there is.
            sessions.value is SessionState.Loading || wifiOnly == null || (opened == null && settled.value != sessions.value) -> return
            due == null -> waker.none()
            due > 0 -> waker.at(now + due, wifiOnly)
            else -> waker.now(wifiOnly, again)
        }
    }

    /** With the lock. */
    private fun showStatus() {
        val missing = shelf.songs.values.any { it.isMissing && !it.refused }
        val status = when {
            shelf.notes[PAUSED] != null -> DownloadStatus.PAUSED
            !missing -> DownloadStatus.IDLE
            left(note(OLD)) > 0 -> DownloadStatus.TOO_OLD
            left(note(FULL)) > 0 -> DownloadStatus.FULL
            isRunning -> DownloadStatus.RUNNING
            !isAllowed() -> DownloadStatus.WAITS
            isAway || left(note(WAIT)) > 0 -> DownloadStatus.AWAY
            shelf.songs.values.none { it.isMissing && !it.refused && left(it.later) == 0L } -> DownloadStatus.IDLE
            else -> DownloadStatus.WAITS
        }
        _state.update { if (it.status == status) it else it.copy(status = status) }
    }

    /** The user opened the app, or changed something: a pause of our own is over. */
    fun hurry(): Unit = synchronized(lock) {
        val o = opened ?: return
        if (note(FULL) != null && free(o.dir) >= MIN_FREE) commit(DownloadChange(notes = mapOf(FULL to null, TOLD to "0")), plans = false)
        if (note(OLD) != null && outbox.hasDownloads(o.session.owner.server) == true) commit(DownloadChange(notes = mapOf(OLD to null)), plans = false)
        if (isRunning) {
            hurried = true
        } else {
            isAway = false
            plan(again = true)
            showStatus()
        }
    }

    private fun isAllowed(net: Net? = network.value, settings: DownloadSettings? = this.settings.value): Boolean =
        net != null && settings != null && if (settings.wifiOnly) !net.metered else !net.roaming

    private fun notifyNews() = news.update { it + 1 }

    /**
     * Does what there is to do, for a job of Android. True: the server or the network is not there, and
     * Android tries again later. After it, and after the job was told, comes [ended].
     */
    suspend fun run(): Boolean = runs.withLock {
        settings.filterNotNull().first()
        ready()
        val o = synchronized(lock) {
            stop = null
            notBefore.clear()
            tries.clear()
            maybeGone.clear()
            failures = 0
            refusals = 0
            longWaits = 0
            holds = 0
            movedAt = now()
            pauses.reset()
            isRunning = true
            hurried = false
            ranWifiOnly = settings.value?.wifiOnly
            isAway = false
            showStatus()
            opened
        }
        if (o == null || synchronized(lock) { dueIn() } != 0L) return false
        showProgress()
        if (!ask(o)) return stop == Stop.AGAIN
        do {
            // What came before this is on the shelf.
            synchronized(lock) { hurried = false }
            coroutineScope {
                val watch = launch { combine(network, settings, ::isAllowed).collect { if (!it) synchronized(lock) { transfers.values.forEach { transfer -> transfer.cancel() } } } }
                coroutineScope { repeat(MOST_AT_ONCE) { launch { work(o) } } }
                watch.cancel()
            }
            if (stop != Stop.AGAIN) askGone(o)
            if (stop == null) covers(o)
        } while (stop == null && synchronized(lock) { hurried && opened === o })
        saved(o)
        return stop == Stop.AGAIN
    }

    /** The job is over. [again]: Android starts it once more by itself. */
    fun ended(again: Boolean) = synchronized(lock) {
        isRunning = false
        isAway = again && !hurried
        // After a failure the job of Android is there already, with its pause.
        if (!again || hurried || settings.value?.wifiOnly != ranWifiOnly) plan(again = true)
        showStatus()
    }

    /** Android ended the job. */
    fun stopped() = ended(again = true)

    private fun stopRun(why: Stop): Unit = synchronized(lock) {
        if (stop == null) stop = why
        if (why == Stop.LATER && shelf.notes[PAUSED] != null) transfers.values.forEach { it.cancel() }
        notifyNews()
    }

    private fun showProgress() = synchronized(lock) {
        val wanted = shelf.songs.values.filter { !it.banned }
        _progress.value = DownloadProgress(wanted.count { !it.isMissing }, wanted.size)
    }

    // --- Asking about all of them ----------------------------------------------------------------

    /** Once a day what changed, and before the first download whether the server has them. False: not now. */
    private suspend fun ask(o: Opened): Boolean {
        val session = o.session
        val has = outbox.hasDownloads(session.owner.server)
        if (has == false) return tooOld()
        if (!isCheckDue()) return has == true || check(o, emptyMap(), told = true)
        val files = synchronized(lock) { shelf.songs.values.mapNotNull { song -> song.file?.let { song.id to it.version } } }
        for (some in files.chunked(DownloadServer.MOST_CHECKED).ifEmpty { listOf(emptyList()) }) {
            if (!check(o, some.toMap(), told = true)) return false
        }
        val bans = server.bans(session)
        val banned = bans.value ?: return failed(session, bans.answer)
        val chosen = outbox.bansOf(session)
        synchronized(lock) {
            if (opened !== o) return false
            val changed = shelf.songs.values.mapNotNull { song ->
                // The server names the file that was banned. Another copy of it is only known by its list.
                val on = chosen[song.id] ?: (song.id in banned || song.song.banned)
                if (on == song.banned) null else song.banned(on)
            }
            commit(DownloadChange(songs = changed, notes = mapOf(CHECKED to "${now()}")))
        }
        return true
    }

    private fun tooOld(): Boolean {
        synchronized(lock) { commit(DownloadChange(notes = mapOf(OLD to "${now() + CHECK_EVERY_MS}"))) }
        stopRun(Stop.LATER)
        return false
    }

    private fun failed(session: Session, answer: Answer): Boolean {
        when (answer) {
            Answer.SignedOut -> {
                synchronized(lock) { dead = session }
                stopRun(Stop.LATER)
            }
            is Answer.Wait -> {
                hold(answer.ms)
                stopHeld()
            }
            else -> stopRun(Stop.AGAIN)
        }
        return false
    }

    private fun hold(ms: Long?) = synchronized(lock) {
        commit(DownloadChange(notes = mapOf(WAIT to "${now() + maxOf(ms ?: 0, pauses.next())}")))
        // It says so each time: the pauses of Android grow.
        if (++holds >= MOST_HOLDS) stopRun(Stop.AGAIN)
    }

    /** Ends for a wait that the server asked for. The first pause of Android is as long as a short one. */
    private fun stopHeld() = stopRun(if (held() > FIRST_PAUSE_MS) Stop.LATER else Stop.AGAIN)

    /** [told]: the answer tells the outbox too whether the server is new enough. */
    private suspend fun check(o: Opened, versions: Map<String, String?>, told: Boolean = false): Boolean {
        val said = server.check(o.session, versions.toList())
        if (told && (said.answer == Answer.Done || said.answer is Answer.Refused)) outbox.learned(o.session, said.answer)
        val answers = said.value ?: return if (said.answer is Answer.Refused) tooOld() else failed(o.session, said.answer)
        synchronized(lock) {
            if (opened !== o) return false
            val songs = ArrayList<DownloadedSong>()
            val gone = HashSet<String>()
            for (answer in answers) {
                // Another file may have come meanwhile.
                val song = shelf.songs[answer.id]?.takeIf { answer.id in versions && it.file?.version == versions[answer.id] } ?: continue
                when {
                    answer.state == CheckedDownload.State.GONE -> gone += song.id
                    // Asked again because its download said that it is gone. The two do not agree.
                    song.id in maybeGone -> songs += song.broken()
                    song.file == null -> Unit
                    answer.state == CheckedDownload.State.CHANGED -> songs += song.copy(changed = true)
                    else -> songs += song.copy(changed = false, file = song.file.copy(version = answer.version ?: song.file.version))
                }
            }
            val lists = if (gone.isEmpty()) emptyList() else shelf.lists.values.filter { list -> list.songs.any { it in gone } }.map { it.copy(songs = it.songs - gone) }
            commit(without(emptySet(), DownloadChange(songs = songs.filter { it != shelf.songs[it.id] }, lists = lists), gone))
            maybeGone -= versions.keys
        }
        return true
    }

    /** A download that was empty can be of something in between. Only the word of the server removes a song. */
    private suspend fun askGone(o: Opened) {
        for (some in synchronized(lock) { maybeGone.toList() }.chunked(DownloadServer.MOST_CHECKED)) {
            if (!check(o, some.associateWith { shelf.songs[it]?.file?.version })) return
        }
    }

    // --- Downloading -----------------------------------------------------------------------------

    /** One of the two that download, song after song. */
    private suspend fun work(o: Opened) {
        while (true) {
            // Android waits for it from here on, when it does not come back at once.
            if (!isAllowed() && !waitForNetwork()) return stopRun(Stop.AGAIN)
            if (withContext(io) { free(o.dir) } < MIN_FREE + (note(TOLD) ?: 0) && synchronized(lock) { stop == null && next() != null }) return full()
            val seen = news.value
            var wait = 0L
            val song = synchronized(lock) {
                if (stop != null || opened !== o) return
                val held = held()
                if (held > SHORT_MS) return stopHeld()
                val song = if (held > 0) null else next()
                if (song == null) {
                    val soon = notBefore.filterKeys { it !in maybeGone && shelf.songs[it]?.isMissing == true }.values.map { it - now() }.filter { it in 1..SHORT_MS }.minOrNull()
                    // The other one can still leave something to do.
                    wait = if (held > 0) held else soon ?: if (transfers.isNotEmpty()) SHORT_MS else return
                }
                song
            }
            if (song == null) {
                withTimeoutOrNull(wait) { news.first { it != seen } }
                continue
            }
            var transfer: Job? = null
            try {
                coroutineScope {
                    synchronized(lock) {
                        // The other one can have taken it.
                        if (song.id in transfers || shelf.songs[song.id] != song) return@coroutineScope
                        transfer = launch(start = CoroutineStart.LAZY) { download(o, song) }.also { transfers[song.id] = it }
                    }
                    transfer?.start()
                }
            } finally {
                // Also when Android ended the job: the next one has to find the song.
                if (transfer != null) synchronized(lock) {
                    transfers -= song.id
                    reserved -= song.id
                    notifyNews()
                }
            }
        }
    }

    private suspend fun waitForNetwork(): Boolean = withTimeoutOrNull(SHORT_MS) { combine(network, settings, ::isAllowed).first { it } } != null

    /** With the lock. In the order of the lists. */
    private fun next(): DownloadedSong? {
        for (list in shelf.lists.values) for (id in list.songs) {
            val song = shelf.songs[id] ?: continue
            val waits = notBefore[id]?.let { it - now() in 1..SHORT_MS } == true || id in maybeGone
            if (song.isMissing && !song.refused && left(song.later) == 0L && !waits && id !in transfers) return song
        }
        return null
    }

    private suspend fun download(o: Opened, song: DownloadedSong) {
        val quality = settings.value?.quality?.value ?: return
        val from = withContext(io) {
            song.part?.takeIf { it.quality == quality && !it.etag.startsWith(WEAK) }
                ?.let { part -> From(safe(File(o.dir, part.name).length().coerceAtMost(part.size)), part) }?.takeIf { it.at > 0 }
        }
        server.open(o.session, song.id, quality, from).use { incoming ->
            when (val answer = incoming.answer) {
                is FileAnswer.Whole -> {
                    val part = Part("${song.id}.${UUID.randomUUID()}", answer.etag, answer.size, answer.version, quality)
                    if (begin(o, song.id, part)) receive(o, song.id, part, 0, incoming)
                }
                is FileAnswer.Rest -> receive(o, song.id, from!!.part.copy(version = answer.version), from.at, incoming)
                FileAnswer.Gone -> synchronized(lock) { maybeGone += song.id }
                FileAnswer.Another -> another(song.id)
                is FileAnswer.NotReady -> notReady(song.id, answer.ms)
                FileAnswer.Broken -> alter(song.id) { it.broken() }
                FileAnswer.TooOld -> {
                    outbox.learned(o.session, Answer.Refused(404))
                    tooOld()
                }
                is FileAnswer.Other -> when (answer.answer) {
                    is Answer.Refused -> {
                        alter(song.id) { it.copy(refused = true) }
                        if (synchronized(lock) { ++refusals } >= MOST_IN_A_ROW) stopRun(Stop.AGAIN)
                    }
                    is Answer.Wait -> hold(answer.answer.ms)
                    Answer.SignedOut -> failed(o.session, answer.answer)
                    else -> noAnswer()
                }
            }
        }
    }

    private fun alter(trackId: String, how: (DownloadedSong) -> DownloadedSong) = synchronized(lock) {
        shelf.songs[trackId]?.let { commit(DownloadChange(songs = listOf(how(it)))) }
    }

    /** Some hours, and longer each time. */
    private fun DownloadedSong.broken() = copy(later = now() + (BROKEN_MS shl failures.coerceAtMost(2)), failures = failures + 1)

    private suspend fun noAnswer() {
        val pause = synchronized(lock) {
            if (++failures >= MOST_IN_A_ROW) {
                stopRun(Stop.AGAIN)
                return
            }
            pauses.next()
        }
        delay(pause)
    }

    private fun another(trackId: String) = synchronized(lock) {
        val times = (tries[trackId] ?: 0) + 1
        tries[trackId] = times
        // It changes all the time.
        alter(trackId) { if (times > MOST_IN_A_ROW) it.copy(part = null).broken() else it.copy(part = null) }
    }

    private fun notReady(trackId: String, ms: Long?) = synchronized(lock) {
        val times = (tries[trackId] ?: 0) + 1
        tries[trackId] = times
        val wait = maxOf(ms ?: 0, (500L shl times.coerceAtMost(7)).coerceAtMost(SHORT_MS))
        if (wait <= SHORT_MS) {
            notBefore[trackId] = now() + wait
        } else {
            alter(trackId) { it.copy(later = now() + wait) }
            // The music folder is away, for one: it is the same for every song.
            if (++longWaits >= MOST_IN_A_ROW) hold(wait)
        }
        if (now() - movedAt !in 0..STALLED_MS) stopRun(Stop.AGAIN)
    }

    /** On the disk before its first byte, so no byte of a file is ever taken for one of another. */
    private suspend fun begin(o: Opened, trackId: String, part: Part): Boolean {
        synchronized(lock) {
            if (opened !== o || shelf.songs[trackId]?.isMissing != true) return false
            alter(trackId) { it.copy(part = part) }
        }
        saved(o)
        return true
    }

    private suspend fun receive(o: Opened, trackId: String, part: Part, at: Long, incoming: DownloadServer.Incoming) {
        val file = File(o.dir, part.name)
        val room = synchronized(lock) {
            reserved -= trackId
            (free(o.dir) - reserved.values.sum() - (part.size - at) >= MIN_FREE).also { if (it) reserved[trackId] = part.size - at }
        }
        if (!room) return full(part.size - at)
        val kept = try {
            RandomAccessFile(file, "rw").use { out ->
                withContext(io) {
                    out.setLength(at)
                    out.seek(at)
                }
                val buffer = ByteArray(BUFFER)
                var has = at
                while (has < part.size) {
                    streaming.first { !it }
                    val read = try {
                        incoming.read(buffer)
                    } catch (_: IOException) {
                        -1
                    }
                    if (read < 0 || has + read > part.size) return noAnswer()
                    // The end of the step that these bytes begin after, if they do.
                    val step = safe(has + read)
                    val isStep = step > safe(has)
                    withContext(io) {
                        val first = if (isStep) (step - has).toInt() else read
                        out.write(buffer, 0, first)
                        if (isStep) out.fd.sync()
                        out.write(buffer, first, read - first)
                    }
                    has += read
                    synchronized(lock) {
                        reserved[trackId] = part.size - has
                        // Less than a step is asked for again, so it is not a success.
                        if (isStep) moved()
                    }
                    if (isStep && free(o.dir) < MIN_FREE) return full()
                }
                withContext(io) {
                    out.fd.sync()
                    Kept(part.name, part.size, part.version, part.quality, crcOf(file))
                }
            }
        } catch (_: IOException) {
            // Another app can be faster to fill the disk.
            return if (free(o.dir) < MIN_FREE) full() else noAnswer()
        }
        synchronized(lock) {
            if (opened !== o || shelf.songs[trackId]?.part?.name != part.name) return
            moved()
            // It is over: what follows is not stopped with it.
            transfers -= trackId
            val told = if (shelf.notes[TOLD] != null && stop == null) mapOf(TOLD to null, FULL to null) else emptyMap()
            val done = shelf.songs.getValue(trackId).copy(file = kept, part = null, changed = false, later = null, failures = 0)
            commit(DownloadChange(songs = listOf(done), notes = told))
        }
        saved(o)
        showProgress()
    }

    private fun moved() {
        failures = 0
        refusals = 0
        longWaits = 0
        holds = 0
        movedAt = now()
        pauses.reset()
    }

    /** [needs]: what a song would take. The next try waits until there is as much, so it costs no request. */
    private fun full(needs: Long = note(TOLD) ?: 0) {
        val isNew = synchronized(lock) {
            val isNew = shelf.notes[TOLD] == null
            commit(DownloadChange(notes = mapOf(FULL to "${now() + FULL_MS}", TOLD to "$needs")))
            isNew
        }
        stopRun(Stop.LATER)
        if (isNew) tell(DownloadNotice.FULL)
    }

    /** One after the other: pages ask for covers too, and the server allows 300 a minute for all. */
    private suspend fun covers(o: Opened) {
        while (true) {
            val song = synchronized(lock) {
                if (opened !== o || stop != null || hurried || !isAllowed()) return
                shelf.songs.values.firstOrNull { it.file != null && it.cover !in shelf.covers } ?: return
            }
            streaming.first { !it }
            val said = server.cover(o.session, song.id)
            // The next run asks again, but there is none for a cover alone.
            val image = said.value ?: if (said.answer is Answer.Refused) ByteArray(0) else return
            if (free(o.dir) - image.size < MIN_FREE) return
            try {
                if (image.isNotEmpty()) withContext(io) { File(o.dir, coverName(song.cover)).writeBytes(image) }
            } catch (_: IOException) {
                return
            }
            synchronized(lock) {
                if (opened !== o) return
                if (shelf.songs.values.none { it.cover == song.cover }) o.unused += coverName(song.cover) else commit(DownloadChange(covers = mapOf(song.cover to image.size.toLong())))
            }
            delay(COVER_PAUSE_MS)
        }
    }

    companion object {
        /** Songs whose list could not be read any more. */
        val Recovered = Source("recovered", name = "Recovered downloads")

        /** What stays free for everything else on the phone. */
        const val MIN_FREE = 500L * 1024 * 1024
        const val MOST_AT_ONCE = 2

        private const val LIST = "list"
        private const val GONE = "gone-"
        private const val WEAK = "W/"
        private const val BUFFER = 64 * 1024
        private const val STEP = 1024L * 1024

        private const val MOST_IN_A_ROW = 3
        private const val MOST_HOLDS = 6

        /** A shorter wait is not worth ending the job for. */
        private const val SHORT_MS = 60_000L
        private const val FIRST_PAUSE_MS = 5 * 60_000L
        private const val STALLED_MS = 600_000L
        private const val CHECK_EVERY_MS = 24 * 3_600_000L
        private const val BROKEN_MS = 6 * 3_600_000L
        private const val FULL_MS = 3 * 3_600_000L
        private const val COVER_PAUSE_MS = 500L

        // Notes: until when, or since when. For TOLD it is how much room was missing.
        private const val WAIT = "wait"
        private const val OLD = "old"
        private const val FULL = "full"
        private const val CHECKED = "checked"
        private const val TOLD = "told"
        private const val PAUSED = "paused"

        /** The key comes from the server. */
        private fun coverName(key: String) = "cover.${UUID.nameUUIDFromBytes(key.toByteArray())}"

        /**
         * How much of a part is on the disk for sure. It is told to write after each [STEP], and only then
         * gets more: so what comes before the last full step was written, also when the power went off.
         */
        fun safe(length: Long): Long = if (length <= 0) 0 else (length - 1) / STEP * STEP

        private fun crcOf(file: File): Long {
            val crc = CRC32()
            file.inputStream().use { input ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    crc.update(buffer, 0, read)
                }
            }
            return crc.value
        }
    }
}
