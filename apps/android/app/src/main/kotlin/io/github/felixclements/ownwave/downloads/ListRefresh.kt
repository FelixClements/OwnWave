package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.data.MAX_PAGE
import io.github.felixclements.ownwave.outbox.Choices
import io.github.felixclements.ownwave.outbox.Outbox
import io.github.felixclements.ownwave.outbox.Report
import io.github.felixclements.ownwave.outbox.owner
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.delay

/** What the user did that the server may not know yet: their choices, and the plays that wait, by station. */
class Chosen(val choices: Choices = Choices(), val plays: Map<String, Set<String>> = emptyMap())

suspend fun Outbox.chosenOf(session: Session): Chosen {
    loaded()
    val plays = entries.value.filter { it.owner == session.owner }.mapNotNull { it.report as? Report.Play }
    return Chosen(choicesOf(session), plays.filter { it.stationId != null }.groupBy({ it.stationId!! }, { it.trackId }).mapValues { (_, ids) -> ids.toSet() })
}

/** The downloads as [ListRefresh] sees them. */
interface ListKeeper {
    val session: Session
    val shelf: Shelf

    /** How many songs a station keeps. */
    val stationSongs: Int

    /** Whether the network may be used now. */
    val isAllowed: Boolean
    suspend fun chosen(): Chosen

    /** Counts what changes a list from outside, see [update]. */
    fun touches(key: String): Int

    /**
     * Puts what [how] makes of the list as it is now, or leaves it when that is null. The list counts as
     * read, unless something changed it since [touches] was asked. Nothing comes of it when the user has
     * turned the download off meanwhile.
     */
    suspend fun update(key: String, touches: Int, how: (DownloadList) -> ListUpdate?)
    suspend fun remove(key: String)
}

class ListUpdate(
    val source: Source,
    val songs: List<Song>,
    val mark: String,
    val turns: Map<String, Turn> = emptyMap(),
    /** The list counts as read then. Null: now. */
    val read: Long? = null,
)

/** The kinds of [Source] that can be downloaded, and are kept up to date. */
val Source.canDownload get() = type in setOf(Source.STATION, Source.LIKED, Source.RELEASE, Source.PLAYLIST, Source.PERSONAL_PLAYLIST)

/** All songs of a list, or those that a station keeps. */
class Listing(val source: Source, val songs: List<Song>, val mark: String)

/** Reads a list to its end. It gives all of it, or says why not: never a part. */
class ListReader(private val server: ListServer) {
    suspend fun read(session: Session, source: Source): Said<Listing> = read(source) { server.page(session, source, it) }

    suspend fun read(source: Source, page: suspend (offset: Int) -> Said<ListPage>): Said<Listing> {
        repeat(MOST_TRIES) { attempt ->
            if (attempt > 0) delay(PAUSE_MS)
            var first: ListPage? = null
            val songs = ArrayList<Song>()
            while (true) {
                val said = page(songs.size)
                val now = said.value ?: return Said(said.answer)
                val began = first ?: now.also { first = it }
                // It changed between two pages: a song can be missing, or be there twice.
                if (now.mark != began.mark || now.total != began.total) break
                songs += now.songs
                val isAll = now.whole || if (now.total == null) now.songs.size < MAX_PAGE else songs.size >= now.total
                if (now.songs.isEmpty() && !(isAll && now.total == 0)) return NOT_CLEAR
                if (isAll) return Said(Answer.Done, Listing(source.copy(name = now.name), songs, now.mark))
                delay(PAUSE_MS)
            }
        }
        return NOT_CLEAR
    }

    /** The first [most] songs that a station plays next. */
    suspend fun station(session: Session, source: Source, most: Int, chosen: Chosen): Said<Listing> {
        val id = source.id.orEmpty()
        val now = server.station(session, id).let { it.value ?: return Said(it.answer) }
        val queue = server.queue(session, id).let { it.value ?: return Said(it.answer) }
        if (queue.isEmpty() && now.pool > 0) return NOT_CLEAR
        return Said(Answer.Done, Listing(source.copy(name = now.name), chosen.over(queue, id).take(most), now.mark))
    }

    companion object {
        private const val MOST_TRIES = 3

        /** Between two requests: the edge proxy bans an address that asks for many things at once. */
        const val PAUSE_MS = 500L

        /** Nothing, where the server says that there is something. */
        private val NOT_CLEAR = Said<Listing>(Answer.None(reached = false))
    }
}

