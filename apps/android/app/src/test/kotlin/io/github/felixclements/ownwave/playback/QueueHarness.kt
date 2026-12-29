package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.api.models.Listen.EndReason
import io.github.felixclements.ownwave.data.ResumePoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import java.io.IOException

/**
 * A [PlaybackQueue] with a server, and a player that acts like ExoPlayer: it says so when it goes to
 * another item and when it has run out of them, also when that is because an item was removed.
 */
open class QueueHarness {
    class FakePlayer : QueuePlayer {
        lateinit var queue: PlaybackQueue
        val items = mutableListOf<MediaIds.TrackRef>()
        override var index = 0
        override var ended = false
        override var wantsToPlay = false
        var stopped = false

        /** Every song that became the current one, by its row. */
        val heard = mutableListOf<String>()
        val ends = mutableListOf<EndReason>()
        val problems = mutableListOf<String>()

        /** How often the preload of the next song was put off, because the queue changed. */
        var changes = 0
        var repeatsOne = false
        var rounds = 0
        var waits = 0
        var mostItems = 0

        override val size get() = items.size
        val current get() = items.getOrNull(index)
        val rows get() = items.map { it.row ?: it.trackId }
        val plays get() = wantsToPlay && !ended && !stopped && items.isNotEmpty()

        override fun trackAt(index: Int) = items.getOrNull(index)

        private fun refs(songs: List<Song>, source: Source) = songs.map { MediaIds.parseTrack(MediaIds.track(it, source))!! }

        private fun moved() {
            current?.let { heard += it.row ?: it.trackId }
            queue.fill()
        }

        override fun set(songs: List<Song>, source: Source, index: Int) {
            items.clear()
            items += refs(songs, source)
            this.index = index
            ended = false
            stopped = false
            mostItems = maxOf(mostItems, size)
            moved()
        }

        override fun add(at: Int, songs: List<Song>, source: Source) {
            items.addAll(at, refs(songs, source))
            if (size == songs.size) moved() else if (at <= index) index += songs.size
        }

        override fun move(from: Int, to: Int) {
            items.add(to, items.removeAt(from))
            index = when {
                from == index -> to
                from < index && to >= index -> index - 1
                from > index && to <= index -> index + 1
                else -> index
            }
        }

        override fun repeatOne(on: Boolean) {
            repeatsOne = on
        }

        override fun changed() {
            changes++
        }

        override fun remove(index: Int) {
            items.removeAt(index)
            when {
                index < this.index -> this.index--
                index == this.index && this.index == size -> {
                    this.index = 0
                    ended = true
                    queue.onEnded()
                }
                index == this.index -> moved()
            }
        }

        override fun goTo(index: Int) {
            queue.onSeek()
            this.index = index
            ended = false
            stopped = false
            moved()
        }

        override fun play() {
            if (wantsToPlay) return
            wantsToPlay = true
            queue.onPlay()
        }

        /** The play button of the player, the notification or a headset. */
        fun pressPlay() {
            stopped = false
            play()
            if (plays) queue.onHeard()
        }

        override fun pause() {
            wantsToPlay = false
        }

        override fun stop() {
            stopped = true
        }

        override fun clear() {
            items.clear()
            index = 0
        }

        override fun started() {
            rounds = 0
        }

        override fun newRound() {
            rounds++
        }

        override fun loaded(songs: List<Song>) = Unit
        override fun endListen(reason: EndReason) {
            ends += reason
        }

        override fun waiting() {
            waits++
        }

        /** How often the pages were told of a change that is not one of the songs. */
        var updates = 0

        override fun updated() {
            updates++
        }

        override fun problem(message: String) {
            problems += message
        }

        /** The current song plays to its end. */
        fun playOut() {
            queue.onHeard()
            queue.onProgress(counts = true)
            if (repeatsOne) {
                moved()
            } else if (index + 1 < size) {
                index++
                moved()
            } else {
                ended = true
                queue.onEnded()
            }
        }

        fun next() = goTo(index + 1)

        /** The next button of the app, the notification or a headset, which can have nothing to go to. */
        fun pressNext() {
            if (index + 1 < size) next() else if (queue.goesOn) queue.onNext()
        }

        fun previous() {
            queue.onSeek()
            index--
            moved()
        }

        /** The play button after the player had stopped: it loads the song again, which is over at once. */
        fun playAfterStop() {
            wantsToPlay = true
            stopped = false
            ended = true
            queue.onEnded()
        }
    }

    val player = FakePlayer()
    private val dispatcher = UnconfinedTestDispatcher()
    val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** This much time passes for what waits. */
    fun pass(ms: Long) {
        dispatcher.scheduler.advanceTimeBy(ms)
        dispatcher.scheduler.runCurrent()
    }

    /** What the server has, by source. */
    val lists = HashMap<Source, MutableList<Song>>()
    val stations = HashMap<String, List<Song>>()

    /** The requests: "liked 100+200" or "station s1". */
    val requests = mutableListOf<String>()
    var online = true

