package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.api.models.Listen
import io.github.felixclements.ownwave.data.Beyond
import io.github.felixclements.ownwave.data.ListPoint
import io.github.felixclements.ownwave.data.ResumePoint
import io.github.felixclements.ownwave.data.SimilarSongs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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

    /** Something that is shown is another than before, and the songs may be the same. */
    fun updated()
}

/** A list to start: at the row [from], or at its first song, or all of it [shuffle]d. */
class ListStart(val list: SongList, val from: String? = null, val shuffle: Boolean = false)

/** How the station of a song started. */
enum class SongStart {
    STARTED,

    /** The song played already, and goes on as the first of its station. */
    PLAYS_ON,

    /** The station played already. */
    PLAYING,

    /** All of its songs are banned or hidden: what played goes on. */
    EMPTY,
}

/** Something else was started before this was loaded. */
class Superseded : CancellationException("Something else was started")

/**
 * What the player plays and what comes after it: a station, which never ends ([StationQueue]), or a
 * list, which ends after its last song ([ListQueue]), and before that the songs the user queued. After a
 * list songs can follow that sound like it ([SimilarQueue]) (ADR 0010). It belongs to the service, so it goes on without a screen. Plain Kotlin, so it is unit tested
 * without a player. Main thread only.
 *
 * The player gets only a part of a long list, and more of it as it gets near the end of that part.
 * Everything that is loaded belongs to the [Run] it was loaded for, so a late answer cannot change
 * what was started after it, also not when that is the same list or station again.
 *
 * The player has one line of songs: those of the source, with the queued ones right after the current
 * song, and the similar ones behind the last one of the list. What is queued is kept here ([queued]) and the line follows it ([line]). A queued song in it has
 * a key and no row, so it is never taken for the place where the list is ([At]).
 *
 * While the server cannot be asked, only songs that are on the phone are in that line ([reachChanged]).
 */
