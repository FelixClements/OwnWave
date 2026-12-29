package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.api.models.Artist
import io.github.felixclements.ownwave.api.models.PersonalPlaylistHit
import io.github.felixclements.ownwave.api.models.ReleaseHit
import io.github.felixclements.ownwave.api.models.SearchHit
import io.github.felixclements.ownwave.api.models.Track
import io.github.felixclements.ownwave.data.Found
import io.github.felixclements.ownwave.data.Match
import io.github.felixclements.ownwave.data.SearchText
import io.github.felixclements.ownwave.data.TypedText
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Search without the server: through the songs that are here, for the pages and the car. */
class DownloadSearch(private val state: StateFlow<DownloadsState>) {
    private val mutex = Mutex()
    private var index: Pair<Shelf, DownloadIndex>? = null

    suspend fun find(text: String): Found = withContext(Dispatchers.Default) {
        val shelf = state.value.shelf
        val index = mutex.withLock {
            index?.takeIf { it.first === shelf } ?: (shelf to DownloadIndex(shelf)).also { index = it }
        }
        index.second.find(text)
    }
}

/**
 * What of [shelf] can be found, taken apart once: the texts stay the same while somebody types. It finds
 * what the server would find among it, in the same order (ADR 0011). A list is found by its name, also when
 * none of its songs are here.
 */
class DownloadIndex(shelf: Shelf) {
    private class Entry<T>(val of: T, val name: SearchText, val songs: Int, val more: List<SearchText> = emptyList(), val isJoint: Boolean = false, val liked: Boolean = false)
    private class Hit<T>(val entry: Entry<T>, val match: Match)

    private val songs: List<Entry<Song>>
    private val artists: List<Entry<Artist>>
    private val releases: List<Entry<ReleaseHit>>
    private val stations: List<Entry<DownloadList>>
    private val playlists: List<Entry<DownloadList>>

    init {
        val here = shelf.allHere
        val texts = HashMap<String, SearchText>()
        fun text(name: String) = texts.getOrPut(name) { SearchText(name) }
        songs = here.map { song ->
            Entry(song, SearchText(song.title), 0, listOfNotNull(song.artist, song.album).map(::text), song.artists.size > 1, song.liked)
        }
        artists = here.flatMap { song -> song.artists.distinctBy { it.id } }.groupBy { it.id }.values.map {
            Entry(Artist(it[0].id, it[0].name, it.size), text(it[0].name), it.size)
        }
        val byRelease = here.filter { it.releaseId != null && !it.album.isNullOrBlank() }.groupBy { it.releaseId!! }
        val shown = shelf.shown.filter { it.source.name.isNotBlank() }
        val downloaded = shown.filter { it.source.type == Source.RELEASE && it.source.id != null }.associateBy { it.source.id!! }
        releases = (downloaded.keys + byRelease.keys).map { id ->
            val on = byRelease[id].orEmpty()
            val title = downloaded[id]?.source?.name ?: on[0].album.orEmpty()
            // The phone does not know whose release it is, only that all its songs are by the same.
            val artist = on.map { it.artists.firstOrNull()?.name ?: it.artist }.distinct().singleOrNull()
            Entry(ReleaseHit(id, title, downloaded[id]?.songs?.size ?: on.size, 0, artist), text(title), on.size, listOfNotNull(artist).map(::text))
        }
        stations = shown.filter { it.source.isStation }.map { Entry(it, SearchText(it.source.name), it.songs.size) }
        playlists = shown.filter { !it.source.isStation && it.source.type != Source.RELEASE }.map { Entry(it, SearchText(it.source.name), it.songs.size) }
    }

    /** Its playlists have the key of their list as id: they can also be the liked songs, or of Spotify. */
    fun find(text: String): Found {
        var typed = TypedText(text)
        var found = songs.matching(typed)
        if (found.size < ENOUGH_SONGS) {
            typed = TypedText(text, typos = true)
            found = songs.matching(typed)
        }
        return Found(
            text,
            stations = stations.best(typed) { it, _ ->
                SearchHit(it.key, it.source.name, browsable = true, playable = true, reason = SearchHit.Reason.STATION, stationId = it.source.id, trackCount = it.songs.size)
            },
            playlists = playlists.best(typed) { it, rank -> PersonalPlaylistHit(it.key, it.source.name, it.songs.size, rank) },
            artists = artists.best(typed) { it, rank -> it.copy(matchRank = rank) },
            releases = releases.best(typed) { it, rank -> it.copy(matchRank = rank) },
            songs = found.best { it, rank ->
                Track(it.id, it.title, it.artist, it.artists, it.album, durationSeconds = it.durationMs?.let { ms -> ms / 1000.0 }, releaseId = it.releaseId, liked = it.liked, matchRank = rank)
            },
        )
    }

    private fun <T> List<Entry<T>>.matching(typed: TypedText) =
        mapNotNull { entry -> typed.match(entry.name, entry.more, entry.isJoint).takeIf { !it.isNone }?.let { Hit(entry, it) } }

    private fun <T, R> List<Entry<T>>.best(typed: TypedText, make: (T, Int) -> R) = matching(typed).best(make)

    private fun <T, R> List<Hit<T>>.best(make: (T, Int) -> R) = sortedWith(
        compareBy<Hit<T>> { it.match.rank }.thenBy { it.match.edits }.thenBy { !it.entry.liked }.thenByDescending { it.match.whole }
            .thenByDescending { it.entry.songs }.thenBy { it.entry.name.key },
    ).take(MOST).map { make(it.entry.of, it.match.rank) }

    private companion object {
        /** With fewer songs, typos count too. */
        const val ENOUGH_SONGS = 5

        /** Of each kind. */
        const val MOST = 20
    }
}