    /** Why the server cannot be asked. Then only [files] play, and [downloads] say which songs a list has. */
    var why: String? = null
    val files = HashSet<String>()
    val downloads = HashMap<Source, List<Song>>()

    /** The connection goes, or comes back. */
    fun goOffline(why: String? = "No connection.") {
        this.why = why
        online = why == null
        queue.reachChanged()
    }

    fun goOnline() = goOffline(null)

    /** What the service does when the current song cannot be loaded without the server. */
    fun FakePlayer.cannotLoad() {
        stopped = true
        queue.onAway()
    }

    /** Where the lists are now, when that is not where they are asked for. */
    var moved: Source? = null

    /** When set, a request waits for it. */
    var gate: CompletableDeferred<Unit>? = null

    suspend fun <T> answer(request: String, value: () -> T): Result<T> {
        requests += request
        gate?.await()
        return if (online) Result.success(value()) else Result.failure(IOException("offline"))
    }

    /** What the server answers when it is asked for similar songs, one after the other. Then it has none. */
    val similar = ArrayDeque<List<Song>>()

    /** What it was asked: songs like these, and without those. */
    val asked = mutableListOf<Pair<List<String>, List<String>>>()

    /** When set, similar songs wait for it. */
    var similarGate: CompletableDeferred<Unit>? = null
    var similarOnline = true

    /** The bans the server has. */
    val bans = mutableSetOf<String>()
    var seed = 42L
    private var keys = 0

    val queue = PlaybackQueue(
        player,
        scope,
        loadStation = { id ->
            val here = downloads[Source.station(id)]?.filter { it.id in files }
            if (why != null && !here.isNullOrEmpty()) Result.success(here) else answer("station $id") { stations.getValue(id) }
        },
        loadPage = { source, offset, limit ->
            downloads[source]?.takeIf { why != null }?.let { Result.success(SongPage(it, 0, it.size, more = false, isDownload = true)) } ?: answer("${source.type} $offset+$limit") {
                val all = lists[source].orEmpty()
                val songs = all.drop(offset).take(limit)
                if (source.type in listOf(Source.ARTIST, Source.RELEASE, Source.PLAYLIST)) {
                    SongPage(all.toList(), 0, all.size, more = false, source = moved)
                } else {
                    SongPage(songs, offset, offset + songs.size, more = offset + songs.size < all.size)
                }
            }
        },
        findSimilar = { like, without ->
            asked += like to without
            similarGate?.await()
            if (similarOnline) Result.success(similar.removeFirstOrNull().orEmpty()) else Result.failure(IOException("offline"))
        },
        loadBans = { if (online) Result.success(bans.toSet()) else Result.failure(IOException("offline")) },
        newSeed = { seed++ },
        newKey = { "k${keys++}" },
        isHere = { it in files },
        whyNot = { why },
    ).also { player.queue = it }

    fun songs(range: IntRange, prefix: String = "t") = range.map { Song("$prefix$it", "Song $it") }

    /** Puts a list on the server; its page has loaded the first [loaded] rows. */
    fun list(source: Source, songs: List<Song>, loaded: Int = songs.size): SongList {
        lists[source] = songs.toMutableList()
        return SongList(source, SongPage(songs.take(loaded), 0, minOf(loaded, songs.size), more = loaded < songs.size))
    }

    fun liked(count: Int, loaded: Int = count) = list(Source.Liked, songs(0 until count), loaded)

    fun start(list: SongList, from: String? = null, shuffle: Boolean = false): Deferred<String?> =
        scope.async { queue.startList(ListStart(list, from, shuffle)) }

    /** What the service does when a controller plays a station: Media3 sets what comes back. */
    fun startStation(id: String): Deferred<Unit> = scope.async {
        val songs = queue.startStation(id)
        player.set(songs, Source.station(id), 0)
        player.play()
    }

    /** What the service and Media3 do for the play button of a headset. */
    fun resume(point: ResumePoint): Deferred<Unit> = scope.async {
        val p = queue.resume { point }!!
        player.set(listOf(p.song()), p.playedFrom, 0)
        player.play()
    }

    /** What the service does when a page opens: the saved song, paused. */
    fun show(point: ResumePoint) {
        scope.async {
            val p = queue.resume { point }!!
            player.set(listOf(p.song()), p.playedFrom, 0)
        }
    }

    fun savedPoint(positionMs: Long = 0): ResumePoint {
        val ref = player.current!!
        val queued = queue.playing
        return queue.withSimilar(
            if (queued == null) {
                ResumePoint(ref.stationId, ref.trackId, "T", null, null, null, positionMs, list = ref.row?.takeIf { !ref.isSimilar }?.let(queue::listPoint))
            } else {
                val station = queue.source?.takeIf { it.isStation }?.id
                ResumePoint(station, ref.trackId, "T", null, null, null, positionMs, list = queue.listPoint(), key = queued.key, from = queued.from)
            },
        )
    }

    /** As after the process was killed. */
    fun restarted() = QueueHarness().also {
        it.lists += lists
        it.stations += stations
        it.online = online
        it.bans += bans
        it.keys = keys
        it.why = why
        it.files += files
        it.downloads += downloads
    }
}
