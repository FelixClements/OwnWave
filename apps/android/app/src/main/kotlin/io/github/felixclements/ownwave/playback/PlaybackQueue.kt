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
import kotlinx.coroutines.withTimeoutOrNull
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

    /** Takes out the items from [from] up to [to], without that one. */
    fun remove(from: Int, to: Int) {
        for (i in to - 1 downTo from) remove(i)
    }

    /** The item at [from] is at [to] after this. The current song goes on. */
    fun move(from: Int, to: Int)

    /** To the start of another song. Also after an error or a stop. */
    fun goTo(index: Int)
    fun play()
    fun pause()
    fun stop()
    fun clear()

    /** Whether the current song starts over when it ends. */
    fun repeatOne(on: Boolean)

    /** What comes next was changed by the user, who may not be done: loading it can wait a moment. */
    fun changed()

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
 * list, which ends after its last song ([ListQueue]), and before that the songs the user queued (ADR
 * 0010). It belongs to the service, so it goes on without a screen. Plain Kotlin, so it is unit tested
 * without a player. Main thread only.
 *
 * The player gets only a part of a long list, and more of it as it gets near the end of that part.
 * Everything that is loaded belongs to the [Run] it was loaded for, so a late answer cannot change
 * what was started after it, also not when that is the same list or station again.
 *
 * The player has one line of songs: those of the source, with the queued ones right after the current
 * song. What is queued is kept here ([queued]) and the line follows it ([line]). A queued song in it has
 * a key and no row, so it is never taken for the place where the list is ([At]).
 */
