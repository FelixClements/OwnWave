package io.github.felixclements.ownwave.ui.common

import androidx.compose.runtime.Composable
import io.github.felixclements.ownwave.api.models.ArtistPage
import io.github.felixclements.ownwave.api.models.GenreDistribution
import io.github.felixclements.ownwave.api.models.Playlist
import io.github.felixclements.ownwave.api.models.ReleasePage
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.data.apiBody
import io.github.felixclements.ownwave.ui.library.LocalYourMusic
import java.util.UUID

/** Queries several pages share (apps/web/src/lib/queries.ts). */

@Composable
fun rememberStations(): Query<List<Station>> =
    rememberQuery("stations") { apiBody { apis.stations.listStations() }.map { it.stations } }

@Composable
fun rememberPlaylists(): Query<List<Playlist>> =
    rememberQuery("playlists") { apiBody { apis.playlists.listPlaylists() }.map { it.playlists } }

/** An artist with their songs by release, the user's station of them, and whether they are followed. */
@Composable
fun rememberArtist(id: String, enabled: Boolean = true): Query<ArtistPage> {
    val artists = LocalYourMusic.current.artists
    return rememberQuery("artist:$id", enabled, live = true) { artists.reading(id, { it.followed }) { stations.artist(session, id) } }
}

/** A release with its songs, and whether it is saved. */
@Composable
fun rememberRelease(id: String): Query<ReleasePage> {
    val yourMusic = LocalYourMusic.current
    return rememberQuery("release:$id", live = true) { yourMusic.readRelease(id) { apiBody { apis.library.getRelease(UUID.fromString(id)) } } }
}

@Composable
fun rememberGenres(): Query<GenreDistribution> =
    rememberQuery("genres") { apiBody { apis.genres.listGenres() } }

/** Station genre id to display name (falls back to the id). */
@Composable
fun rememberGenreNames(): (String) -> String {
    val names = rememberGenres().data?.genres?.associate { it.genre to it.name }.orEmpty()
    return { id -> names[id] ?: id.replace('_', ' ') }
}

/** "Techno, House", "All genres", "Artist station", "Song station" or "Playlist station". */
@Composable
fun rememberStationGenreLabel(): (Station) -> String {
    val name = rememberGenreNames()
    return { stationLabel(it, name) }
}

fun stationLabel(s: Station, genreName: (String) -> String): String = when {
    s.artist != null -> "Artist station"
    s.song != null -> "Song station"
    s.personalPlaylist != null -> "Playlist station"
    s.genres.isEmpty() -> "All genres"
    else -> s.genres.joinToString(", ", transform = genreName)
}
