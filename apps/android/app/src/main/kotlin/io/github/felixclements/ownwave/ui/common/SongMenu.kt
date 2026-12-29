package io.github.felixclements.ownwave.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Restore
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.downloads.LocalDownloadMarks
import io.github.felixclements.ownwave.ui.offline.LocalWhy
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.playlists.LocalPersonalPlaylists
import io.github.felixclements.ownwave.ui.playlists.ToAdd
import io.github.felixclements.ownwave.ui.theme.Ow

class MenuEntry(val label: String, val icon: ImageVector, val onSelect: () -> Unit)

/** What a menu is about. */
class SongMenuTarget(
    val title: String,
    /** The song and where the user found it. A playlist track without a file has none: only [extra] shows. */
    val song: Song? = null,
    val from: Source? = null,
    /** It is hidden on the station it is from. */
    val hidden: Boolean = false,
    /** What only this place offers, after what every song has. */
    val extra: List<MenuEntry> = emptyList(),
) {
    val isEmpty: Boolean get() = (song == null || from == null) && extra.isEmpty()
}

/** Whether the menu of a row is open, and for which song: Now Playing can go on to another one meanwhile. */
class SongMenuState {
    var open by mutableStateOf<SongMenuTarget?>(null)
}

@Composable
fun rememberSongMenu(): SongMenuState = remember { SongMenuState() }

/** What can be done with a song, the same everywhere. New entries go here. */
@Composable
private fun songEntries(target: SongMenuTarget, onNavigate: () -> Unit): List<MenuEntry> {
    val player = LocalPlayer.current
    val nav = LocalNavigator.current
    val playlists = LocalPersonalPlaylists.current
    val song = target.song ?: return target.extra
    val from = target.from ?: return target.extra
    val liked = player.liked(song.id, song.liked)
    val why = LocalWhy.current.value
    val waits = why != null && !LocalDownloadMarks.current.of(song.id).value
    val away = why?.let { stringResource(R.string.offline_needs_server, it.text) }
    return buildList {
        add(MenuEntry("Play next", Icons.AutoMirrored.Filled.PlaylistPlay) { player.enqueue(song, from, first = true, waits) })
        add(MenuEntry("Add to queue", Icons.AutoMirrored.Filled.QueueMusic) { player.enqueue(song, from, waits = waits) })
        add(MenuEntry("Add to playlist", Icons.AutoMirrored.Filled.PlaylistAdd) { if (away != null) player.say(away) else playlists.addToPlaylist(ToAdd(song.title, listOf(song))) })
        add(MenuEntry("Start station", Icons.Default.Radio) { if (away != null) player.say(away) else player.startStation(song.id) })
        song.artists.forEach { artist ->
            add(
                MenuEntry(if (song.artists.size > 1) "Go to ${artist.name}" else "Go to artist", Icons.Default.Person) {
                    onNavigate()
                    nav.push(Route.Artist(artist.id))
                },
            )
        }
        song.releaseId?.let { id ->
            add(
                MenuEntry("Go to release", Icons.Default.Album) {
                    onNavigate()
                    nav.push(Route.Release(id))
                },
            )
        }
        add(
            MenuEntry(if (liked) "Unlike" else "Like", if (liked) Icons.Default.Favorite else Icons.Default.FavoriteBorder) {
                player.toggleLike(song.id, song.liked)
            },
        )
        if (from.isStation && !target.hidden) {
            add(MenuEntry("Not in this station", Icons.Default.VisibilityOff) { player.hide(from.id.orEmpty(), song.id) })
        }
        if (player.banned(song.id, song.banned)) {
            add(MenuEntry("Allow again", Icons.Default.Restore) { player.allow(song.id) })
        } else {
            add(MenuEntry("Never play", Icons.Default.Block) { player.ban(song.id) })
        }
        addAll(target.extra)
    }
}

/** The button that opens a song's menu, and the menu. A long press on the row opens it too, through [state]. */
@Composable
fun SongMenu(
    target: SongMenuTarget,
    modifier: Modifier = Modifier,
    state: SongMenuState = rememberSongMenu(),
    size: Dp = 40.dp,
    tint: Color? = null,
    /** Before another page opens. */
    onNavigate: () -> Unit = {},
) {
    val close = { state.open = null }
    Box(modifier) {
        OwIconButton(Icons.Default.MoreVert, "More for ${target.title}", { state.open = target }, size = size, iconSize = 18.dp, tint = tint)
        DropdownMenu(expanded = state.open != null, onDismissRequest = close, containerColor = Ow.Raised) {
            val open = state.open ?: return@DropdownMenu
            Text(
                open.title,
                fontSize = 12.sp,
                color = Ow.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 260.dp).padding(horizontal = 16.dp, vertical = 8.dp).clearAndSetSemantics {},
            )
            songEntries(open, onNavigate).forEach { entry ->
                DropdownMenuItem(
                    text = { Text(entry.label) },
                    leadingIcon = { Icon(entry.icon, null, Modifier.size(20.dp)) },
                    onClick = {
                        close()
                        entry.onSelect()
                    },
                )
            }
        }
    }
}
