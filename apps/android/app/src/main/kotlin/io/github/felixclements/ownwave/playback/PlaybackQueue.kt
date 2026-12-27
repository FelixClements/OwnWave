package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.api.models.Listen
import io.github.felixclements.ownwave.data.ListPoint
import io.github.felixclements.ownwave.data.ResumePoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.io.IOException
import kotlin.random.Random

/** The player and what goes with it, as far as the queue needs them. */
interface QueuePlayer {
    val size: Int
    val index: Int

    /** Whether the user wants it to play: also while it loads, or has run out of songs. */
    val wantsToPlay: Boolean
    val ended: Boolean

    /** Null for an item that is not a song, and past the end. */
    fun trackAt(index: Int): MediaIds.TrackRef?

    /** Replaces everything and goes to the start of the song at [index]. */
    fun set(songs: List<Song>, source: Source, index: Int)
    fun add(at: Int, songs: List<Song>, source: Source)
    fun remove(index: Int)

    /** To the start of another song. Also after an error or a stop. */
    fun goTo(index: Int)
    fun play()
    fun pause()
    fun stop()
    fun clear()

    /** Something else starts: nothing of what played before counts for it. */
    fun started()

    /** A list starts over: its songs count again. */
    fun newRound()

    /** Songs the server sent, with their likes. */
    fun loaded(songs: List<Song>)

    /** The listen of the current song ends here. */
    fun endListen(reason: Listen.EndReason)

    /** The last song is over and the next one is not here yet: nothing plays. */
    fun waiting()

    /** Playback stopped by itself. */
    fun problem(message: String)
}

/** A list to start: at the row [from], or at its first song, or all of it [shuffle]d. */
class ListStart(val list: SongList, val from: String? = null, val shuffle: Boolean = false)

/** Something else was started before this was loaded. */
class Superseded : CancellationException("Something else was started")

/**
 * What the player plays and what comes after it: a station, which never ends ([StationQueue]), or a
 * list, which ends after its last song ([ListQueue], ADR 0010). It belongs to the service, so it goes
 * on without a screen. Plain Kotlin, so it is unit tested without a player. Main thread only.
 *
 * The player gets only a part of a long list, and more of it as it gets near the end of that part.
 * Everything that is loaded belongs to the [Run] it was loaded for, so a late answer cannot change
 * what was started after it, also not when that is the same list or station again.
 */
