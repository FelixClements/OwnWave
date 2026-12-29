package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.data.MAX_PAGE
import io.github.felixclements.ownwave.outbox.Choices
import io.github.felixclements.ownwave.outbox.Report
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import kotlin.random.Random

/** Has stations and lists like the real server: its queue is another one at every request. */
class FakeLists(private val now: () -> Long) : ListServer {
    class FakeStation(var pool: List<String>, var name: String = "Station", var rules: String = "techno", var changedAt: Long = 1) {
        val hidden = LinkedHashSet<String>()
    }

    val stations = LinkedHashMap<String, FakeStation>()
    val banned = HashSet<String>()

    /** Newest last. */
    val plays = mutableListOf<PlayedThere>()

    class FakeList(var songs: List<String>, var name: String, var mark: String = "1")

    /** The lists that are there, by [DownloadList.keyOf]. */
    val lists = LinkedHashMap<String, FakeList>()
    val releases = HashMap<String, String>()

    /** What it was asked: "stations", "queue s", "page liked 200". */
    val requests = mutableListOf<String>()
    val times = mutableListOf<Long>()
    val tokens = mutableListOf<String>()

    /** Answers instead of the usual one, by request. */
    val instead = HashMap<String, Answer>()

    /** Called before each answer. */
    var onAsk: (String) -> Unit = {}
    private val random = Random(1)

    /** The server says how many songs a list has, and gives none. */
    var givesNothing = false

    private fun <T> answer(session: Session, request: String, value: () -> T?): Said<T> {
        onAsk(request)
        requests += request
        times += now()
        tokens += session.token
        instead[request]?.let { return Said(it) }
        return value()?.let { Said(Answer.Done, it) } ?: Said(Answer.Refused(404))
    }

    private fun FakeStation.songs() = pool.filter { it !in hidden && it !in banned }
    private fun now(id: String, station: FakeStation) = StationNow(id, station.name, station.songs().size, station.rules, station.changedAt)

    fun play(station: String, vararg ids: String) = ids.forEach { plays += PlayedThere(station, it, now()) }

    override suspend fun stations(session: Session) = answer(session, "stations") { stations.map { (id, it) -> now(id, it) } }
    override suspend fun station(session: Session, id: String) = answer(session, "station $id") { stations[id]?.let { now(id, it) } }

    /** Never played first, mixed anew, and then those played longest ago. */
    override suspend fun queue(session: Session, id: String) = answer(session, "queue $id") {
        val station = stations[id] ?: return@answer null
        if (givesNothing) return@answer emptyList()
        val last = plays.filter { it.stationId == id }.associate { it.trackId to it.at }
        val (played, unplayed) = station.songs().partition { it in last }
        (unplayed.shuffled(random) + played.sortedBy { last.getValue(it) }).take(ListServer.MOST_QUEUED).map(::song)
    }

    override suspend fun hidden(session: Session, stationId: String) = answer(session, "hidden $stationId") { stations[stationId]?.hidden?.toSet() }
    override suspend fun plays(session: Session, offset: Int) = answer(session, "plays $offset") { plays.reversed().drop(offset).take(MAX_PAGE) }
    override suspend fun playlists(session: Session) = answer(session, "playlists") { marks(Source.PLAYLIST) }
    override suspend fun personalPlaylists(session: Session) = answer(session, "personal playlists") { marks(Source.PERSONAL_PLAYLIST) }
    private fun marks(type: String) = lists.filterKeys { it.startsWith("$type|") }.map { (key, list) -> key.split('|')[1] to list.mark }.toMap()

    override suspend fun page(session: Session, source: Source, offset: Int) =
        answer(session, listOfNotNull("page", source.type, source.id, offset).joinToString(" ")) {
            val list = lists[DownloadList.keyOf(source)] ?: return@answer null
            val whole = source.type == Source.RELEASE || source.type == Source.PLAYLIST
            val songs = if (givesNothing) emptyList() else if (whole) list.songs else list.songs.drop(offset).take(MAX_PAGE)
            ListPage(songs.map(::song), list.name, list.songs.size, if (source.type == Source.LIKED || source.type == Source.RELEASE) "" else list.mark, whole)
        }

    override suspend fun releaseOf(session: Session, song: Song): Said<String?> {
        val said = answer(session, "release of ${song.id}") { releases[song.id].orEmpty() }
        return Said(said.answer, said.value?.ifEmpty { null })
    }
}

fun chosen(vararg choices: Pair<Report.Topic, Boolean>, plays: Map<String, Set<String>> = emptyMap()) =
    Chosen(choices.fold(Choices()) { all, (topic, on) -> all.with(topic, on) }, plays)

fun like(id: String) = Report.Topic(Report.What.LIKE, id, null)
fun hide(station: String, id: String) = Report.Topic(Report.What.HIDE, id, station)