class PlaybackQueue(
    private val player: QueuePlayer,
    private val scope: CoroutineScope,
    private val loadStation: suspend (String) -> Result<List<Song>>,
    private val loadPage: suspend (Source, Int, Int) -> Result<SongPage>,
    /** The ids of all songs the user banned. */
    private val loadBans: suspend () -> Result<Set<String>> = { Result.success(emptySet()) },
    /** Songs that sound like the first ones, without the second ones. */
    private val findSimilar: suspend (List<String>, List<String>) -> Result<List<Song>> = { _, _ -> Result.success(emptyList()) },
    private val newSeed: () -> Long = Random::nextLong,
    private val newKey: () -> String = { Random.nextLong().toULong().toString(36) },
    /** Whether a song is on the phone. */
    private val isHere: (String) -> Boolean = { true },
    /** Why the server cannot be asked, for the user, or null. */
    private val whyNot: () -> String? = { null },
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

        /** A station that takes the songs of the server again, also when it has enough. */
        var renews = false

        /** See [PlaybackQueue.over]. */
        var over = false

        /** What follows the list, and what the user reads that it sounds like. */
        var similar = SimilarQueue()
        var like: String? = null

        /** Tells whether what is saved in two files belongs together. */
        var similarId = ""

        /** The request for similar songs. */
        var asking: Job? = null

        /** The list is over and nothing follows yet: this ends the wait. */
        var patience: Job? = null

        /** The song during which they were asked for last. For it nothing follows when [none] or [failed]. */
        var askedIn: MediaIds.TrackRef? = null
        var none = false
        var failed = false

        /** The songs of the list from its start on, when it was resumed in the middle, and where to read on. */
        val read = HashSet<String>()
        var readFrom: Int? = 0

        fun cancel() {
            job?.cancel()
            stopAsking()
        }

        fun stopAsking() {
            asking?.cancel()
            asking = null
            stopWaiting()
        }

        fun stopWaiting() {
            patience?.cancel()
            patience = null
        }

        /** The list starts over: nothing is known of what follows it then. */
        fun forgetSimilar() {
            stopAsking()
            similar = SimilarQueue()
            askedIn = null
            none = false
            failed = false
        }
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

    /** Those that wait until the server can be asked again. */
    val away: List<Queued> get() = if (whyNot() == null) emptyList() else queued.filterNot { canPlay(it.song.id) }

    /** Those that can come next. */
    private val ready: List<Queued> get() = if (whyNot() == null) queued else queued.filter { canPlay(it.song.id) }

    /** A queued song that could not be loaded without the server, until the player goes to another one. */
    private var passed: Queued? = null

    /** Songs were left out that can be played again. */
    private var isBack = false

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

    /** Whether similar songs follow a list. */
    var playOn = false
        private set

    /** The last songs that counted as played since the source was started, the latest last. Similar songs go by them. */
    private var counted = listOf<String>()

    /** The last one that made a sound. */
    private var sounded: String? = null

    val source: Source? get() = run?.source

    /** What the user hears, apart from queued songs: the source, or the similar songs after it. */
    val shown: Source? get() = run?.let { if (it.similar.beyond) it.similarSource() else it.source }

    /** Whether the list is over and similar songs play. */
    val beyond: Boolean get() = run?.similar?.beyond == true

    /** Whether the list is over, and waits for what follows. */
    val waitsForSimilar: Boolean get() = run?.patience != null

    /** Whether similar songs were asked for during this song, and there are none. */
    val noneSimilar: Boolean get() = run?.let { it.none && it.askedIn == current } == true

    /** What the similar songs after the list are called. */
    val similarName: String? get() = run?.takeIf { !it.source.isStation && (it.list != null || it.like != null) }?.similarSource()?.name

    /** Whether more is to come than was read: a station always goes on. */
    val hasMore: Boolean get() = run?.let { it.list?.more ?: true } == true

    /** Whether the player still has what played before. */
    val isChanging: Boolean get() = expected != null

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
        val list = ListQueue(source, began, if (start.shuffle) newSeed() else null, banned = ::isBanned, here = ::canPlay)
        val songs = start.list.songs.toMutableList()
        if (songs.isNotEmpty() || !start.list.loaded.more) list.read(start.list.loaded)
        while (list.more && (start.shuffle || !list.isPlayable)) {
            val page = loadPage(source, list.next, PAGE).getOrElse { return Result.failure(it) }
            list.read(page)
            songs += page.songs
        }
        currentCoroutineContext().ensureActive()
        return when {
            list.isEmpty -> Result.failure(IOException("There is nothing to play here."))
            !list.isPlayable -> Result.failure(IOException("${whyNot().orEmpty()} Nothing of this list is on this phone.".trim()))
            else -> Result.success(list to songs)
        }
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
        counted = point.counted
        point.follow?.let { follow ->
            run?.similar = SimilarQueue(follow.songs, point.beyond != null, point.beyond?.song?.id)
            run?.similarId = follow.id
            run?.like = follow.source.name
            player.loaded(follow.songs)
        }
        expected = ref(point.song(), point.playedFrom)
        if (point.key != null) {
            entries[point.key] = Queued(point.song(), point.playedFrom)
            queued = queued.filter { it.key != point.key }
            if (point.positionMs > 0) heardKey = point.key
            player.loaded(listOf(point.song()))
        }
        // The songs of a list say it themselves.
        if (point.key != null || point.stationId != null || point.follow != null) unchecked = true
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
        replace(next)
        player.started()
    }

    private fun replace(next: Run?) {
        run?.cancel()
        run = next
        expected = null
        leaving = null
        failures = 0
        counted = emptyList()
        sounded = null
    }

    private fun ref(song: Song, source: Source) = MediaIds.parseTrack(MediaIds.track(song, source))

    /** What to save of a list to find [row] in it again, or null when no list plays. Without a row: where the list is while a queued song plays. */
    fun listPoint(row: String? = run?.at?.row): ListPoint? {
        val run = run ?: return null
        val list = run.list ?: return run.resumed?.list?.takeIf { it.row == row.orEmpty() }?.copy(over = run.over)
        val place = if (row == null) -1 else list.placeOf(row) ?: return null
        return ListPoint(run.source, row.orEmpty(), place, list.began, list.seed, list.mixed, run.over)
    }

    /**
     * What to save of the similar songs: those to come, and as many before them as the player gets.
     * They change seldom, so they are not in the file that has the position.
     */
    val similarSongs: SimilarSongs?
        get() = run?.takeIf { it.similar.songs.isNotEmpty() || it.similar.beyond }?.let { run ->
            SimilarSongs(run.similarId, run.similarSource(), run.similar.before(null, BEHIND) + run.similar.toCome)
        }

    /**
     * Adds to [point], which has the song that plays, what it takes to go on after the list. While a
     * similar song plays, the rest says where the list was: at its last song, from the start. That is
     * what an older app goes on with.
     */
    fun withSimilar(point: ResumePoint): ResumePoint {
        val run = run?.takeIf { !it.source.isStation } ?: return point
        val saved = point.copy(counted = counted, follow = similarSongs)
        val similar = run.similar
        return when {
            point.key != null -> saved.copy(beyond = if (similar.beyond) Beyond(similar.songs.find { it.id == similar.at }) else null)
            current?.isSimilar != true -> saved
            else -> {
                val song = point.song()
                val last = run.list?.let { list -> list.songs.find { it.row == run.at.row } } ?: run.resumed?.takeIf { it.key == null }?.copy(beyond = null)?.song() ?: song
                saved.copy(
                    trackId = last.id,
                    title = last.title,
                    artist = last.artist,
                    album = last.album,
                    durationMs = last.durationMs,
                    positionMs = 0,
                    artists = last.artists,
                    releaseId = last.releaseId,
                    list = listPoint() ?: ListPoint(run.source, "", -1),
                    beyond = Beyond(song, point.positionMs),
                )
            }
        }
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
        if (run?.waiting == true || waitsForSimilar || (run == null && player.ended)) goOn()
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
        // In the list's order there can be songs after the last shuffled one.
        if (run.patience != null) goOn()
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
        // The list was over, so all of it still is.
        if (run.similar.beyond) run.at = At(run.at.round, run.list?.songs?.lastOrNull()?.row)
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
        // The list starts again instead, or it is over now.
        if (run != null && run.patience != null && !run.playsOn) goOn()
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
            // The list is behind it, also when it has grown since.
            run.similar.beyond && run.playsOn && list != null -> Unit
            run.source.isStation -> if (run.renews || stationQueue.needsRefill(player.index, player.size - ready.size)) refill(run)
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
        if (whyNot() != null) passAway() else if (isBack) bringBack()
        arrange()
        run?.let(::feed)
    }

    /** Takes out what is to come and cannot be played without the server. A list and similar songs keep it, and a station gets others. */
    private fun passAway() = removeNext { ref -> ref.key == null && !canPlay(ref.trackId) }

    private fun removeNext(which: (MediaIds.TrackRef) -> Boolean) {
        var to = player.size
        while (to > player.index + 1) {
            if (player.trackAt(to - 1)?.let(which) != true) {
                to--
                continue
            }
            var from = to - 1
            while (from > player.index + 1 && player.trackAt(from - 1)?.let(which) == true) from--
            player.remove(from, to)
            to = from
        }
    }

    /** What was left out of a list has its place again. What is next already stays, so that the player keeps what it has loaded. */
    private fun bringBack() {
        isBack = false
        val run = run ?: return
        val coming = run.list?.after(run.at.row, AHEAD)?.iterator() ?: return
        val first = (player.index + 1 until player.size).firstOrNull { i ->
            val ref = player.trackAt(i)
            when {
                ref == null || ref.key != null -> false
                coming.hasNext() -> run.at(i) != At(run.at.round, coming.next().row)
                else -> !ref.isSimilar
            }
        }
        if (first != null) dropSource(first)
    }

    /**
     * The server can be asked again, or no longer, or other songs are on the phone now. The current song
     * goes on, and what comes after it changes. What was waited for from the server comes from the
     * phone, or the other way round.
     */
    fun reachChanged() {
        isBack = whyNot() == null
        val run = run
        if (run != null) {
            run.renews = isBack && run.source.isStation
            run.job?.cancel()
            run.job = null
            run.asking?.cancel()
            run.asking = null
            run.askedIn = null
            run.failed = false
        }
        checking?.cancel()
        checking = null
        player.changed()
        if (run != null && (run.waiting || run.patience != null)) goOn() else fill()
        if (run != null && run.shuffling && run.job == null) mix(run)
        player.updated()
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
            // So do similar songs, once.
            if (run != null && run.similar.toCome.any { it.id == now.trackId }) {
                run.similar.remove(now.trackId)
                removeSimilar(from = player.index + 1) { it == now.trackId }
            }
        }
        if (passed != null && passed?.key != now?.key) returnPassed()
        val back = (player.index + 1 until player.size).mapNotNull { player.trackAt(it)?.key?.let(entries::get) }.filter { it !in queued }
        if (back.isNotEmpty()) queued = back + queued
        if (run != null) place(run)
    }

    private fun returnPassed() {
        passed?.let { if (it !in queued) queued = listOf(it) + queued }
        passed = null
    }

    /** Where the player is in the list, or in what follows it. */
    private fun place(run: Run) {
        for (i in player.index downTo 0) {
            val ref = player.trackAt(i)?.takeIf { it.key == null } ?: continue
            if (ref.isSimilar) {
                // One that was banned is still there until the next one plays.
                if (ref.trackId in run.similar) run.similar.goTo(ref.trackId)
                return
            }
            val at = run.at(i) ?: continue
            if (at.round > run.at.round) {
                run.forgetSimilar()
                removeSimilar(from = 0)
            }
            run.at = at
            run.similar.leave()
            return
        }
    }

    private fun removeSimilar(from: Int, which: (String) -> Boolean = { true }) {
        for (i in player.size - 1 downTo from) {
            if (i != player.index && player.trackAt(i)?.takeIf { it.isSimilar }?.let { which(it.trackId) } == true) player.remove(i)
        }
    }

    /** The place in the list of the song at [index], or null when it is not one of the list. */
    private fun Run.at(index: Int): At? = player.trackAt(index)
        ?.takeIf { ref -> ref.key == null && ref.row != null && rounds[ref.round]?.placeOf(ref.row) != null }
        ?.let { At(it.round, it.row) }

    /** Puts the queued songs right after the current one. What is there already is left alone, so the player keeps what it has loaded. */
    private fun arrange() {
        val queued = ready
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

    /** Keeps enough songs of the list around the current one in the player, and the similar ones behind it. */
    private fun feed(run: Run) {
        if (player.size == 0) return
        if (!run.playsOn) removeSimilar(from = player.index + 1)
        if (run.list != null) feedList(run)
        if (run.playsOn) feedSimilar(run)
        if (player.index >= BEHIND_LEFT) return
        val first = (0 until player.size).firstNotNullOfOrNull { i -> player.trackAt(i)?.takeIf { (it.isSimilar && it.trackId in run.similar) || run.at(i) != null } }
        if (first?.isSimilar == true || (first == null && run.similar.beyond)) {
            // Without one of them in the player, the one it is at comes before the queued ones.
            val before = run.similar.before(first?.trackId, BEHIND)
            if (before.isNotEmpty()) player.add(0, before, run.similarSource())
            if (before.size < BEHIND) add(run, 0, run.list?.upTo(run.at.row, BEHIND).orEmpty(), run.at.round)
        } else {
            // Without a song of the list in the player, the one it is at comes before the queued ones.
            val before = if (first == null) run.list?.upTo(run.at.row, BEHIND) else run.rounds[first.round]?.before(first.row, BEHIND)
            add(run, 0, before.orEmpty(), first?.round ?: run.at.round)
        }
    }

    private fun feedList(run: Run) {
        val coming = (player.index + 1 until player.size).asSequence().mapNotNull { run.at(it) }.take(AHEAD / 2).count()
        if (coming >= AHEAD / 2) return
        val last = (player.size - 1 downTo 0).firstNotNullOfOrNull { run.at(it) } ?: run.at
        val list = run.rounds.getValue(last.round)
        val over = run.similar.beyond && last.round == run.at.round
        val next = if (over) emptyList() else list.after(last.row, AHEAD)
        val end = (player.index + 1 until player.size).firstOrNull { player.trackAt(it)?.isSimilar == true } ?: player.size
        add(run, end, next, last.round)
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

    /** Puts the similar songs that are to come behind the last song of the list, once that is in the player. */
    private fun feedSimilar(run: Run) {
        if (!run.similar.beyond) {
            val last = (player.size - 1 downTo 0).firstNotNullOfOrNull { run.at(it) } ?: run.at
            if (run.rounds.getValue(last.round).after(last.row, 1).isNotEmpty()) return
        }
        val there = (player.index + 1 until player.size).mapNotNullTo(HashSet()) { i -> player.trackAt(i)?.takeIf { it.isSimilar }?.trackId }
        val missing = run.similar.toCome.filter { it.id !in there && canPlay(it) }
        if (missing.isNotEmpty()) player.add(player.size, missing, run.similarSource())
    }

    private fun Run.similarSource(): Source {
        val list = list?.source ?: source
        // A song that was found by search is a list of its own, and gives its title.
        val name = like ?: Source.similar(list, rounds[0]?.songs?.firstOrNull()?.title?.takeIf { list.type == Source.SEARCH } ?: list.name).name.also { like = it }
        return Source(Source.SIMILAR, name = name, after = list)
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
        passed = null
        sounded = current?.trackId
        fill()
    }

    /** The user went to another place, so nothing waits for the next song any more. */
    fun onSeek() {
        run?.waiting = false
        run?.stopWaiting()
        run?.over = false
    }

    private fun refill(run: Run) = load(run, {
        val leaving = hiding.toSet()
        loadStation(run.source.id.orEmpty()).map { songs -> songs.filter { it.id to run.source.id !in leaving } }
    }) { result ->
        player.loaded(result.getOrNull().orEmpty())
        val renews = run.renews && whyNot() == null
        run.renews = false
        val songs = result.getOrNull().orEmpty().filter { !isBanned(it) && it.id to run.source.id !in hiding }
        // What came from the phone goes, but for the next song, which may be loaded already.
        if (renews && songs.isNotEmpty()) {
            (player.index + 1 until player.size).firstOrNull { player.trackAt(it)?.key == null }?.let { dropSource(from = it + 1) }
        }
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
            val top = ListQueue(run.source, seed = seed, banned = ::isBanned, here = ::canPlay)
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

    // --- What follows a list ---------------------------------------------------------------------

    /**
     * Whether similar songs follow now, or can once the list is at its end. "Repeat all" starts the
     * list again instead, and "repeat one" keeps to those that play already.
     */
    private val Run.playsOn: Boolean
        get() = playOn && !source.isStation && when {
            similar.beyond -> repeat != Repeat.ALL
            else -> repeat == Repeat.OFF && list?.let { !it.more && !it.isEmpty } == true
        }

    /** Whether similar songs follow a list. Switched off, one that plays is the last. */
    fun setPlayOn(on: Boolean) {
        if (on == playOn) return
        val waits = waitsForSimilar
        playOn = on
        run?.apply {
            askedIn = null
            if (!on) {
                asking?.cancel()
                asking = null
                similar.dropToCome()
            }
        }
        player.changed()
        if (waits) goOn() else fill()
    }

    /**
     * Call it now and then while a song makes sound, with whether it counts as played yet. Similar
     * songs are asked for here, early enough for the first one to be loaded before the list ends.
     */
    fun onProgress(counts: Boolean) {
        val now = current
        if (now == null || now == leaving || !arrived()) return
        if (counts && counted.lastOrNull() != now.trackId) counted = (counted - now.trackId + now.trackId).takeLast(GO_BY)
        val run = run ?: return
        if (!run.playsOn || run.askedIn == now) return
        val left = run.similar.toCome.size
        val due = when {
            run.similar.beyond -> left <= READ_WHEN_LEFT
            else -> counts && left == 0 && ready.isEmpty() && run.list?.after(run.at.row, 1)?.isEmpty() == true
        }
        if (due) ask(run)
    }

    private fun ask(run: Run) {
        if (run.asking != null) return
        run.askedIn = current
        run.none = false
        run.failed = false
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = similarTo(run)
            ensureActive()
            run.asking = null
            if (this@PlaybackQueue.run === run) answer(run, result)
        }
        run.asking = job
        job.start()
    }

    private suspend fun similarTo(run: Run): Result<List<Song>> {
        // Every song was skipped: the last one says at least what the user had chosen.
        val by = counted.filter { banned[it] != true }.ifEmpty { listOfNotNull(sounded?.takeIf { banned[it] != true }) }
        if (by.isEmpty()) return Result.success(emptyList())
        val list = run.list
        if (list == null || !list.fromTop || list.more) readWhole(run)?.let { return Result.failure(it) }
        val played = run.similar.songs.reversed() + list?.songs.orEmpty().reversed()
        return findSimilar(by, leftOut(queued.map { it.song } + listOfNotNull(playing?.song), played, list?.known.orEmpty() + run.read))
    }

    /** Reads which songs a list has that was resumed near its end, once. Returns why it could not; the next try goes on from there. */
    private suspend fun readWhole(run: Run): Throwable? {
        while (true) {
            val from = run.readFrom?.takeIf { it < MAX_LEFT_OUT } ?: return null
            val page = loadPage(run.list?.source ?: run.source, from, PAGE).getOrElse { return it }
            page.songs.mapTo(run.read) { it.id }
            run.readFrom = page.next.takeIf { page.more && page.songs.isNotEmpty() }
        }
    }

    private fun answer(run: Run, result: Result<List<Song>>) {
        val known = HashSet(run.list?.known.orEmpty() + run.read)
        run.similar.songs.mapTo(known) { it.id }
        queued.mapTo(known) { it.song.id }
        playing?.let { known += it.song.id }
        val fresh = result.getOrNull().orEmpty().filter { !isBanned(it) && known.add(it.id) }
        if (fresh.isNotEmpty()) {
            if (run.similar.songs.isEmpty() && !run.similar.beyond) run.similarId = newKey()
            run.similar.add(fresh)
            player.loaded(fresh)
        }
        run.none = result.isSuccess && fresh.isEmpty()
        if (run.patience != null) {
            if (fresh.isEmpty()) noneCame(run, failed = result.isFailure) else goOn()
        } else {
            line()
            player.updated()
        }
    }

    /** The list is over and nothing is here yet. It does not wait for long: music that starts by itself much later is a surprise. */
    private fun waitForSimilar(run: Run) {
        if (run.patience == null) {
            val job = scope.launch(start = CoroutineStart.LAZY) {
                delay(WAIT_FOR_SIMILAR_MS)
                if (this@PlaybackQueue.run !== run) return@launch
                run.asking?.cancel()
                run.asking = null
                noneCame(run, failed = true)
            }
            run.patience = job
            job.start()
            player.waiting()
            // Not a sound more of a song that was banned.
            if (leaving != null) player.stop()
        }
        ask(run)
    }

    private fun noneCame(run: Run, failed: Boolean) {
        run.askedIn = current
        run.none = !failed
        run.failed = failed
        val unplayable = failures > 0 && !run.similar.beyond
        goOn()
        if (unplayable && !player.wantsToPlay) lastFailed()
    }

    /**
     * Whether [onNext] does something on the last song that the player has: similar songs can follow,
     * or "repeat one" keeps the list from ending.
     */
    val goesOn: Boolean
        get() {
            val run = run ?: return false
            if (expected != null || run.source.isStation) return false
            return run.playsOn || (repeat == Repeat.ONE && run.list?.let { !it.more && it.after(run.at.row, 1).isEmpty() } == true)
        }

    /** Next, when the player has no next song. */
    fun onNext() {
        if (!goesOn || waitsForSimilar) return
        run?.over = false
        player.endListen(Listen.EndReason.NEXT)
        player.stop()
        goOn()
    }

    /**
     * Starts the station of a song, which [make] has the server make: it gives the id of the station,
     * and of the copy of the song that it has. If that song plays already, it plays on without a break
     * and what comes after it changes. Until the station can start, and when it cannot, what played goes on.
     */
    suspend fun startSongStation(songId: String, make: suspend () -> Pair<String, String?>): SongStart = starting {
        val (id, copy) = make()
        currentCoroutineContext().ensureActive()
        val source = Source.station(id)
        if (run?.source == source && player.size > 0 && arrived()) {
            player.play()
            return@starting SongStart.PLAYING
        }
        val songs = loadStation(id).getOrThrow().filterNot(::isBanned)
        currentCoroutineContext().ensureActive()
        val now = current
        val plays = now != null && arrived() && now != leaving && !player.ended && !waitsForSimilar && run?.waiting != true
        when {
            plays && (now.trackId == songId || now.trackId == copy) -> {
                playOnIn(source, songs.filter { it.id != now.trackId && it.id != copy })
                SongStart.PLAYS_ON
            }
            songs.isEmpty() -> SongStart.EMPTY
            else -> {
                begin(Run(source))
                player.loaded(songs)
                player.set(songs, source, 0)
                player.play()
                SongStart.STARTED
            }
        }
    }

    /** Goes on with a station from the current song. That one stays as it is, so it is one listen, of what it was started from. */
    private fun playOnIn(source: Source, songs: List<Song>) {
        replace(Run(source))
        dropSource(from = player.index + 1)
        if (player.index > 0) player.remove(0, player.index)
        player.changed()
        player.loaded(songs)
        if (songs.isNotEmpty()) player.add(player.size, songs, source)
        fill()
        player.play()
    }

    // --- The end of a song -----------------------------------------------------------------------

    /** The current song is over: to the next one, or the end. [failure] is why the next one could not be read. */
    private fun goOn(failure: Throwable? = null) {
        val run = run
        run?.waiting = false
        line()
        val list = run?.list
        val follows = run?.playsOn == true && !((run.none || run.failed) && run.askedIn == current)
        if (!follows || player.index + 1 < player.size) run?.stopWaiting()
        when {
            player.index + 1 < player.size -> next()
            run == null -> if (current?.key != null || leaving != null) {
                returnPassed()
                if (away.isNotEmpty()) player.problem("Playback stopped: the songs you queued are not on this phone. ${whyNot().orEmpty()}")
                empty()
            }
            failure != null || (list != null && run.isCut(list)) -> {
                // Pausing and stopping, so that play tries again.
                player.pause()
                player.stop()
                val what = run.source.name.ifEmpty { "this station" }
                player.problem(whyNot()?.let { "Playback stopped: nothing more of $what is on this phone. $it" } ?: "Could not load more songs of $what.")
            }
            follows -> waitForSimilar(run)
            run.source.isStation || list == null || (list.more && !run.similarEnds) || needsTop(run, list) -> {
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

    /** The list goes on, but with songs that cannot be played now. */
    private fun Run.isCut(list: ListQueue) = whyNot() != null && !similar.beyond && list.isCutAfter(at.row) && !list.more

    private fun next() {
        val gone = leaving
        leaving = null
        player.goTo(player.index + 1)
        if (gone != null) (player.index - 1 downTo 0).find { player.trackAt(it) == gone }?.let(player::remove)
        line()
    }

    /** Whether it was over before, and the similar songs are now. */
    private val Run.similarEnds: Boolean get() = similar.beyond && repeat != Repeat.ALL

    /**
     * The list is over: back to its first song, which waits there paused. That is silent, unless
     * similar songs have played: the music went on by itself, so the user does not expect it to end.
     */
    private fun finish(run: Run, list: ListQueue) {
        player.pause()
        if (run.similar.beyond && run.playsOn) {
            player.problem(if (run.failed) "Playback stopped: could not load more similar songs" else "Playback stopped: there are no more similar songs")
        } else if (run.playsOn && run.failed) {
            whyNot()?.let { player.problem("The list is over. Similar songs need your server. $it") }
        }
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
        run.forgetSimilar()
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
            }.let { if (it.isDownload && point.key == null) it.withRow(saved.row, point.trackId) else it }
            val list = ListQueue(run.source, saved.began, saved.seed, page.at, ::isBanned, saved.mixed, ::canPlay)
            list.take(page)
            run.resumed = null
            run.rounds[0] = list
            if (run.similar.beyond && !list.more) {
                run.at = At(0, list.songs.lastOrNull()?.row)
            } else if (point.key != null || run.similar.beyond) {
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

    /** The song has the row that it was saved with: the phone may have another name for that. */
    private fun SongPage.withRow(row: String, trackId: String): SongPage =
        if (songs.any { it.row == row }) this else songs.indexOfFirst { it.id == trackId }.let { i -> copy(songs = songs.mapIndexed { n, song -> if (n == i) song.copy(row = row) else song }) }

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
            if (!more || found) return Result.success(SongPage(songs, at, next, more, isDownload = page.isDownload))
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
            val before = goesOn
            then(result)
            // The last page can be empty: then the player has no new song that would tell.
            if (goesOn != before) player.updated()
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
            similar.remove(trackId)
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
        // Similar songs go on without the list.
        if (run?.let { r -> r.similar.songs.isEmpty() && r.list?.let { it.isEmpty && !it.more } == true } == true) end()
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
                run?.similar?.apply { songs.filter { it.id in ids && banned[it.id] != false }.forEach { remove(it.id) } }
                drop { ref ->
                    val since = if (ref.key == null) ref.stationId != null || ref.isSimilar else entries[ref.key]?.song?.banned == false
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
     * That does not count for a station whose downloaded file [isLost]: it has others, and they get fewer.
     */
    fun onUnplayable(isLost: Boolean = false) {
        // The song that waits after the end of the list, for one.
        if (!player.wantsToPlay) return
        val station = run?.source?.isStation == true
        player.endListen(Listen.EndReason.STOPPED)
        if (!(isLost && station) && ++failures >= if (station) MAX_FAILURES + 1 else MAX_FAILURES) {
            failures = 0
            player.pause()
            player.problem("Playback stopped: several songs in a row could not be played.")
            return
        }
        if (station && current?.key == null) leaving = current
        val said = beyond
        goOn()
        if (!player.wantsToPlay && run?.source?.isStation != true && !said && failures > 0) lastFailed()
    }

    /**
     * The current song is not on the phone, and the server cannot be asked for it: on to the next one
     * that is here, however many are not. It did not fail, so it keeps its place in the list, and one
     * that was queued is still to come.
     */
    fun onAway() {
        if (!player.wantsToPlay) return
        player.endListen(Listen.EndReason.STOPPED)
        passed = playing?.takeIf { it.key != heardKey }
        goOn()
    }

    private fun lastFailed() {
        failures = 0
        player.problem("The last song could not be played.")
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
        passed = null
        banned.clear()
        repeat(Repeat.OFF)
    }

    private fun end() {
        run?.cancel()
        run = null
        expected = null
    }

    private fun isBanned(song: Song) = banned[song.id] ?: song.banned

    private fun canPlay(trackId: String) = whyNot() == null || isHere(trackId)
    private fun canPlay(song: Song) = canPlay(song.id)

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

        /** Similar songs go by this many songs, and a list that is over waits this long for them. */
        const val GO_BY = 5
        const val WAIT_FOR_SIMILAR_MS = 10_000L

        /** How often to look for an order that does not begin with the song that ended the last one. */
        const val MAX_TRIES = 5
    }
}
