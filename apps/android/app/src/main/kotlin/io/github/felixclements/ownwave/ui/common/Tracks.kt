package io.github.felixclements.ownwave.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.player.PlayerHandle
import io.github.felixclements.ownwave.ui.player.playingRow
import io.github.felixclements.ownwave.ui.player.playsOn
import io.github.felixclements.ownwave.ui.theme.Ow

/**
 * A row of the web's TrackList: number (or the equalizer while it plays), cover, title and artist,
 * a star on a similar song, then like and the song's menu.
 */
@Composable
fun TrackListRow(
    song: Song,
    from: Source,
    index: Int?,
    modifier: Modifier = Modifier,
    current: Boolean = LocalPlayer.current.state.current?.trackId == song.id,
) {
    val app = LocalAppData.current
    val player = LocalPlayer.current
    TrackRow(
        title = song.title,
        subtitle = { ArtistLinks(song.artists, song.artist, Modifier.padding(it)) },
        cover = { Art(app.trackCover(song.id), song.album?.takeIf { it.isNotBlank() } ?: song.title, Modifier.size(40.dp)) },
        modifier = modifier,
        index = index,
        current = current,
        playing = current && player.state.isPlaying,
        trackId = song.id,
        menu = SongMenuTarget(song.title, song, from),
    ) {
        if (song.similar) {
            Icon(SimilarIcon, "Similar song", tint = Ow.Muted, modifier = Modifier.padding(end = 4.dp).size(14.dp))
        }
        val liked = player.liked(song.id, song.liked)
        OwIconButton(
            if (liked) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
            if (liked) "Unlike ${song.title}" else "Like ${song.title}",
            { player.toggleLike(song.id, song.liked) },
            active = liked,
            size = 36.dp,
            iconSize = 18.dp,
        )
    }
}

/** What a page needs to play its list, and to show which row plays. */
class SongRows(private val player: PlayerHandle, val list: SongList, private val only: Boolean, private val current: String?) {
    /** The row itself plays, and not the same song from somewhere else. */
    private fun plays(row: String) = row == current && playsOn(list.source, player.state) && !player.state.isQueued

    fun isCurrent(row: String) = row == current

    val isPlaying: Boolean get() = player.state.isPlaying

    /** [kind] is for a page with more than songs: "Play song Deep by Oxia". */
    fun label(song: Song, kind: String? = null): String {
        val name = if (song.artist.isNullOrBlank()) song.title else "${song.title} by ${song.artist}"
        return listOfNotNull(if (plays(song.row) && isPlaying) "Pause" else "Play", kind, name).joinToString(" ")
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
    /** Its release follows the artists, with a link. */
    withRelease: Boolean = false,
    /** What a screen reader calls it, see [SongRows.label]. */
    kind: String? = null,
    /** What its menu queues it from. */
    from: Source? = rows?.list?.source,
    /** The user does something with it: plays it, follows a link or opens the menu. */
    onUse: () -> Unit = {},
    /** What only this page has in the menu. */
    extra: List<MenuEntry> = emptyList(),
    /** See [TrackRow]. */
    place: String? = null,
    actions: List<CustomAccessibilityAction> = emptyList(),
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val app = LocalAppData.current
    val current = rows?.isCurrent(song.row) == true
    TrackRow(
        title = song.title,
        subtitle = {
            ArtistLinks(
                song.artists,
                song.artist,
                album = song.album.takeIf { withRelease },
                releaseId = song.releaseId,
                linkPadding = it,
                onNavigate = onUse,
            )
        },
        cover = { if (withCover) Art(app.trackCover(song.id), song.album?.takeIf { it.isNotBlank() } ?: song.title, Modifier.size(40.dp)) },
        modifier = modifier,
        index = index,
        current = current,
        playing = current && rows.isPlaying,
        banned = rows != null && LocalPlayer.current.banned(song.id, song.banned),
        trackId = song.id,
        onClick = rows?.let {
            {
                onUse()
                it.press(song.row)
            }
        },
        clickLabel = rows?.label(song, kind).orEmpty(),
        menu = SongMenuTarget(song.title, song, from, extra = extra),
        onMenu = onUse,
        place = place,
        actions = actions,
        trailing = trailing,
    )
}

/** Play and Shuffle for a whole list. [what] names it, as in "Play liked songs". */
@Composable
fun ListButtons(list: SongList, what: String, modifier: Modifier = Modifier, primary: Boolean = false) {
    val player = LocalPlayer.current
    val pauses = player.isActive(list.source) && player.state.isPlaying
    val play = if (pauses) "Pause" else "Play"
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OwButton(
            play,
            { player.playOrToggle(list) },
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
