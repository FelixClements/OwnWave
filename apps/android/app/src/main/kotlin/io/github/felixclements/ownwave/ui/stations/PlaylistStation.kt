package io.github.felixclements.ownwave.ui.stations

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.api.models.StationPlaylist
import io.github.felixclements.ownwave.api.models.StationRequest
import io.github.felixclements.ownwave.data.ApiException
import io.github.felixclements.ownwave.downloads.stationOf
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.Empty
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.Mutation
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.offline.LocalWhy
import io.github.felixclements.ownwave.ui.offline.rememberDownloads
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.playlists.LocalPersonalPlaylists
import io.github.felixclements.ownwave.ui.theme.Ow

/** "120 from the playlist, 40 similar" */
fun fromPlaylist(s: Station): String =
    "${Format.number(s.playlistTrackCount ?: 0)} from the playlist" + if (s.similarSongs == true) ", ${Format.number(s.similarTrackCount ?: 0)} similar" else ""

/** Why the station plays nothing, when its playlist has this many [songs]. */
fun noSongs(playlist: StationPlaylist, songs: Int): String =
    if (songs == 0) "${playlist.name} is empty. Add songs to it, and this station plays them." else "You hid or banned every song of this station."

/** What the editor sends. The station goes by the name of the playlist until the user gives it another. */
fun playlistStationChange(s: Station, name: String, similarSongs: Boolean) =
    StationRequest(name = name.trim().takeIf { it != s.name }, similarSongs = similarSongs)

fun deleteQuestion(s: Station): String =
    "Delete ${Format.quoted(s.name)}${if (s.shared) " for everyone" else ""}?${if (s.personalPlaylist != null) " The playlist stays." else ""}"

/** For the question before a playlist is deleted, whose [station] goes with it. */
fun stationGoesToo(station: Station?): String = if (station == null) "" else "Its station ${Format.quoted(station.name)} is deleted too. "

/** The playlist that a station plays, which opens its page. */
@Composable
fun StartPlaylist(playlist: StationPlaylist) {
    val nav = LocalNavigator.current
    Text(
        playlist.name,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.Center,
        textDecoration = TextDecoration.Underline,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.clickable(role = Role.Button, onClickLabel = "open the playlist") { nav.push(Route.PersonalPlaylist(playlist.id)) }.padding(vertical = 4.dp),
    )
}

@Composable
fun EmptyPlaylistStation(playlist: StationPlaylist) {
    val playlists = LocalPersonalPlaylists.current
    val all by playlists.all.collectAsStateWithLifecycle()
    var read by remember { mutableStateOf(false) }
    LaunchedEffect(playlists) {
        playlists.refresh().await()
        read = true
    }
    val songs = all?.find { it.id == playlist.id }?.songCount
    if (!read) Spinner() else Empty(if (songs == 0) "No tracks right now" else "No tracks left", body = noSongs(playlist, songs ?: 1))
}

/**
 * Makes the station of a playlist, or takes the one there is, and plays it. Without the server it
 * plays when it is downloaded, and else the button says why not.
 */
@Composable
fun PlaylistStationButton(playlistId: String, name: String, station: Station?, save: Mutation) {
    val player = LocalPlayer.current
    val here = rememberDownloads(playlistId) { listOfNotNull(it.shelf.stationOf(playlistId)?.source) }?.firstOrNull()
    val away = LocalWhy.current.value?.let { stringResource(R.string.offline_needs_server, it.text) }
    val id = station?.id ?: here?.id
    val word = if (id != null && player.isPlaying(id)) "Pause" else "Start"
    fun play(source: Source) = player.play(source.id.orEmpty(), source.name)
    OwButton(
        "$word station",
        {
            when {
                id != null && player.isActive(id) -> player.toggle()
                away == null -> save.run(onSuccess = ::play) {
                    stations.createPlaylistStation(session, playlistId).onSuccess(::stationSaved)
                        .map { Source.station(it.id).copy(name = it.name) }
                        // The server did not answer.
                        .recoverCatching { e -> here.takeIf { (e as? ApiException)?.code == null } ?: throw e }
                }
                here != null -> play(here)
                else -> player.say(away)
            }
        },
        Modifier.semantics { contentDescription = "$word station of $name" },
        loading = save.pending,
        icon = if (word == "Pause") Icons.Default.Pause else Icons.Default.Radio,
    )
}
