package io.github.felixclements.ownwave.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.api.models.QueueTrack
import io.github.felixclements.ownwave.api.models.Track
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.player.PlayerHandle
import io.github.felixclements.ownwave.ui.player.TrackUi
import io.github.felixclements.ownwave.ui.player.playingRow
import io.github.felixclements.ownwave.ui.theme.Ow

/** One song in a list, whatever endpoint it came from. */
data class TrackItem(
    val id: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val durationSeconds: Double? = null,
    val liked: Boolean = false,
    /** The credited artists; null or empty when not known: then [artist] is shown. */
    val artists: List<CreditedArtist>? = null,
    /** A similar song of an artist station. */
    val similar: Boolean = false,
)

fun QueueTrack.toItem() = TrackItem(id, title, artist, album, durationSeconds, liked, artists, similar == true)

fun Track.toItem() = TrackItem(id, title, artist, album, durationSeconds, artists = artists)

fun TrackUi.toItem(): TrackItem? =
    trackId?.let { TrackItem(it, title, artist, album, durationMs?.let { ms -> ms / 1000.0 }, artists = artists, similar = similar) }

/**
 * A row of the web's TrackList: number (or the equalizer while it plays), cover, title and artist,
 * a star on a similar song, then like and a menu with "Not in this station" (when [onHide] is set) and "Never play".
 */
@Composable
fun TrackListRow(
    track: TrackItem,
    index: Int?,
    modifier: Modifier = Modifier,
    current: Boolean = LocalPlayer.current.state.current?.trackId == track.id,
    showActions: Boolean = true,
    onHide: ((TrackItem) -> Unit)? = null,
) {
    val app = LocalAppData.current
    val player = LocalPlayer.current
    TrackRow(
        title = track.title,
        subtitle = { ArtistLinks(track.artists, track.artist, Modifier.padding(it)) },
        cover = { Art(app.trackCover(track.id), track.album?.takeIf { it.isNotBlank() } ?: track.title, Modifier.size(40.dp)) },
        modifier = modifier,
        index = index,
        current = current,
        playing = current && player.state.isPlaying,
    ) {
        if (track.similar) {
            Icon(SimilarIcon, "Similar song", tint = Ow.Muted, modifier = Modifier.padding(end = 4.dp).size(14.dp))
        }
        if (showActions) {
            val liked = player.liked(track.id, track.liked)
            OwIconButton(
                if (liked) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                if (liked) "Unlike ${track.title}" else "Like ${track.title}",
                { player.toggleLike(track.id, track.liked) },
                active = liked,
                size = 36.dp,
                iconSize = 18.dp,
            )
            var menu by remember { mutableStateOf(false) }
            Box {
                OwIconButton(Icons.Default.MoreVert, "More for ${track.title}", { menu = true }, size = 36.dp, iconSize = 18.dp)
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = Ow.Raised) {
                    if (onHide != null) {
                        DropdownMenuItem(
                            text = { Text("Not in this station") },
                            leadingIcon = { Icon(Icons.Default.VisibilityOff, null) },
                            onClick = {
                                menu = false
                                onHide(track)
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Never play") },
                        leadingIcon = { Icon(Icons.Default.Block, null) },
                        onClick = {
                            menu = false
                            player.ban(track.id)
                        },
                    )
                }
            }
        }
    }
}

/** What a page needs to play its list, and to show which row plays. */
class SongRows(private val player: PlayerHandle, val list: SongList, private val only: Boolean, private val current: String?) {
    /** The row itself plays, and not the same song from somewhere else. */
    private fun plays(row: String) = row == current && player.isActive(list.source)

    fun isCurrent(row: String) = row == current

    val isPlaying: Boolean get() = player.state.isPlaying

    fun label(song: Song): String {
        val name = if (song.artist.isNullOrBlank()) song.title else "${song.title} by ${song.artist}"
        return "${if (plays(song.row) && isPlaying) "Pause" else "Play"} $name"
    }

    fun press(row: String) {
        when {
            plays(row) -> player.toggle()
            only -> player.playList(SongList.whole(list.source, list.songs.filter { it.row == row }))
            else -> player.playList(list, from = row)
        }
    }
}

/** With [only], a row plays its own song and not the list after it. */
@Composable
fun rememberSongRows(list: SongList, only: Boolean = false): SongRows {
    val player = LocalPlayer.current
    val state = player.state
    val current = remember(list, state.current?.trackId, state.row, state.source) { playingRow(list, state) }
    return SongRows(player, list, only, current)
}

/** A song of a list. A tap plays the list from there; without [rows] it only shows the song. */
@Composable
fun SongRow(
    song: Song,
    rows: SongRows?,
    modifier: Modifier = Modifier,
    index: Int? = null,
    withCover: Boolean = true,
    /** Follows the artists. */
    album: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val app = LocalAppData.current
    val current = rows?.isCurrent(song.row) == true
    TrackRow(
        title = song.title,
        subtitle = { ArtistLinks(song.artists, song.artist, album = album, linkPadding = it) },
        cover = { if (withCover) Art(app.trackCover(song.id), song.album?.takeIf { it.isNotBlank() } ?: song.title, Modifier.size(40.dp)) },
        modifier = modifier,
        index = index,
        current = current,
        playing = current && rows.isPlaying,
        banned = rows != null && LocalPlayer.current.banned(song.id, song.banned),
        onClick = rows?.let { { it.press(song.row) } },
        clickLabel = rows?.label(song).orEmpty(),
        trailing = trailing,
    )
}

/** Play and Shuffle for a whole list. [what] names it, as in "Play liked songs". */
@Composable
fun ListButtons(list: SongList, what: String, modifier: Modifier = Modifier, primary: Boolean = false) {
    val player = LocalPlayer.current
    val active = player.isActive(list.source)
    val pauses = active && player.state.isPlaying
    val play = if (pauses) "Pause" else "Play"
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OwButton(
            play,
            { if (active) player.toggle() else player.playList(list) },
            Modifier.semantics { contentDescription = "$play $what" },
            variant = if (primary) Variant.Primary else Variant.Secondary,
            icon = if (pauses) Icons.Default.Pause else Icons.Default.PlayArrow,
        )
        OwButton(
            "Shuffle",
            { player.playList(list, shuffle = true) },
            Modifier.semantics { contentDescription = "Shuffle $what" },
            loading = player.isShuffling(list.source),
            icon = Icons.Default.Shuffle,
        )
    }
}