/** A queue without what the user took off, and with the songs last whose play the server does not know yet: to it they are unheard. */
fun Chosen.over(queue: List<Song>, stationId: String): List<Song> {
    val (played, unplayed) = queue
        .filter { choices.banned(it.id) != true && choices.hidden(stationId, it.id) != true }
        .partition { it.id in plays[stationId].orEmpty() }
    return unplayed + played
}

/** The rules of a station come first, so that [rulesOf] finds them again. */
val StationNow.mark get() = "$rules|$changedAt|$pool"
private fun rulesOf(mark: String) = mark.substringBefore('|')

/** What a daily station is ([Daily][io.github.felixclements.ownwave.data.Daily]), and null for every other list. */
val DownloadList.dailyType: String? get() = rulesOf(mark).substringAfterLast(';').takeIf { source.isStation && it.startsWith(DAILY) }?.removePrefix(DAILY)

internal val DownloadList.changedAt get() = mark.substringAfter('|').substringBefore('|').toLongOrNull() ?: 0

/** The downloaded station of a personal playlist, whose id its rules end with. */
fun Shelf.stationOf(playlistId: String): DownloadList? = lists.values.find { it.source.isStation && rulesOf(it.mark).endsWith(";$playlistId") }

/**
 * Brings the downloaded stations and lists up to date (ADR 0014, D8): all of them once a day, and one that
 * changed as soon as that is possible. It asks as little as it can: one request tells for all stations,
 * and one for all playlists of a kind, which of them are another now.
 *
 * A list is changed only by an answer that is clear and complete. After a 4xx or a 500 it stays as it is
 * until the next day, and anything else ends the round, which goes on later with those that are left.
 */
class ListRefresh(private val server: ListServer, private val now: () -> Long = System::currentTimeMillis) {
    private val reader = ListReader(server)

    /** [daily]: all of them, and else those that changed. [Answer.Done]: no list is left to read now. */
    suspend fun run(keeper: ListKeeper, daily: Boolean): Answer = Round(keeper, daily).run()

