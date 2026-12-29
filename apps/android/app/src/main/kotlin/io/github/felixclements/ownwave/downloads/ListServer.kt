package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.api.apis.PlaybackApi.FeedbackListFeedback
import io.github.felixclements.ownwave.api.models.Playlist
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.api.models.Track
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.data.ApiFactory
import io.github.felixclements.ownwave.data.MAX_PAGE
import io.github.felixclements.ownwave.data.inOrder
import io.github.felixclements.ownwave.data.songs
import io.github.felixclements.ownwave.data.toSong
import io.github.felixclements.ownwave.data.toSongs
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import java.util.UUID

/** A station without its songs. */
data class StationNow(
    val id: String,
    val name: String,
    /** The songs it can play for the user: without those that are banned or hidden. */
    val pool: Int,
    /** What its songs are chosen by. */
    val rules: String,
    /** Moves when it was edited, and each morning for a daily mix. */
    val changedAt: Long,
)

/** A song that counted as played on a station, on any device. */
data class PlayedThere(val stationId: String?, val trackId: String, val at: Long)

/** Some songs of a list, or all of it, in its order. */
data class ListPage(
    val songs: List<Song>,
    /** What the list is called now. */
    val name: String,
    /** How many songs the server says the list has. Null: it does not say. */
    val total: Int?,
    /** See [DownloadList.mark]. Empty where the server has nothing like it. */
    val mark: String = "",
    /** The list comes whole, and not in pages. */
    val whole: Boolean = false,
)

/** What the server has now of stations and lists. Each is one request, for this session and no other. */
interface ListServer {
    suspend fun stations(session: Session): Said<List<StationNow>>
    suspend fun station(session: Session, id: String): Said<StationNow>

    /** What the station plays next: at most [MOST_QUEUED] songs, and all it has when these are fewer. */
    suspend fun queue(session: Session, id: String): Said<List<Song>>
    suspend fun hidden(session: Session, stationId: String): Said<Set<String>>

    /** The last plays first, [MAX_PAGE] of them from [offset] on. */
    suspend fun plays(session: Session, offset: Int): Said<List<PlayedThere>>

    /** The marks of all Spotify playlists, and of the user's own, by id. */
    suspend fun playlists(session: Session): Said<Map<String, String>>
    suspend fun personalPlaylists(session: Session): Said<Map<String, String>>
    suspend fun page(session: Session, source: Source, offset: Int): Said<ListPage>

    /** The release that a song is on now. Null: the song is not in the library, or on none. */
    suspend fun releaseOf(session: Session, song: Song): Said<String?>

    companion object {
        const val MOST_QUEUED = 200
    }
}

class ListRequests(private val apis: ApiFactory) : ListServer {
    override suspend fun stations(session: Session) = ask({ apis.ofSession(session).stations.listStations() }) { it.stations.map(::now) }

    override suspend fun station(session: Session, id: String) = ask({ apis.ofSession(session).stations.getStation(UUID.fromString(id)) }, ::now)

    override suspend fun queue(session: Session, id: String) =
        ask({ apis.ofSession(session).stations.getQueue(UUID.fromString(id)) }) { it.queue.map { track -> track.toSong() } }

    override suspend fun hidden(session: Session, stationId: String) =
        ask({ apis.ofSession(session).stations.listHiddenTracks(UUID.fromString(stationId)) }) { it.tracks.mapTo(HashSet<String>()) { track -> track.trackId } as Set<String> }

    override suspend fun plays(session: Session, offset: Int) = ask({ apis.ofSession(session).playback.listHistory(MAX_PAGE, offset) }) { page ->
        page.history.orEmpty().map { PlayedThere(it.stationId, it.trackId, it.playedAt.toInstant().toEpochMilli()) }
    }

    override suspend fun playlists(session: Session) =
        ask({ apis.ofSession(session).playlists.listPlaylists() }) { it.playlists.associate { playlist -> playlist.id to playlist.mark() } }

    override suspend fun personalPlaylists(session: Session) =
        ask({ apis.ofSession(session).personalPlaylists.listPersonalPlaylists() }) { it.playlists.associate { playlist -> playlist.id to playlist.version } }

    override suspend fun page(session: Session, source: Source, offset: Int): Said<ListPage> {
        val apis = apis.ofSession(session)
        fun id() = UUID.fromString(source.id)
        return when (source.type) {
            Source.LIKED -> ask({ apis.playback.listFeedback(FeedbackListFeedback.LIKE, MAX_PAGE, offset) }) { ListPage(it.tracks.map(Track::toSong), source.name, it.total) }
            Source.RELEASE -> ask({ apis.library.getRelease(id()) }) { ListPage(it.songs.inOrder(), it.title, it.songCount, whole = true) }
            Source.PLAYLIST -> ask({ apis.playlists.getPlaylist(id()) }) {
                val songs = it.items.toSongs()
                // The user can have hidden all of them there.
                ListPage(songs, it.playlist.name, if (it.items.isEmpty()) it.playlist.matchedCount else songs.size, it.playlist.mark(), whole = true)
            }
            Source.PERSONAL_PLAYLIST -> ask({ apis.personalPlaylists.getPersonalPlaylist(id(), MAX_PAGE, offset) }) {
                ListPage(it.songs(), it.playlist.name, it.playlist.songCount, it.playlist.version)
            }
            else -> Said(Answer.Refused(400))
        }
    }

    override suspend fun releaseOf(session: Session, song: Song) =
        ask({ apis.ofSession(session).library.listTracks(MAX_PAGE, 0, song.title) }) { page -> page.tracks.find { it.id == song.id }?.releaseId }
}

/** Before the type of a daily station, at the end of its [StationNow.rules]. */
internal const val DAILY = "daily:"

private fun now(station: Station) = StationNow(
    station.id,
    station.name,
    station.trackCount,
    // The playlist and the kind of daily station are only there for a station that has one: any other text for the others would read them all again.
    with(station) { listOf(allPlaylists, if (allPlaylists) "" else playlistIds.sorted(), genres.sorted(), enhance, similarSongs, artist?.id, song?.id) + listOfNotNull(personalPlaylist?.id, madeForYou?.let { DAILY + it.type }) }.joinToString(";"),
    station.updatedAt.toInstant().toEpochMilli(),
)

/** A song that takes the place of another one leaves the numbers as they are, but only a sync does that. */
fun Playlist.mark() = listOf(trackCount, matchedCount, hiddenCount, lastSyncedAt?.toEpochSecond() ?: 0).joinToString(" ")