class PlaybackQueue(
    private val player: QueuePlayer,
    private val scope: CoroutineScope,
    private val loadStation: suspend (String) -> Result<List<Song>>,
    private val loadPage: suspend (Source, Int, Int) -> Result<SongPage>,
    /** The ids of all songs the user banned. */
    private val loadBans: suspend () -> Result<Set<String>> = { Result.success(emptySet()) },
    private val newSeed: () -> Long = Random::nextLong,
    private val newKey: () -> String = { Random.nextLong().toULong().toString(36) },
) {
    /** The song a list is at, also while a queued one plays: a row, or null before the first, and which time the list plays. */
    private data class At(val round: Int, val row: String?)

    /** One time that a station or a list was started. */
    private class Run(val source: Source) {
        /** A list, once for each time it plays: a shuffled one has another order then. */
        val rounds = HashMap<Int, ListQueue>()
        var at = At(0, null)

        /** Null for a station, and for a list that was resumed until its songs are here. */
        val list: ListQueue? get() = rounds[at.round]
        var resumed: ResumePoint? = null
        var job: Job? = null

        /** The last song is over, and this goes on as soon as the next one is here. */
        var waiting = false

        /** Shuffle is on, but the rest of the list has to be read first. */
        var shuffling = false

        /** See [PlaybackQueue.over]. */
        var over = false
    }

    private val stationQueue = StationQueue()
    private var run: Run? = null

    /** The start that is still loading. The last one wins. */
    private var starting: Job? = null

    /** What the player will have as its first song. Until then it still has what played before. */
    private var expected: MediaIds.TrackRef? = null

    /** The queued songs that are still to come. */
    var queued = listOf<Queued>()
        private set

    /** Those and the ones that were played, by key: going back leads to them again. */
    private val entries = HashMap<String, Queued>()

    /** The last queued song that made a sound. One that never did is not over. */
    private var heardKey: String? = null

    var repeat = Repeat.OFF
        private set

    /** Was banned, or cannot be played: leaves the player once that goes to another song. */
    private var leaving: MediaIds.TrackRef? = null

    /** What was saved may have songs that were banned since. */
    private var unchecked = false
    private var checking: Job? = null

    /** Banned (or allowed again) here, which a page that was read earlier does not know. */
    private val banned = HashMap<String, Boolean>()

    /** Tracks being taken off a station, each with its station: a queue fetched meanwhile may still have them. */
    private val hiding = HashSet<Pair<String, String>>()

    /** Songs in a row that could not be played. */
    private var failures = 0

    val source: Source? get() = run?.source

    /** Whether something that was started is still loading. */
    val isStarting: Boolean get() = starting != null

    /** The current song, if the user queued it. */
    val playing: Queued? get() = current?.key?.let(entries::get)

    /** Whether the list is shuffled, or will be when all of it is read. */
    val shuffled: Boolean
        get() = run?.let { it.shuffling || it.list?.seed != null || it.resumed?.list?.seed != null } ?: false

    /**
     * Whether a list has ended and waits at its first song, also after the app was ended. The play
     * button of the player, the notification and a headset start it again. Play on a page starts what
     * the page shows, because its list can have changed since (ADR 0010).
     */
    val over: Boolean get() = run?.over == true

    private val current: MediaIds.TrackRef? get() = player.trackAt(player.index)

    // --- Starting --------------------------------------------------------------------------------

    /**
     * The songs of a station, for the player to start with. [shown] is the queue its page shows: the
     * server reshuffles on every fetch. When this fails, what played before goes on.
     */
    suspend fun startStation(id: String, shown: List<Song>? = null): List<Song> = starting {
        val songs = (shown ?: loadStation(id).getOrThrow()).filterNot(::isBanned)
        currentCoroutineContext().ensureActive()
        if (songs.isEmpty()) throw IOException("This station has no songs")
        val source = Source.station(id)
        begin(Run(source))
        expected = ref(songs.first(), source)
        player.loaded(songs)
        songs
    }

    /**
     * The songs of the station that was heard last ([last] asks for it), for a headset that asks to
     * play when nothing is saved. Null when there is none, or when it is not here in time: the
     * service cannot wait for a slow server.
     */
    suspend fun startLastStation(limitMs: Long, last: suspend () -> String?): Pair<String, List<Song>>? = starting {
        val (id, songs) = withTimeoutOrNull(limitMs) { last()?.let { it to loadStation(it).getOrThrow() } } ?: return@starting null
        id to startStation(id, songs)
    }

    /** Starts a list. Returns why it could not; then what played before goes on. */
    suspend fun startList(start: ListStart): String? = starting {
        val (list, songs) = read(start).getOrElse { return@starting it.message ?: "Could not load the songs." }
        val run = Run(list.source)
        begin(run)
        player.loaded(songs)
        show(run, list, start.from)
        player.play()
        null
    }

    /**
     * The songs of a list and which of them is first, for the player to start with: a car starts a list
     * like a station. When this fails, what played before goes on.
     */
    suspend fun songsOf(source: Source): Pair<List<Song>, Int> = starting {
        val (list, loaded) = read(ListStart(SongList(source, SongPage(emptyList(), at = 0, next = 0, more = true)))).getOrThrow()
        val run = Run(list.source)
        begin(run)
        run.rounds[0] = list
        player.loaded(loaded)
        list.around(null, BEHIND, AHEAD).also { (songs, index) -> expected = ref(songs[index], list.source) }
    }

    /** What a list needs to start, and all songs that were read for that. */
    private suspend fun read(start: ListStart): Result<Pair<ListQueue, List<Song>>> {
        val source = start.list.source
        val began = start.from ?: if (source.recent) start.list.songs.firstOrNull { !isBanned(it) }?.row else null
        val list = ListQueue(source, began, if (start.shuffle) newSeed() else null, banned = ::isBanned)
        val songs = start.list.songs.toMutableList()
        if (songs.isNotEmpty() || !start.list.loaded.more) list.read(start.list.loaded)
        while (list.more && (start.shuffle || list.isEmpty)) {
            val page = loadPage(source, list.next, PAGE).getOrElse { return Result.failure(it) }
            list.read(page)
            songs += page.songs
        }
        currentCoroutineContext().ensureActive()
        return if (list.isEmpty) Result.failure(IOException("There is nothing to play here.")) else Result.success(list to songs)
    }

    /**
     * What to play when playback resumes: only the saved song, so it starts at once, also without a
     * connection. The rest is read while it plays ([fill]).
     */
    suspend fun resume(saved: suspend () -> ResumePoint?): ResumePoint? = starting {
        val point = saved() ?: return@starting null
        currentCoroutineContext().ensureActive()
        val source = point.list?.source ?: point.stationId?.let(Source::station)
        if (source == null && point.key == null) return@starting null
        begin(source?.let { Run(it) })
        run?.resumed = point
        run?.at = At(0, point.list?.row?.takeIf { it.isNotEmpty() })
        run?.over = point.list?.over == true
        expected = ref(point.song(), point.playedFrom)
        if (point.key != null) {
            entries[point.key] = Queued(point.song(), point.playedFrom)
            queued = queued.filter { it.key != point.key }
            if (point.positionMs > 0) heardKey = point.key
            player.loaded(listOf(point.song()))
        }
        // The songs of a list say it themselves.
        if (point.key != null || point.stationId != null) unchecked = true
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

    private fun begin(next: Run?) {
        // It was queued into an empty player and never had its turn.
        playing?.takeIf { it.key != heardKey && it !in queued }?.let { queued = listOf(it) + queued }
        run?.job?.cancel()
        run = next
        expected = null
        leaving = null
        failures = 0
        player.started()
    }

    private fun ref(song: Song, source: Source) = MediaIds.parseTrack(MediaIds.track(song, source))

    /** What to save of a list to find [row] in it again, or null when no list plays. Without a row: where the list is while a queued song plays. */
    fun listPoint(row: String? = run?.at?.row): ListPoint? {
        val run = run ?: return null
        val list = run.list ?: return run.resumed?.list?.takeIf { it.row == row.orEmpty() }?.copy(over = run.over)
        val place = if (row == null) -1 else list.placeOf(row) ?: return null
        return ListPoint(run.source, row.orEmpty(), place, list.began, list.seed, list.mixed, run.over)
    }

    // --- The songs the user queues ---------------------------------------------------------------

    /**
     * What was saved: these come after what is queued already. An empty player stays empty, because
     * what played last comes before them ([resume]).
     */
    fun restore(queued: List<Queued>, repeat: Repeat) {
        this.queued += queued
        queued.forEach { entries[it.key] = it }
        player.loaded(queued.map { it.song })
        unchecked = queued.isNotEmpty()
        this.repeat = repeat
        player.repeatOne(repeat == Repeat.ONE)
        if (player.size > 0) fill()
    }

    /**
     * Queues a song behind the ones queued before, or in front of them ([first]). In an empty player
     * it waits for play. It counts as played [from] there.
     */
    fun enqueue(song: Song, from: Source, first: Boolean = false) {
        val new = Queued(song.copy(key = newKey()), from)
        player.loaded(listOf(song))
        entries[new.key] = new
        change(if (first) listOf(new) + queued else queued + new)
        // What was over waited for a song to go on with.
        if (run?.waiting == true || (run == null && player.ended)) goOn()
    }

    /** Takes a queued song out, if it is still to come. */
    fun dequeue(key: String) {
        val entry = queued.find { it.key == key } ?: return
        entries.remove(key)
        change(queued - entry)
    }

    /**
     * Puts a queued song before another one, or last without one. They are named, and not counted,
     * because the queue may have gone on since the user saw it. When the other one plays by now, the
     * song comes first.
     */
    fun move(key: String, before: String?) {
        val entry = queued.find { it.key == key } ?: return
        if (before == key) return
        val others = queued - entry
        val to = when {
            before == null -> others.size
            before == current?.key -> 0
            else -> others.indexOfFirst { it.key == before }
        }
        if (to >= 0) change(others.take(to) + entry + others.drop(to))
    }

    /** Takes all queued songs out that are still to come. */
    fun clearQueued() {
        queued.forEach { entries.remove(it.key) }
        change(emptyList())
    }

    private fun change(queued: List<Queued>) {
        this.queued = queued
        // First, so the player does not ask for each song that is next for a moment.
        player.changed()
        fill()
    }

    // --- Shuffle and repeat ----------------------------------------------------------------------

    /**
     * Mixes what is still to come of a list, with the part that has to be read first, or goes on in
     * the list's order after the current song. A station has its own order.
     */
    fun shuffle(on: Boolean) {
        val run = run ?: return
        if (run.source.isStation || on == shuffled) return
        val list = run.list
        val saved = run.resumed
        player.changed()
        when {
            list != null && on -> {
                run.shuffling = true
                mix(run)
            }
            run.shuffling -> run.shuffling = false
            list != null -> inOrder(run, list)
            // Its songs are not here yet, so only how they will be ordered changes.
            saved?.list != null -> {
                val point = saved.list
                val mark = if (on) ListQueue.Mark(point.row, point.place) else null
                run.resumed = saved.copy(list = point.copy(seed = if (on) newSeed() else null, mixed = mark))
                run.job?.cancel()
                run.job = null
                fill()
            }
        }
    }

    /** Shuffles what is still to come once all of the list is here. Until then it goes on in order. */
    private fun mix(run: Run) {
        val list = run.list ?: return
        if (!list.more) {
            run.shuffling = false
            dropSource(from = player.index + 1)
            run.reorder(list.shuffled(newSeed(), run.at.row))
            fill()
            return
        }
        load(run, { readAll(run.source, list.next) }) { (pages, failure) ->
            pages.forEach { list.take(it) }
            if (failure != null && run.shuffling) {
                run.shuffling = false
                player.problem("Could not load the whole list, so it is not shuffled.")
            }
            if (run.shuffling) mix(run) else fill()
            if (run.waiting) goOn(failure)
        }
    }

    private fun inOrder(run: Run, list: ListQueue) {
        dropSource(from = player.index + 1)
        // Going back leads through the list, and to the queued songs since its last one.
        var keep = player.index
        if (current?.key != null) while (keep > 0 && player.trackAt(keep - 1)?.key != null) keep--
        if (keep > 0) player.remove(0, keep)
        run.reorder(list.inOrder())
        fill()
    }

    private fun Run.reorder(list: ListQueue) {
        rounds.clear()
        rounds[at.round] = list
    }

    /** Takes the songs of the source out of the line, from this index on. The queued ones come before them. */
    private fun dropSource(from: Int) {
        val first = (from until player.size).firstOrNull { player.trackAt(it)?.key == null } ?: return
        player.remove(first, player.size)
    }

    /** "All" is for lists. A station goes on by itself, so it does nothing there. */
    fun repeat(repeat: Repeat) {
        this.repeat = repeat
        player.repeatOne(repeat == Repeat.ONE)
        val run = run
        if (run != null && repeat != Repeat.ALL) {
            val next = (player.index + 1 until player.size).firstOrNull { i -> player.trackAt(i).let { it != null && it.round > run.at.round } }
            if (next != null) {
                player.changed()
                player.remove(next, player.size)
            }
            run.rounds.keys.removeAll { it > run.at.round }
        }
        fill()
    }

    /** The list once more, in a new order when it is shuffled. */
    private fun again(list: ListQueue): ListQueue {
        if (list.seed == null) return list.again(null)
        var next = list.again(newSeed())
        // Not the song that was just played.
        repeat(MAX_TRIES) { if (next.songs.first().row == list.songs.last().row) next = list.again(newSeed()) }
        return next
    }

    // --- What comes next -------------------------------------------------------------------------

    /** Gives the player more songs when it needs them. Call it for each song that starts. */
    fun fill() {
        if (!arrived()) return
        line()
        checkBans()
        val run = run ?: return
        val list = run.list
        when {
            run.source.isStation -> if (stationQueue.needsRefill(player.index, player.size - queued.size)) refill(run)
            list == null -> find(run)
            list.after(run.at.row, READ_WHEN_LEFT + 1).size > READ_WHEN_LEFT -> Unit
            list.more -> readOn(run, list)
            needsTop(run, list) -> readTop(run, list)
        }
    }

    /** Whether the player has what was started last. */
    private fun arrived(): Boolean {
        if (expected != null && expected == current) expected = null
        return expected == null
    }

    /** Puts what is known into the player: the queued songs after the current one, and then the source. */
    private fun line() {
        leaving?.let { gone ->
            if (current == gone) return@let
            leaving = null
            (player.index - 1 downTo 0).find { player.trackAt(it) == gone }?.let(player::remove)
        }
        settle()
        arrange()
        run?.let(::feed)
    }

    /** Takes in where the player is: a queued song that plays is no longer to come, and one the user went back from is. */
    private fun settle() {
        val run = run
        val now = current
        if (now?.key != null) {
            queued = queued.filter { it.key != now.key }
            // A station brings its songs back by itself, so this one has had its turn.
            if (run?.source?.isStation == true) {
                for (i in player.size - 1 downTo player.index + 1) {
                    if (player.trackAt(i).let { it?.key == null && it?.trackId == now.trackId }) player.remove(i)
                }
            }
        }
        val back = (player.index + 1 until player.size).mapNotNull { player.trackAt(it)?.key?.let(entries::get) }.filter { it !in queued }
        if (back.isNotEmpty()) queued = back + queued
        if (run != null) (player.index downTo 0).firstNotNullOfOrNull { run.at(it) }?.let { run.at = it }
    }

    /** The place in the list of the song at [index], or null when it is not one of the list. */
    private fun Run.at(index: Int): At? = player.trackAt(index)
        ?.takeIf { ref -> ref.key == null && ref.row != null && rounds[ref.round]?.placeOf(ref.row) != null }
        ?.let { At(it.round, it.row) }

    /** Puts the queued songs right after the current one. What is there already is left alone, so the player keeps what it has loaded. */
    private fun arrange() {
        if (player.size == 0) {
            val first = queued.firstOrNull() ?: return
            player.pause()
            player.stop()
            player.add(0, listOf(first.song), first.from)
            return line()
        }
        for (i in player.size - 1 downTo player.index + 1) {
            val key = player.trackAt(i)?.key ?: continue
            if (queued.none { it.key == key }) player.remove(i)
        }
        queued.forEachIndexed { n, entry ->
            val to = player.index + 1 + n
            if (player.trackAt(to)?.key == entry.key) return@forEachIndexed
            val from = (0 until player.size).find { player.trackAt(it)?.key == entry.key }
            when {
                from == null -> player.add(to, listOf(entry.song), entry.from)
                from < player.index -> player.move(from, to - 1)
                else -> player.move(from, to)
            }
        }
    }

    /** Keeps enough songs of the list around the current one in the player. */
    private fun feed(run: Run) {
        if (player.size == 0 || run.list == null) return
        val coming = (player.index + 1 until player.size).asSequence().mapNotNull { run.at(it) }.take(AHEAD / 2).count()
        if (coming < AHEAD / 2) {
            val last = (player.size - 1 downTo 0).firstNotNullOfOrNull { run.at(it) } ?: run.at
            val list = run.rounds.getValue(last.round)
            val next = list.after(last.row, AHEAD)
            add(run, player.size, next, last.round)
            // The list repeats: one more round, when this is not that already.
            if (repeat == Repeat.ALL && next.size < AHEAD && !list.more && last.round == run.at.round) {
                val round = last.round + 1
                val following = run.rounds[round] ?: if (list.fromTop && !list.isEmpty) again(list) else null
                if (following != null) {
                    run.rounds[round] = following
                    add(run, player.size, following.after(null, AHEAD), round)
                }
            }
        }
        if (player.index < BEHIND_LEFT) {
            val first = (0 until player.size).firstNotNullOfOrNull { run.at(it) }
            // Without a song of the list in the player, the one it is at comes before the queued ones.
            val before = if (first == null) run.list?.upTo(run.at.row, BEHIND) else run.rounds[first.round]?.before(first.row, BEHIND)
            add(run, 0, before.orEmpty(), (first ?: run.at).round)
        }
    }

    private fun add(run: Run, at: Int, songs: List<Song>, round: Int) {
        if (songs.isNotEmpty()) player.add(at, songs.inRound(round), run.source)
    }

    private fun List<Song>.inRound(round: Int) = if (round == 0) this else map { it.copy(round = round) }

    /** The player has played its last song. */
    fun onEnded() {
        expected = null
        goOn()
    }

    /** The user wants to hear something, wherever they pressed play. */
    fun onPlay() {
        run?.over = false
    }

    /** A song makes sound: so it can be played, and there is a connection to ask again what failed. */
    fun onHeard() {
        if (!arrived()) return
        run?.over = false
        failures = 0
        // It was left, and only waited for the next one to be here.
        if (leaving != null && leaving == current) return goOn()
        heardKey = current?.key
        fill()
    }

    /** The user went to another place, so nothing waits for the next song any more. */
    fun onSeek() {
        run?.waiting = false
        run?.over = false
    }

    private fun refill(run: Run) = load(run, {
        val leaving = hiding.toSet()
        loadStation(run.source.id.orEmpty()).map { songs -> songs.filter { it.id to run.source.id !in leaving } }
    }) { result ->
        player.loaded(result.getOrNull().orEmpty())
        val songs = result.getOrNull().orEmpty().filter { !isBanned(it) && it.id to run.source.id !in hiding }
        // The queued songs count as if the station had played them.
        val line = List(player.size) { player.trackAt(it)?.trackId.orEmpty() }
        val next = stationQueue.next(songs, { it.id }, line, player.index)
        if (next.isNotEmpty()) player.add(player.size, next, run.source)
        if (run.waiting) goOn(result.exceptionOrNull() ?: if (next.isEmpty()) IOException("No songs") else null)
    }

    /** Reads the next page. A page can have only songs that are left out: then the one after it too. */
    private fun readOn(run: Run, list: ListQueue) = load(run, {
        read(run.source, list.next) { page -> page.songs.all(::isBanned) }
    }) { (pages, failure) ->
        pages.forEach { list.take(it) }
        line()
        if (run.waiting) goOn(failure)
    }

    /** The list repeats, but was resumed in the middle, so its start was never read. */
    private fun needsTop(run: Run, list: ListQueue) =
        repeat == Repeat.ALL && !list.more && !list.fromTop && run.at.round + 1 !in run.rounds

    private fun readTop(run: Run, list: ListQueue) = loadTop(run, list, if (list.seed == null) null else newSeed()) { top, failure ->
        if (repeat == Repeat.ALL && failure == null) run.rounds[run.at.round + 1] = top ?: list.again(null)
        line()
        if (run.waiting) goOn(failure)
    }

    /** The list from its first song on, for its next round. All of it when it is shuffled. */
    private fun loadTop(run: Run, list: ListQueue, seed: Long?, then: (ListQueue?, Throwable?) -> Unit) =
        load(run, { read(run.source, 0) { seed != null } }) { (pages, failure) ->
            val top = ListQueue(run.source, seed = seed, banned = ::isBanned)
            pages.forEach { top.take(it) }
            then(top.takeIf { !it.isEmpty && (seed == null || !it.more) }, failure)
        }

    private suspend fun readAll(source: Source, from: Int) = read(source, from) { true }

    /** The page at [from], and those after it while [goOn] says so. With why it stopped when a page could not be read. */
    private suspend fun read(source: Source, from: Int, goOn: (SongPage) -> Boolean): Pair<List<SongPage>, Throwable?> {
        val pages = mutableListOf<SongPage>()
        var next = from
        do {
            val page = loadPage(source, next, PAGE).getOrElse { return pages to it }
            pages += page
            next = page.next
        } while (page.more && page.songs.isNotEmpty() && goOn(page))
        return pages to null
    }

    private fun ListQueue.take(page: SongPage) {
        read(page)
        player.loaded(page.songs)
    }

    /** The current song is over: to the next one, or the end. [failure] is why the next one could not be read. */
    private fun goOn(failure: Throwable? = null) {
        val run = run
        run?.waiting = false
        line()
        val list = run?.list
        when {
            player.index + 1 < player.size -> next()
            run == null -> if (current?.key != null || leaving != null) empty()
            failure != null -> {
                // Pausing and stopping, so that play tries again.
                player.pause()
                player.stop()
                player.problem("Could not load more songs of ${run.source.name.ifEmpty { "this station" }}.")
            }
            run.source.isStation || list == null || list.more || needsTop(run, list) -> {
                run.waiting = true
                player.waiting()
                // Not a sound more of a song that was banned.
                if (leaving != null) player.stop()
                when {
                    run.source.isStation -> refill(run)
                    list == null -> find(run)
                    list.more -> readOn(run, list)
                    else -> readTop(run, list)
                }
            }
            else -> finish(run, list)
        }
    }

    private fun next() {
        val gone = leaving
        leaving = null
        player.goTo(player.index + 1)
        if (gone != null) (player.index - 1 downTo 0).find { player.trackAt(it) == gone }?.let(player::remove)
        line()
    }

    /** The list is over: back to its first song, which waits there paused. */
    private fun finish(run: Run, list: ListQueue) {
        player.pause()
        player.newRound()
        if (list.fromTop) return startOver(run, list)
        // It was resumed in the middle, so its start was never read.
        loadTop(run, list, list.seed) { top, _ -> startOver(run, top ?: list) }
    }

    private fun startOver(run: Run, list: ListQueue) {
        list.restart()
        if (list.isEmpty) {
            end()
            empty()
        } else {
            run.over = true
            show(run, list, null)
        }
    }

    private fun show(run: Run, list: ListQueue, row: String?) {
        val (songs, index) = list.around(row, BEHIND, AHEAD)
        run.rounds.clear()
        run.rounds[run.at.round] = list
        leaving = null
        player.set(songs.inRound(run.at.round), list.source, index)
    }

    /** Nothing is left to play. */
    private fun empty() {
        leaving = null
        player.pause()
        player.stop()
        player.clear()
    }

    /** Finds the place in the list where playback was, from the [ListPoint] that was saved. */
    private fun find(run: Run) {
        val point = run.resumed ?: return
        val saved = point.list ?: return
        val whole = saved.seed != null || run.source.recent
        load(run, { read(saved, from = if (whole) 0 else (saved.place - BEHIND).coerceAtLeast(0)) }) { result ->
            val page = result.getOrElse {
                if (run.waiting) goOn(it)
                return@load
            }
            val list = ListQueue(run.source, saved.began, saved.seed, page.at, ::isBanned, saved.mixed)
            list.take(page)
            run.resumed = null
            run.rounds[0] = list
            if (point.key != null) {
                run.at = At(0, list.rowAt(saved.row, saved.place))
            } else {
                val song = point.song()
                list.keep(song, saved.place)
                val now = page.songs.find { it.row == saved.row } ?: song
                // Banned since it was saved.
                if (isBanned(now) && (saved.row != saved.began || banned[now.id] == true)) drop(now.id)
            }
            if (run.waiting) goOn() else fill()
        }
    }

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
            val found = saved.seed == null && (next > last || saved.row.isEmpty() || page.songs.any { it.row == saved.row })
            if (!more || found) return Result.success(SongPage(songs, at, next, more))
        }
    }

    /** Loads for [run], one thing at a time. [then] is left out when something else plays by then. */
    private fun <T> load(run: Run, what: suspend () -> T, then: (T) -> Unit) {
        if (run.job != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = what()
            // A request that was cancelled can still give a result.
            ensureActive()
            run.job = null
            if (this@PlaybackQueue.run !== run) return@launch
            then(result)
            // Shuffle was switched on while this loaded.
            if (this@PlaybackQueue.run === run && run.shuffling) mix(run)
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

    /**
     * Takes a song off a station: what is here of it from that station, also when the user queued it.
     * [sent] tells the server.
     */
    fun hide(trackId: String, stationId: String? = source?.takeIf { it.isStation }?.id, sent: suspend () -> Unit) {
        if (stationId == null) return
        hiding += trackId to stationId
        scope.launch {
            sent()
            hiding -= trackId to stationId
        }
        drop { it.trackId == trackId && it.stationId == stationId }
    }

    /** Drops all copies of a song: a small station has it queued more than once, a playlist can. */
    private fun drop(trackId: String) {
        run?.apply {
            rounds.forEach { (round, list) ->
                if (round == at.round && at.row != null && isSong(at.row, trackId)) at = At(round, list.rowBefore(at.row, trackId))
                list.remove(trackId)
            }
        }
        drop { it.trackId == trackId }
    }

    private fun Run.isSong(row: String?, trackId: String) = list?.songs?.any { it.row == row && it.id == trackId } == true

    private fun drop(gone: (MediaIds.TrackRef) -> Boolean) {
        val now = current?.takeIf(gone)
        if (now != null) player.endListen(Listen.EndReason.REMOVED)
        val out = queued.filter { entry -> ref(entry.song, entry.from)?.let(gone) == true }
        out.forEach { entries.remove(it.key) }
        queued = queued - out.toSet()
        for (i in player.size - 1 downTo 0) {
            if (i != player.index && player.trackAt(i)?.let(gone) == true) player.remove(i)
        }
        if (run?.list?.let { it.isEmpty && !it.more } == true) end()
        if (now == null) return fill()
        entries.remove(now.key)
        // It leaves when the next one is there: a player that loses its last song would go to its first one.
        leaving = now
        goOn()
        fill()
    }

    /** Leaves out what was banned since it was saved. A banned song the user picked stays. */
    private fun checkBans() {
        if (!unchecked || checking != null) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = loadBans()
            ensureActive()
            checking = null
            result.onSuccess { ids ->
                unchecked = false
                drop { ref ->
                    val since = if (ref.key == null) ref.stationId != null else entries[ref.key]?.song?.banned == false
                    since && ref.trackId in ids && banned[ref.trackId] != false
                }
            }
        }
        checking = job
        job.start()
    }

    /**
     * The server cannot serve the current song (gone, or a file it cannot decode). A station drops
     * it. A list passes over it. Both stop when [MAX_FAILURES] in a row fail: then it is not the song.
     */
    fun onUnplayable() {
        // The song that waits after the end of the list, for one.
        if (!player.wantsToPlay) return
        val station = run?.source?.isStation == true
        player.endListen(Listen.EndReason.STOPPED)
        if (++failures >= if (station) MAX_FAILURES + 1 else MAX_FAILURES) {
            failures = 0
            player.pause()
            player.problem("Playback stopped: several songs in a row could not be played.")
            return
        }
        if (station && current?.key == null) leaving = current
        goOn()
        if (!player.wantsToPlay && run?.source?.isStation != true) player.problem("The last song could not be played.")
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
        checking?.cancel()
        checking = null
        unchecked = false
        end()
        queued = emptyList()
        entries.clear()
        heardKey = null
        banned.clear()
        repeat(Repeat.OFF)
    }

    private fun end() {
        run?.job?.cancel()
        run = null
        expected = null
    }

    private fun isBanned(song: Song) = banned[song.id] ?: song.banned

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

        /** How often to look for an order that does not begin with the song that ended the last one. */
        const val MAX_TRIES = 5
    }
}