class PlaybackQueue(
    private val player: QueuePlayer,
    private val scope: CoroutineScope,
    private val loadStation: suspend (String) -> Result<List<Song>>,
    private val loadPage: suspend (Source, Int, Int) -> Result<SongPage>,
    private val newSeed: () -> Long = Random::nextLong,
) {
    /** One time that a station or a list was started. */
    private class Run(val source: Source) {
        /** Null for a station, and for a list that was resumed until its songs are here. */
        var list: ListQueue? = null
        var resumed: ResumePoint? = null
        var job: Job? = null

        /** The last song is over, and this goes on as soon as the next one is here. */
        var waiting = false
    }

    private val stationQueue = StationQueue()
    private var run: Run? = null

    /** The start that is still loading. The last one wins. */
    private var starting: Job? = null

    /** Banned (or allowed again) here, which a page that was read earlier does not know. */
    private val banned = HashMap<String, Boolean>()

    /** Tracks being taken off the station: a queue fetched meanwhile may still have them. */
    private val hiding = HashSet<String>()

    /** Songs in a row that could not be played. */
    private var failures = 0

    val source: Source? get() = run?.source

    // --- Starting --------------------------------------------------------------------------------

    /**
     * The songs of a station, for the player to start with. [shown] is the queue its page shows: the
     * server reshuffles on every fetch. When this fails, what played before goes on.
     */
    suspend fun startStation(id: String, shown: List<Song>? = null): List<Song> = starting {
        val songs = (shown ?: loadStation(id).getOrThrow()).filterNot(::isBanned)
        currentCoroutineContext().ensureActive()
        if (songs.isEmpty()) throw IOException("This station has no songs")
        begin(Run(Source.station(id)))
        player.loaded(songs)
        songs
    }

    /** Starts a list. Returns why it could not; then what played before goes on. */
    suspend fun startList(start: ListStart): String? = starting {
        val source = start.list.source
        val began = start.from ?: if (source.recent) start.list.songs.firstOrNull { !isBanned(it) }?.row else null
        val list = ListQueue(source, began, if (start.shuffle) newSeed() else null, banned = ::isBanned)
        val songs = start.list.songs.toMutableList()
        if (songs.isNotEmpty() || !start.list.loaded.more) list.read(start.list.loaded)
        while (list.more && (start.shuffle || list.isEmpty)) {
            val page = loadPage(source, list.next, PAGE).getOrElse { return@starting it.message ?: "Could not load the songs." }
            list.read(page)
            songs += page.songs
        }
        currentCoroutineContext().ensureActive()
        if (list.isEmpty) return@starting "There is nothing to play here."
        begin(Run(source).also { it.list = list })
        player.loaded(songs)
        show(list, start.from)
        player.play()
        null
    }

    /**
     * What to play when playback resumes: only the saved song, so it starts at once, also without a
     * connection. The rest is read while it plays ([fill]).
     */
    suspend fun resume(saved: suspend () -> ResumePoint?): ResumePoint? = starting {
        val point = saved() ?: return@starting null
        currentCoroutineContext().ensureActive()
        val list = point.list
        begin(Run(list?.source ?: Source.station(point.stationId ?: return@starting null)).also { it.resumed = point })
        point
    }

    private suspend fun <T> starting(start: suspend () -> T): T {
        val job = currentCoroutineContext().job
        starting?.takeIf { it !== job }?.cancel(Superseded())
        starting = job
        try {
            return start()
        } finally {
            if (starting === job) starting = null
        }
    }

    private fun begin(next: Run) {
        run?.job?.cancel()
        run = next
        failures = 0
        player.started()
    }

    /** What to save of a list to find [row] in it again, or null when no list plays. */
    fun listPoint(row: String): ListPoint? {
        val run = run ?: return null
        val list = run.list ?: return run.resumed?.list?.takeIf { it.row == row }
        return ListPoint(run.source, row, list.placeOf(row) ?: return null, list.began, list.seed)
    }

    // --- What comes next -------------------------------------------------------------------------

    /** Gives the player more songs when it needs them. Call it for each song that starts. */
    fun fill() {
        val run = run ?: return
        val list = run.list
        when {
            run.source.isStation -> if (stationQueue.needsRefill(player.index, player.size)) refill(run)
            list == null -> find(run)
            else -> {
                feed(run, list)
                if (list.more && list.after(row(), READ_WHEN_LEFT + 1).size <= READ_WHEN_LEFT) readOn(run, list)
            }
        }
    }

    /** The player has played its last song. */
    fun onEnded() {
        val run = run ?: return
        if (run.source.isStation) fill() else goOn(run)
    }

    /** A song makes sound: so it can be played, and there is a connection to ask again what failed. */
    fun onHeard() {
        failures = 0
        fill()
    }

    /** The user went to another place, so nothing waits for the next song any more. */
    fun onSeek() {
        run?.waiting = false
    }

    private fun refill(run: Run) = load(run, {
        val leaving = hiding.toSet()
        loadStation(run.source.id.orEmpty()).map { songs -> songs.filter { it.id !in leaving } }
    }) { result ->
        player.loaded(result.getOrNull().orEmpty())
        val songs = result.getOrNull().orEmpty().filter { !isBanned(it) && it.id !in hiding }
        val queued = List(player.size) { player.trackAt(it)?.trackId.orEmpty() }
        val next = stationQueue.next(songs, { it.id }, queued, player.index)
        if (next.isEmpty()) return@load
        val firstNew = player.size
        player.add(firstNew, next, run.source)
        if (player.ended) {
            player.goTo(firstNew)
            player.play()
        }
    }

    /** Reads the next page. A page can have only songs that are left out: then the one after it too. */
    private fun readOn(run: Run, list: ListQueue) = load(run, {
        val pages = mutableListOf<SongPage>()
        var next = list.next
        var failure: Throwable? = null
        do {
            val page = loadPage(run.source, next, PAGE).getOrElse { failure = it; null } ?: break
            pages += page
            next = page.next
        } while (page.more && page.songs.isNotEmpty() && page.songs.all(::isBanned))
        pages to failure
    }) { (pages, failure) ->
        pages.forEach {
            list.read(it)
            player.loaded(it.songs)
        }
        feed(run, list)
        if (run.waiting) goOn(run, failure)
    }

    /** Keeps enough songs of the list around the current one in the player. */
    private fun feed(run: Run, list: ListQueue) {
        if (player.size == 0) return
        if (player.size - player.index <= AHEAD / 2) {
            val next = list.after(player.trackAt(player.size - 1)?.row, AHEAD)
            if (next.isNotEmpty()) player.add(player.size, next, run.source)
        }
        if (player.index < BEHIND_LEFT) {
            val before = list.before(player.trackAt(0)?.row, BEHIND)
            if (before.isNotEmpty()) player.add(0, before, run.source)
        }
    }

    /** The current song of the list is over: to the next one, or the end. [failure] is why the next one could not be read. */
    private fun goOn(run: Run, failure: Throwable? = null) {
        val list = run.list
        run.waiting = false
        if (list != null) feed(run, list)
        when {
            player.size > player.index + 1 -> player.goTo(player.index + 1)
            player.size == 0 && list != null && !list.isEmpty -> show(list, null)
            failure != null -> {
                // Pausing and stopping, so that play tries again.
                player.pause()
                player.stop()
                player.problem("Could not load more songs of ${run.source.name}.")
            }
            list == null || list.more -> {
                run.waiting = true
                player.waiting()
                if (list == null) find(run) else readOn(run, list)
            }
            else -> finish(run, list)
        }
    }

    /** The list is over: back to its first song, which waits there paused. */
    private fun finish(run: Run, list: ListQueue) {
        player.pause()
        player.newRound()
        if (list.fromTop) return startOver(list)
        // It was resumed in the middle, so its start was never read.
        load(run, { loadPage(run.source, 0, PAGE) }) { result ->
            val top = ListQueue(run.source, seed = list.seed, banned = ::isBanned)
            result.onSuccess {
                top.read(it)
                player.loaded(it.songs)
            }
            if (!top.isEmpty) run.list = top
            startOver(if (top.isEmpty) list else top)
        }
    }

    private fun startOver(list: ListQueue) {
        list.restart()
        if (list.isEmpty) {
            end()
            player.clear()
        } else {
            show(list, null)
        }
    }

    private fun show(list: ListQueue, row: String?) {
        val (songs, index) = list.around(row, BEHIND, AHEAD)
        player.set(songs, list.source, index)
    }

    /** Finds the place in the list where playback was, from the [ListPoint] that was saved. */
    private fun find(run: Run) {
        val point = run.resumed ?: return
        val saved = point.list ?: return
        val whole = saved.seed != null || run.source.recent
        load(run, { read(saved, from = if (whole) 0 else (saved.place - BEHIND).coerceAtLeast(0)) }) { result ->
            val page = result.getOrElse {
                if (run.waiting) goOn(run, it)
                return@load
            }
            val list = ListQueue(run.source, saved.began, saved.seed, page.at, ::isBanned)
            list.read(page)
            player.loaded(page.songs)
            val song = point.song(saved.row)
            list.keep(song, saved.place)
            run.list = list
            run.resumed = null
            val now = page.songs.find { it.row == saved.row } ?: song
            when {
                // Banned since it was saved.
                isBanned(now) && (saved.row != saved.began || banned[now.id] == true) -> leaveOut(run, list, now)
                run.waiting -> goOn(run)
                else -> fill()
            }
        }
    }

    /** Goes on after a song that should not have been resumed. */
    private fun leaveOut(run: Run, list: ListQueue, song: Song) {
        val next = list.after(song.row, 1).firstOrNull()?.row
        run.waiting = false
        if (player.trackAt(player.index)?.trackId == song.id) player.endListen(Listen.EndReason.REMOVED)
        list.remove(song.id)
        if (next == null) goOnFromEmpty(run, list) else show(list, next)
    }

    private fun goOnFromEmpty(run: Run, list: ListQueue) = if (list.more) goOn(run) else finish(run, list)

    /** The part of a list that has the saved row, or all that was looked through for it. */
    private suspend fun read(saved: ListPoint, from: Int): Result<SongPage> {
        val songs = mutableListOf<Song>()
        var at: Int? = null
        var next = from
        val last = saved.place + PAGE * MAX_FIND_PAGES
        while (true) {
            val page = loadPage(saved.source, next, PAGE).getOrElse { return Result.failure(it) }
            songs += page.songs
            at = at ?: page.at
            next = page.next
            val more = page.more && page.songs.isNotEmpty()
            val found = saved.seed == null && (next > last || page.songs.any { it.row == saved.row })
            if (!more || found) return Result.success(SongPage(songs, at, next, more))
        }
    }

    /** Loads for [run], one thing at a time. [then] is left out when something else plays by then. */
    private fun <T> load(run: Run, what: suspend () -> T, then: (T) -> Unit) {
        if (run.job != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = what()
            run.job = null
            if (this@PlaybackQueue.run === run) then(result)
        }
        run.job = job
        job.start()
    }

    // --- Songs that are left out -----------------------------------------------------------------

    /** Never again: skips the song if it plays. */
    fun ban(trackId: String) = setBanned(trackId, true)

    /** The user banned a song on a page, or allowed it again. */
    fun setBanned(trackId: String, banned: Boolean) {
        this.banned[trackId] = banned
        if (banned) drop(trackId)
    }

    /** Takes a song off the station that plays. [sent] tells the server. */
    fun hide(trackId: String, sent: suspend () -> Unit) {
        if (run?.source?.isStation != true) return
        hiding += trackId
        scope.launch {
            sent()
            hiding -= trackId
        }
        drop(trackId)
    }

    /** Drops all copies of a song: a small station has it queued more than once, a playlist can. */
    private fun drop(trackId: String) {
        val run = run
        val list = run?.list
        if (player.trackAt(player.index)?.trackId == trackId) player.endListen(Listen.EndReason.REMOVED)
        list?.remove(trackId)
        // Removing the last one can start the list over, so the player may have fewer by then.
        for (i in player.size - 1 downTo 0) {
            if (player.trackAt(i)?.trackId == trackId) player.remove(i)
        }
        if (this.run !== run) return
        if (list != null && list.isEmpty && !list.more) {
            end()
            player.clear()
        } else {
            fill()
        }
    }

    /**
     * The server cannot serve the current song (gone, or a file it cannot decode). A station drops
     * it. A list passes over it, and stops when [MAX_FAILURES] in a row fail: then it is not the song.
     */
    fun onUnplayable() {
        val run = run
        if (run == null || run.source.isStation) {
            if (failures >= MAX_FAILURES || player.index + 1 >= player.size) return
            failures++
            player.endListen(Listen.EndReason.STOPPED)
            player.remove(player.index)
            player.goTo(player.index)
            player.play()
            return
        }
        // The song that waits after the end of the list, for one.
        if (!player.wantsToPlay) return
        player.endListen(Listen.EndReason.STOPPED)
        if (++failures >= MAX_FAILURES) {
            failures = 0
            player.pause()
            player.problem("Playback stopped: $MAX_FAILURES songs in a row could not be played.")
            return
        }
        goOn(run)
        if (!player.wantsToPlay) player.problem("The last song could not be played.")
    }

    // --- Ending ----------------------------------------------------------------------------------

    /** Another controller put its own songs into the player: they are not this list. */
    fun replaced() {
        starting?.cancel(Superseded())
        if (run?.source?.isStation == false) end()
    }

    /** Signed out: nothing that is still loading may play. */
    fun clear() {
        starting?.cancel(Superseded())
        end()
        banned.clear()
    }

    private fun end() {
        run?.job?.cancel()
        run = null
    }

    private fun isBanned(song: Song) = banned[song.id] ?: song.banned

    /** The row of the current song. */
    private fun row(): String? = player.trackAt(player.index)?.row

    private fun ResumePoint.song(row: String) =
        Song(trackId, title.orEmpty(), artist, album, durationMs, artists, similar = similar, row = row)

    private companion object {
        /** The most the server gives at once. */
        const val PAGE = 200

        /** The next page is read when this many songs are left, as on the web. */
        const val READ_WHEN_LEFT = 2

        /** How much of a list the player gets at a time, after and before the current song. */
        const val AHEAD = 100
        const val BEHIND = 50
        const val BEHIND_LEFT = 3

        /** How far to look for a saved song in a list that has grown. */
        const val MAX_FIND_PAGES = 4
        const val MAX_FAILURES = 3
    }
}