    private inner class Round(private val keeper: ListKeeper, private val daily: Boolean) {
        private val session = keeper.session
        private var ended: Answer? = null
        private var refusals = 0
        private var requests = 0

        suspend fun run(): Answer {
            for (step in listOf(::personalPlaylists, ::liked, ::stations, ::playlists, ::releases)) {
                step()
                ended?.let { return it }
            }
            return Answer.Done
        }

        private suspend fun <T> get(request: suspend () -> Said<T>): Said<T> {
            if (requests++ > 0) delay(ListReader.PAUSE_MS)
            val said = if (keeper.isAllowed) request() else Said(Answer.None(reached = false))
            val answer = said.answer
            when {
                answer == Answer.Done -> refusals = 0
                // A 500 can be about this list alone, and must not hold up the others and the downloads.
                answer !is Answer.Refused && answer != BROKEN -> {
                    refusals = 0
                    ended = answer
                }
                // The server is another one, or something is in front of it, or it is not well.
                ++refusals >= MOST_REFUSALS -> ended = BROKEN
            }
            return said
        }

        /** What is due of a kind, that which waits longest first. */
        private fun due(type: String) = keeper.shelf.lists.values
            .filter { it.source.type == type && (it.again || (daily && it.isOld)) }
            .sortedWith(compareBy({ !it.again }, { it.read }))

        /** One that was read a moment ago is not read again. */
        private val DownloadList.isOld get() = now() - read !in 0 until RECENT_MS

        /** It stays as it is until the next day. */
        private suspend fun leave(list: DownloadList, mark: String = list.mark) {
            if (ended == null || refusals > 0) keeper.update(list.key, keeper.touches(list.key)) { now -> ListUpdate(now.source, now.songs(), mark) }
        }

        private fun DownloadList.songs(): List<Song> = songs.mapNotNull { keeper.shelf.songs[it]?.song }

        // --- Playlists ---------------------------------------------------------------------------

        private suspend fun personalPlaylists() = playlists(due(Source.PERSONAL_PLAYLIST), Int.MAX_VALUE) { server.personalPlaylists(session) }
        private suspend fun playlists() = playlists(due(Source.PLAYLIST), MOST_PLAYLISTS) { server.playlists(session) }

        /** [most]: so many are read again that did not change here. The others have their turn the next day. */
        private suspend fun playlists(due: List<DownloadList>, most: Int, marks: suspend () -> Said<Map<String, String>>) {
            var all: Map<String, String>? = null
            suspend fun all() = all ?: get(marks).value.also { all = it }
            if (due.any { !it.again } && all() == null) return due.forEach { leave(it) }
            var read = 0
            for (list in due) {
                val id = list.source.id.orEmpty()
                val mark = all?.get(id)
                if (!list.again && mark == list.mark) {
                    leave(list)
                    continue
                }
                if (!list.again && read++ >= most) continue
                val answer = read(list)
                // Two answers say that it is gone, and one of them is from OwnWave for sure.
                if (answer == GONE) if ((if (ended == null) all() else all)?.containsKey(id) == false) keeper.remove(list.key) else leave(list)
                if (ended != null) return
            }
        }

        /** Takes over the whole list as the server has it. */
        private suspend fun read(list: DownloadList): Answer {
            val touches = keeper.touches(list.key)
            val said = reader.read(list.source) { offset -> get { server.page(session, list.source, offset) } }
            val listing = said.value
            if (listing != null) {
                keeper.update(list.key, touches) { ListUpdate(listing.source, listing.songs, listing.mark) }
            } else if (said.answer is Answer.Refused) {
                if (said.answer != GONE) leave(list)
            } else if (ended == null) {
                // Not clear, though the server is there.
                leave(list)
            }
            return said.answer
        }

        // --- Liked songs -------------------------------------------------------------------------

        /**
         * The last liked come first, so the first page mostly tells it all: with what is known behind it, there
         * are as many as the server says. If not, and once a week, the list is read to its end.
         */
        private suspend fun liked() {
            val list = due(Source.LIKED).firstOrNull() ?: return
            val touches = keeper.touches(list.key)
            val page = get { server.page(session, Source.Liked, 0) }.let { it.value ?: return leave(list) }
            val songs = page.songs.map { it.id }.toHashSet()
            val unsure = keeper.chosen().choices.likes.filterValues { it }.keys
            val merged = page.songs + list.songs().filter { it.id !in songs && it.id !in unsure }
            val isKnown = merged.size == page.total && page.songs.isNotEmpty()
            val readAt = list.mark.toLongOrNull()
            if (isKnown && (merged.size == page.songs.size || (readAt != null && now() - readAt in 0 until WHOLE_MS))) {
                return liked(list, touches, merged, if (merged.size == page.songs.size) now() else readAt!!)
            }
            var first: ListPage? = page
            val said = reader.read(Source.Liked) { offset ->
                first?.takeIf { offset == 0 }?.let { first = null; Said(Answer.Done, it) } ?: get { server.page(session, Source.Liked, offset) }
            }
            liked(list, touches, said.value?.songs ?: return leave(list), now())
        }

        private suspend fun liked(list: DownloadList, touches: Int, songs: List<Song>, readAt: Long) {
            val likes = keeper.chosen().choices.likes
            keeper.update(list.key, touches) {
                val there = songs.mapTo(HashSet()) { it.id }
                val new = likes.filterValues { it }.keys.filter { it !in there }.mapNotNull { keeper.shelf.songs[it]?.song }
                ListUpdate(list.source, new + songs.filter { likes[it.id] != false }, "$readAt")
            }
        }

        // --- Releases ----------------------------------------------------------------------------

        /** They seldom change, and nothing tells it but the release itself: so only some of them each day. */
        private suspend fun releases() {
            val (again, old) = due(Source.RELEASE).partition { it.again }
            for (list in again + old.take(MOST_RELEASES)) {
                if (read(list) == GONE && ended == null) moved(list)
                if (ended != null) return
            }
        }

        /** A scan can make a release again with another id. Its songs tell where it is. */
        private suspend fun moved(list: DownloadList) {
            // The daily check has taken off the songs that are gone.
            val song = list.songs().firstOrNull() ?: return keeper.remove(list.key)
            val id = get { server.releaseOf(session, song) }.value
            if (id == null || id == list.source.id) return leave(list)
            val source = list.source.copy(id = id)
            val listing = reader.read(source) { offset -> get { server.page(session, source, offset) } }.value ?: return leave(list)
            keeper.update(list.key, keeper.touches(list.key)) { ListUpdate(listing.source, listing.songs, listing.mark) }
        }

        // --- Stations ----------------------------------------------------------------------------

        private suspend fun stations() {
            val due = due(Source.STATION)
            if (due.isEmpty()) return
            val all = get { server.stations(session) }.value ?: return due.forEach { leave(it) }
            val since = due.filter { it.isOld }.minOfOrNull { it.read }
            val plays = since?.let { playsSince(it - CLOCKS_MS) }
            for (list in due) {
                if (ended != null) return
                val id = list.source.id.orEmpty()
                val said = all.find { it.id == id }?.let { Said(Answer.Done, it) } ?: get { server.station(session, id) }
                val station = said.value
                if (station != null) {
                    val heard = plays.orEmpty().filter { it.stationId == id && it.at > list.read - CLOCKS_MS }.groupBy({ it.trackId }, { it.at })
                    // Without the plays the next refresh asks for those since the last time that they were known.
                    station(list, station, heard.mapValues { (_, at) -> at.max() }, if (plays == null) list.read else now())
                } else if (said.answer == GONE) {
                    keeper.remove(list.key)
                } else {
                    leave(list)
                }
            }
        }

        /** What was played on any device, also on this one. It tells for all stations at once. Null: the server did not say. */
        private suspend fun playsSince(since: Long): List<PlayedThere>? {
            val all = ArrayList<PlayedThere>()
            while (all.size < MOST_PLAYS) {
                val page = get { server.plays(session, all.size) }.value ?: return null
                all += page
                if (page.size < MAX_PAGE || page.last().at < since) break
            }
            return all
        }

        private suspend fun station(list: DownloadList, station: StationNow, elsewhere: Map<String, Long>, read: Long) {
            val id = station.id
            val touches = keeper.touches(list.key)
            val source = list.source.copy(name = station.name)
            val most = keeper.stationSongs

            /** What was heard, here and elsewhere. */
            fun turns(songs: List<String>): Map<String, Turn> {
                val here = keeper.shelf.turns[list.key].orEmpty()
                return here + songs.mapNotNull { song ->
                    val at = elsewhere[song]?.takeIf { here[song]?.played != true || here.getValue(song).at < it }
                    at?.let { song to Turn(it, played = true) }
                }
            }

            val turns = turns(list.songs)
            val kept = list.songs.filter { keeper.shelf.songs[it]?.banned == false }
            val isFull = kept.size >= minOf(most, station.pool)
            if (!list.again && isFull && list.mark == station.mark && (station.pool <= most || kept.none { turns[it]?.played == true })) {
                // There is nothing to exchange. The played ones go to the end.
                return keeper.update(list.key, touches) { now ->
                    val heard = turns(now.songs)
                    ListUpdate(source, StationOrder.fresh(now.songs, heard, emptyList(), most).mapNotNull { keeper.shelf.songs[it]?.song }, station.mark, heard, read)
                }
            }

            val queue = get { server.queue(session, id) }.value ?: return leave(list)
            if (queue.isEmpty() && station.pool > 0) return leave(list)
            val there = queue.associateBy { it.id }
            // Of a larger station the answer is only a part, so a song that is not in it can still be one of the station.
            val tellsAll = queue.size < ListServer.MOST_QUEUED || (list.mark.isNotEmpty() && rulesOf(list.mark) != station.rules)
            val hidden = if (tellsAll || kept.all { it in there }) emptySet() else get { server.hidden(session, id) }.value.orEmpty()
            if (ended != null) return
            val chosen = keeper.chosen()
            val answer = chosen.over(queue, id).map { it.id }
            keeper.update(list.key, touches) { now ->
                val heard = turns(now.songs)
                val songs = StationOrder.fresh(now.songs, heard, answer, most) {
                    keeper.shelf.songs[it]?.banned == false && chosen.choices.hidden(id, it) != true && if (tellsAll) it in there else it !in hidden
                }
                ListUpdate(source, songs.mapNotNull { there[it] ?: keeper.shelf.songs[it]?.song }, station.mark, heard.filterKeys { it in songs }, read)
            }
        }
    }

    private companion object {
        val GONE = Answer.Refused(404)
        val BROKEN = Answer.Failed(500)

        const val RECENT_MS = 6 * 3_600_000L
        const val WHOLE_MS = 7 * 24 * 3_600_000L

        /** The clocks of the phone and the server can differ. A play that counts twice does no harm. */
        const val CLOCKS_MS = 3_600_000L
        const val MOST_REFUSALS = 3
        const val MOST_PLAYS = 1_000
        const val MOST_PLAYLISTS = 10
        const val MOST_RELEASES = 5
    }
}
