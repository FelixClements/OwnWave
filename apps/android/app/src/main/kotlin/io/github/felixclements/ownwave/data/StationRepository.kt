package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.ArtistPage
import io.github.felixclements.ownwave.api.models.BrowseItem
import io.github.felixclements.ownwave.api.models.Home
import io.github.felixclements.ownwave.api.models.SearchHit
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.api.models.StationRequest
import io.github.felixclements.ownwave.auth.Session
import java.io.IOException
import java.util.UUID
import retrofit2.Response

/** The server rejects a longer text to search for. */
const val MAX_SEARCH = 200

/** Station lists, artists and their stations, the browse tree and station search. Failures are returned, never retried. */
class StationRepository(private val apis: ApiFactory) {

    /** Shared stations first, as the server orders them. */
    suspend fun stations(session: Session): Result<List<Station>> =
        call { apis.forServer(session.server).stations.listStations() }.map { it.stations }

    /** One node of `/api/browse` (`root`, `stations`, `recent`, `genres`, `playlists`, `genre:<id>`, `playlist:<id>`). */
    suspend fun browse(session: Session, node: String): Result<List<BrowseItem>> =
        call { apis.forServer(session.server).stations.browse(node) }.map { it.items }

    /** Recently played stations (`/api/browse?node=recent`), newest first. Only items with a station. */
    suspend fun recent(session: Session): Result<List<BrowseItem>> =
        browse(session, "recent").map { items -> items.filter { it.playable && it.stationId != null } }

    /** Stations matching a name, genre, playlist or artist (`/api/search/stations`), best first, at most 10. */
    suspend fun searchStations(session: Session, query: String): Result<List<SearchHit>> {
        val q = query.trim().take(MAX_SEARCH)
        if (q.isEmpty()) return Result.success(emptyList())
        return call { apis.forServer(session.server).stations.searchStations(q) }.map { it.results }
    }

    /** What Home shows the user, as the server decides it. A server from before it had one answers with a 404. */
    suspend fun home(session: Session): Result<Home> = apiBody { apis.forServer(session.server).stations.getHome() }

    /** Home for a server without one. */
    suspend fun olderHome(session: Session): Result<Home> {
        val stations = apiBody { apis.forServer(session.server).stations.listStations() }.getOrElse { return Result.failure(it) }.stations
        // Without what was played last there is still the rest.
        return Result.success(homeOf(stations, recent(session).getOrDefault(emptyList())))
    }

    /** An artist with their songs by release, and the user's station of them. */
    suspend fun artist(session: Session, artistId: String): Result<ArtistPage> =
        apiBody { apis.forServer(session.server).library.getArtist(UUID.fromString(artistId)) }

    /**
     * Creates the user's station of an artist. They have at most one: the answer is the station they
     * already had, unchanged, when there is one. Without [name] the server takes the artist's.
     */
    suspend fun createArtistStation(
        session: Session,
        artistId: String,
        name: String? = null,
        similarSongs: Boolean? = null,
    ): Result<Station> = apiBody {
        apis.forServer(session.server).stations.createStation(StationRequest(artistId = artistId, name = name, similarSongs = similarSongs))
    }

    /** Creates the user's station of a song, or gives the one they have of it, also when that was made from another copy. Sent once. */
    suspend fun createSongStation(session: Session, songId: String): Result<Station> =
        apiBody { apis.forServer(session.server).stationsOnce.createStation(StationRequest(songId = songId)) }

    /** Creates the user's station of one of their playlists. They have at most one: the answer is the station they already had when there is one. */
    suspend fun createPlaylistStation(session: Session, playlistId: String): Result<Station> =
        apiBody { apis.forServer(session.server).stations.createStation(StationRequest(personalPlaylistId = playlistId)) }

    fun coverUrl(session: Session, stationId: String): String =
        session.server.newBuilder().addPathSegments("api/stations/$stationId/cover").build().toString()

    private inline fun <T> call(request: () -> Response<T>): Result<T> = try {
        val response = request()
        val body = response.body()
        if (response.isSuccessful && body != null) {
            Result.success(body)
        } else {
            Result.failure(IOException("HTTP ${response.code()}"))
        }
    } catch (e: IOException) {
        Result.failure(e.toTell())
    } catch (e: kotlinx.serialization.SerializationException) {
        Result.failure(e)
    }
}
