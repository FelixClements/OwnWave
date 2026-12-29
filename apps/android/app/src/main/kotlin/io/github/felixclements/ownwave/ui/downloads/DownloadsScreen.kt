package io.github.felixclements.ownwave.ui.downloads

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.container
import io.github.felixclements.ownwave.downloads.DownloadList
import io.github.felixclements.ownwave.downloads.DownloadedSong
import io.github.felixclements.ownwave.downloads.DownloadsState
import io.github.felixclements.ownwave.downloads.ListStatus
import io.github.felixclements.ownwave.downloads.dailyType
import io.github.felixclements.ownwave.downloads.hasFailed
import io.github.felixclements.ownwave.downloads.shown
import io.github.felixclements.ownwave.downloads.statusOf
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.common.AppData
import io.github.felixclements.ownwave.ui.common.Art
import io.github.felixclements.ownwave.ui.common.Empty
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.OwIconButton
import io.github.felixclements.ownwave.ui.common.PagePad
import io.github.felixclements.ownwave.ui.common.PageTitle
import io.github.felixclements.ownwave.ui.common.SectionHeader
import io.github.felixclements.ownwave.ui.common.TopSpacer
import io.github.felixclements.ownwave.ui.offline.OnlyDownloadsSwitch
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.player.playsOn
import io.github.felixclements.ownwave.ui.rememberPageListState
import io.github.felixclements.ownwave.ui.route
import io.github.felixclements.ownwave.ui.settings.DownloadsStatus
import io.github.felixclements.ownwave.ui.settings.OtherDownloads
import io.github.felixclements.ownwave.ui.settings.songsAndSize
import io.github.felixclements.ownwave.ui.theme.Ow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/** What the page shows, counted away from the main thread: a list can have thousands of songs. */
private class Overview(val state: DownloadsState, val lists: List<Pair<DownloadList, ListStatus>>, val failed: List<DownloadedSong>)

private fun overview(state: DownloadsState) =
    Overview(state, state.shelf.shown.map { it to state.shelf.statusOf(it) }, state.shelf.songs.values.filter { it.hasFailed })

/** Everything that is on the phone, or will be: what it takes, what it waits for and what failed. */
@Composable
fun DownloadsScreen() {
    val context = LocalContext.current
    val downloads = context.container.downloads
    val switches = LocalDownloadSwitches.current
    val now by remember { downloads.state.map(::overview).flowOn(Dispatchers.Default) }.collectAsStateWithLifecycle(remember { overview(downloads.state.value) })
    var removing by remember { mutableStateOf<Pair<DownloadList, ListStatus>?>(null) }

    LazyColumn(state = rememberPageListState(), modifier = Modifier.fillMaxSize()) {
        item(key = "top") {
            Column {
                TopSpacer()
                PageTitle(stringResource(R.string.downloads), Modifier.padding(top = 8.dp), subtitle = if (now.lists.isEmpty()) null else context.songsAndSize(now.state))
                Column(Modifier.padding(horizontal = PagePad).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OnlyDownloadsSwitch()
                    DownloadsStatus(now.state.status)
                    if (now.lists.sumOf { (_, status) -> status.done } > now.state.shelf.songs.values.count { it.file != null }) Note(stringResource(R.string.downloads_counted))
                }
            }
        }
        if (now.lists.isEmpty()) {
            item(key = "empty") { Empty(stringResource(R.string.downloads_empty), icon = Icons.Default.Download, body = stringResource(R.string.downloads_empty_hint)) }
        }
        items(now.lists, key = { (list) -> list.key }) { (list, status) ->
            ListRow(list, status, now.state) { removing = list to status }
        }
        if (now.failed.isNotEmpty()) {
            item(key = "failed") {
                Column(Modifier.padding(horizontal = PagePad).padding(top = 32.dp)) {
                    SectionHeader(stringResource(R.string.downloads_failed)) { OwButton(stringResource(R.string.downloads_retry_all), { downloads.retry() }, small = true) }
                    Note(stringResource(R.string.downloads_failed_hint))
                }
            }
            items(now.failed, key = { "failed-${it.id}" }) { FailedRow(it) { downloads.retry(setOf(it.id)) } }
        }
        if (now.state.others > 0) item(key = "others") { Column(Modifier.padding(horizontal = PagePad, vertical = 32.dp)) { OtherDownloads(now.state.others) } }
        item(key = "end") { Spacer(Modifier.height(32.dp)) }
    }
    removing?.let { (list, status) -> RemoveDialog(list.name(), status, onDismiss = { removing = null }) { switches.turnOff(list.source) } }
}

