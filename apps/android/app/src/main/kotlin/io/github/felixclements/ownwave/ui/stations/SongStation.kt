package io.github.felixclements.ownwave.ui.stations

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.api.models.StationSong
import io.github.felixclements.ownwave.data.apiBody
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.ArtistLinks
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.rememberQuery
import io.github.felixclements.ownwave.ui.theme.Ow
import java.util.UUID

/** A station from a song with fewer songs repeats quickly. */
private const val FEW_SONGS = 10

/** Nobody can change, delete or enhance a daily station: it is another one tomorrow. */
internal fun canChange(s: Station, isAdmin: Boolean) = s.madeForYou == null && (!s.shared || isAdmin)

/** Its songs come in an order of their own, and not shuffled each time. */
internal fun hasOrder(s: Station) = s.song != null || s.madeForYou != null

/** What the page of a station calls it. */
fun stationKind(s: Station): String = when {
    s.madeForYou != null -> "Made for you"
    s.artist != null -> "Your artist station"
    s.song != null -> "Your song station"
    s.personalPlaylist != null -> "Your playlist station"
    !s.parentGenre.isNullOrEmpty() -> "Style station"
    s.kind == Station.Kind.GENRE -> "Genre station"
    s.shared -> "Station"
    else -> "Your station"
}

/** That the station plays without the song it is made of. */
fun songIsGone(song: StationSong, tracks: Int): String? =
    if (song.inLibrary || tracks == 0) null else "“${song.title}” is not in the library right now. The station plays on with songs that sound like it."

fun fewSongs(tracks: Int): String? =
    if (tracks !in 1 until FEW_SONGS) null else "Only ${Format.plural(tracks, "song")}: few songs in your library sound like this one, so the station repeats quickly."

/** Why the station plays nothing. */
fun noSongs(song: StationSong): String = if (song.inLibrary) {
    "You hid or banned every song of this station."
} else {
    "Neither “${song.title}” nor a song that sounds like it is in the library right now. The station plays again when they are back."
}

/** The song a station starts from, which opens its release if it has one, and its artists. */
@Composable
fun StartSong(song: StationSong) {
    val nav = LocalNavigator.current
    val uuid = remember(song.id) { runCatching { UUID.fromString(song.id) }.getOrNull() }
    val track = rememberQuery("track:${song.id}", enabled = song.inLibrary && uuid != null) { apiBody { apis.library.getTrack(uuid!!) } }.data
    val release = track?.releaseId
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            song.title,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            textDecoration = if (release != null) TextDecoration.Underline else null,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = if (release != null) {
                Modifier.clickable(role = Role.Button, onClickLabel = "open the release") { nav.push(Route.Release(release)) }.padding(vertical = 4.dp)
            } else {
                Modifier.padding(vertical = 4.dp)
            },
        )
        ArtistLinks(track?.artists, song.artist, fontSize = 14.sp, color = Ow.Ink, underline = true, linkPadding = PaddingValues(vertical = 4.dp))
        if (song.inLibrary) Text("and songs that sound like it", fontSize = 14.sp, textAlign = TextAlign.Center)
    }
}

/** What is not as one would expect: the station plays on without its song, or has few others. */
@Composable
fun SongStationNotes(song: StationSong, tracks: Int) {
    songIsGone(song, tracks)?.let { Text(it, fontSize = 14.sp, color = Ow.Muted, modifier = Modifier.padding(bottom = 8.dp)) }
    fewSongs(tracks)?.let { Text(it, fontSize = 14.sp, color = Ow.Warning, modifier = Modifier.padding(bottom = 8.dp)) }
}