@Composable
private fun Note(text: String) = Text(text, fontSize = 13.sp, color = Ow.Muted)

@Composable
internal fun DownloadList.name() = source.name.ifEmpty { stringResource(R.string.downloads_unnamed) }

@Composable
private fun ListRow(list: DownloadList, status: ListStatus, state: DownloadsState, onRemove: () -> Unit) {
    val nav = LocalNavigator.current
    val player = LocalPlayer.current
    val source = list.source
    val name = list.name()
    val route = source.route()
    val plays = player.state.isPlaying && playsOn(source.played(), player.state)
    Row(Modifier.fillMaxWidth().padding(start = PagePad, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier
                .weight(1f)
                .then(if (route == null) Modifier else Modifier.clickable(role = Role.Button) { nav.push(route) })
                .heightIn(min = 64.dp)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Art(LocalAppData.current.coverOf(list), name, Modifier.size(48.dp))
            Column(Modifier.weight(1f)) {
                Text(name, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                kindOf(list)?.let { Note(stringResource(it)) }
                Note(listHint(status, state.status))
            }
        }
        if (status.bytes > 0) {
            OwIconButton(
                if (plays) Icons.Default.Pause else Icons.Default.PlayArrow,
                stringResource(if (plays) R.string.downloads_pause_list else R.string.downloads_play_list, name),
                { player.playOrToggle(list, state) },
                size = 48.dp,
                tint = Ow.Ink,
            )
        }
        OwIconButton(Icons.Default.Delete, stringResource(R.string.downloads_remove_list, name), onRemove, size = 48.dp)
    }
}

internal fun kindOf(list: DownloadList): Int? = if (list.dailyType != null) R.string.auto_made_for_you else kindOf(list.source)

internal fun kindOf(source: Source): Int? = when (source.type) {
    Source.STATION -> R.string.downloads_kind_station
    Source.RELEASE -> R.string.downloads_kind_release
    Source.PLAYLIST -> R.string.downloads_kind_spotify
    Source.PERSONAL_PLAYLIST -> R.string.downloads_kind_playlist
    Source.LIKED -> null
    else -> R.string.downloads_kind_recovered
}

/** The cover of a daily station has the day in its address, which nobody knows without the server: that of its first song is on the phone. */
internal fun AppData.coverOf(list: DownloadList): String? =
    list.songs.firstOrNull()?.takeIf { list.dailyType != null }?.let(::trackCover) ?: coverOf(list.source)

internal fun AppData.coverOf(source: Source): String? {
    val id = source.id ?: return null
    return when (source.type) {
        Source.STATION -> stationCover(id)
        Source.RELEASE -> releaseCover(id)
        Source.ARTIST -> artistCover(id)
        Source.PLAYLIST -> playlistCover(id)
        Source.PERSONAL_PLAYLIST -> personalPlaylistCover(id, null)
        else -> null
    }
}

@Composable
private fun FailedRow(song: DownloadedSong, onRetry: () -> Unit) {
    val title = song.song.title
    Row(
        Modifier.fillMaxWidth().padding(horizontal = PagePad, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            song.song.artist?.let { Text(it, fontSize = 13.sp, color = Ow.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        OwButton(stringResource(R.string.try_again), onRetry, small = true)
    }
}
