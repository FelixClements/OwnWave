package io.github.felixclements.ownwave.ui.playlists

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlaylistRemove
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.felixclements.ownwave.api.models.PersonalPlaylist
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.data.PlaylistChanges
import io.github.felixclements.ownwave.data.PlaylistView
import io.github.felixclements.ownwave.data.isPending
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.SongPage
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.Art
import io.github.felixclements.ownwave.ui.common.Empty
import io.github.felixclements.ownwave.ui.common.ErrorText
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.HeroHeader
import io.github.felixclements.ownwave.ui.common.ListButtons
import io.github.felixclements.ownwave.ui.common.LoadFailed
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.LocalTopInset
import io.github.felixclements.ownwave.ui.common.MenuEntry
import io.github.felixclements.ownwave.ui.common.Mutation
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.OwIconButton
import io.github.felixclements.ownwave.ui.common.PagePad
import io.github.felixclements.ownwave.ui.common.SongRow
import io.github.felixclements.ownwave.ui.common.SongRows
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.common.TopSpacer
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.common.aspectSquare
import io.github.felixclements.ownwave.ui.common.rememberArtColor
import io.github.felixclements.ownwave.ui.common.rememberMutation
import io.github.felixclements.ownwave.ui.common.rememberSongRows
import io.github.felixclements.ownwave.ui.common.rememberStations
import io.github.felixclements.ownwave.ui.downloads.DownloadSwitch
import io.github.felixclements.ownwave.ui.downloads.PageNotLoaded
import io.github.felixclements.ownwave.ui.offline.DownloadedPage
import io.github.felixclements.ownwave.ui.offline.LocalWhy
import io.github.felixclements.ownwave.ui.offline.showsDownloads
import io.github.felixclements.ownwave.ui.player.Announcement
import io.github.felixclements.ownwave.ui.player.moved
import io.github.felixclements.ownwave.ui.rememberPageListState
import io.github.felixclements.ownwave.ui.stations.PlaylistStationButton
import io.github.felixclements.ownwave.ui.theme.Ow
import kotlinx.coroutines.delay

/** The cover follows this long after the last change, and not each step of a move. */
private const val COVER_AFTER_MS = 1000L
private const val LONG_NAME = 24
private const val VERY_LONG_NAME = 60

/** apps/web/src/pages/PersonalPlaylist.tsx: one of the user's own playlists. */
@Composable
fun PersonalPlaylistScreen(id: String) {
    val nav = LocalNavigator.current
    val playlists = LocalPersonalPlaylists.current
    val changes = remember(playlists, id) { playlists.changesOf(id) }
    val view by changes.view.collectAsStateWithLifecycle()
    var deleting by rememberSaveable { mutableStateOf(false) }
    val why = LocalWhy.current.value
    // Another device can have changed it since the user was here.
    LifecycleStartEffect(changes, why == null) {
        if (why == null) changes.open()
        onStopOrDispose {}
    }
    val playlist = view.playlist
    val listState = rememberPageListState()
    if (showsDownloads(playlist != null, view.gone)) return DownloadedPage(Source.personalPlaylist(id, ""), listState, changes::open)
    when {
        view.gone && deleting -> LaunchedEffect(Unit) { nav.replace(Route.Playlists) }
        view.gone -> Instead {
            Empty("Playlist not found", body = "It was deleted, maybe on another device, or it is not one of yours.") {
                OwButton("Your playlists", { nav.replace(Route.Playlists) }, variant = Variant.Primary)
            }
        }
        playlist != null -> PlaylistPage(changes, view, playlist, listState, deleting) { deleting = it }
        view.error != null -> Instead {
            PageNotLoaded(Source.personalPlaylist(id, ""), "Could not load this playlist", view.error, changes::open)
        }
        else -> Instead { Spinner() }
    }
}

@Composable
private fun Instead(content: @Composable () -> Unit) = Column(Modifier.fillMaxSize()) {
    TopSpacer()
    content()
}

@Composable
private fun PlaylistPage(changes: PlaylistChanges, view: PlaylistView, playlist: PersonalPlaylist, listState: LazyListState, deleting: Boolean, onDelete: (Boolean) -> Unit) {
    val nav = LocalNavigator.current
    val playlists = LocalPersonalPlaylists.current
    val drag = rememberRowDrag(listState)
    val station = rememberStations().data?.find { it.personalPlaylist?.id == playlist.id }
    val save = rememberMutation()
    var renaming by rememberSaveable { mutableStateOf(false) }
    // The last change that TalkBack has no other word for.
    var said by remember { mutableStateOf("") }

    // As the user left it, until the next view says the same.
    var order by remember(view) { mutableStateOf(view.songs) }
    val source = Source.personalPlaylist(playlist.id, playlist.name)
    val list = remember(view.songs, view.more, source) {
        SongList(source, SongPage(view.songs.filterNot { it.isPending }, at = 0, next = view.songs.size, more = view.more))
    }
    val rows = rememberSongRows(list)

    fun move(from: Int, to: Int) {
        val song = order.getOrNull(from) ?: return
        if (from == to || to !in order.indices || song.isPending) return
        // The page stays where it is, and does not follow the song that was at its top.
        listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
        val place = order.placeFor(from, to)
        order = order.moved(from, to)
        playlists.move(playlist.id, song, place)
        said = "${song.title}: ${to + 1} of ${playlist.songCount}"
    }

    val from = remember(order, drag.key) { drag.key?.let { key -> order.indexOfFirst { it.row == key } } ?: -1 }
    val held = order.getOrNull(from)
    // Another device can take it off meanwhile.
    LaunchedEffect(drag.key, held == null) { if (held == null) drag.end() }

    LaunchedEffect(listState, changes) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index to listState.layoutInfo.totalItemsCount }
            .collect { (last, total) -> if (last != null && last >= total - 20 && !changes.view.value.readFailed) changes.loadMore() }
    }

    Box(Modifier.fillMaxSize().followsDrag(drag) { drag.to?.let { move(from, it) } }) {
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            // One item, see RowDrag.FIRST.
            item(key = "hero") {
                Column {
                    Hero(playlist)
                    Actions(playlist, list, station, save, onRename = { renaming = true }, onDelete = { onDelete(true) })
                    ErrorText(save.error, Modifier.padding(horizontal = PagePad).padding(bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite })
                    if (playlist.songCount > 0) DownloadSwitch(list.source, Modifier.padding(horizontal = PagePad).padding(bottom = 8.dp))
                }
            }
            itemsIndexed(order, key = { _, song -> song.row }, contentType = { _, _ -> RowDrag.ROW }) { i, song ->
                val to = drag.to
                val shift by animateFloatAsState(
                    when {
                        from < 0 || to == null || i == from -> 0f
                        i in from + 1..to -> -drag.space
                        i in to until from -> drag.space
                        else -> 0f
                    },
                    label = "shift",
                )
                EntryRow(
                    song,
                    rows,
                    drag,
                    place = "${i + 1} of ${playlist.songCount}",
                    actions = buildList {
                        if (song.isPending) return@buildList
                        if (i > 0) add(CustomAccessibilityAction("Move up") { move(i, i - 1); true })
                        if (i < order.lastIndex) add(CustomAccessibilityAction("Move down") { move(i, i + 1); true })
                        add(CustomAccessibilityAction("Remove") { playlists.remove(playlist.id, song); true })
                    },
                    onRemove = { playlists.remove(playlist.id, song) },
                    Modifier.graphicsLayer {
                        // Without a drag there is nothing to move back from: the row has its new place.
                        translationY = if (from < 0) 0f else shift
                        // It is drawn below, on top of the others.
                        alpha = if (i == from) 0f else 1f
                    },
                )
            }
            if (order.isEmpty() && !view.more) {
                item(key = "empty") {
                    Empty(
                        "This playlist is empty",
                        icon = Icons.AutoMirrored.Filled.PlaylistAdd,
                        body = "Choose “Add to playlist” in the menu of any song, or on the page of a release.",
                    ) { OwButton("Find songs", { nav.tab(Route.Search) }, variant = Variant.Primary) }
                }
            }
            if (view.readFailed) {
                item(key = "error") { LoadFailed("Could not load more songs", changes::loadMore) }
            } else if (view.more) {
                item(key = "more") { Spinner() }
            }
            item(key = "end") { Spacer(Modifier.height(32.dp)) }
        }
        if (held != null) {
            EntryRow(
                held,
                rows,
                drag,
                place = null,
                actions = emptyList(),
                onRemove = {},
                Modifier.graphicsLayer { translationY = drag.top }.shadow(8.dp).background(Ow.Raised).clearAndSetSemantics {},
            )
        }
        ScrollsAtEdges(drag, LocalTopInset.current, order.size)
        Announcement(said)
    }

    if (renaming) RenamePlaylistDialog(playlist) { renaming = false }
    if (deleting) DeletePlaylistDialog(playlist, station) { onDelete(false) }
}

@Composable
private fun EntryRow(
    song: Song,
    rows: SongRows,
    drag: RowDrag,
    place: String?,
    actions: List<CustomAccessibilityAction>,
    onRemove: () -> Unit,
    modifier: Modifier,
) {
    if (song.isPending) {
        // Nothing can be done with it until the server has made it.
        SongRow(song, null, modifier.alpha(0.6f))
        return
    }
    SongRow(
        song,
        rows,
        modifier,
        extra = listOf(MenuEntry("Remove from this playlist", Icons.Default.PlaylistRemove, onRemove)),
        place = place,
        actions = actions,
    ) { DragHandle(drag, song.row) }
}

@Composable
private fun Hero(playlist: PersonalPlaylist) {
    val app = LocalAppData.current
    var version by remember { mutableStateOf(playlist.version) }
    LaunchedEffect(playlist.version) {
        delay(COVER_AFTER_MS)
        version = playlist.version
    }
    val cover = app.personalPlaylistCover(playlist.id, version)
    HeroHeader(
        color = rememberArtColor(cover, playlist.name),
        art = { Art(cover, playlist.name, Modifier.fillMaxWidth().aspectSquare()) },
        kind = "Your playlist",
        title = playlist.name,
        titleSize = when {
            playlist.name.length > VERY_LONG_NAME -> 20.sp
            playlist.name.length > LONG_NAME -> 24.sp
            else -> 36.sp
        },
        meta = {
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(Format.plural(playlist.songCount, "song")) }
                    if (playlist.durationSeconds > 0) append("  •  ${Format.duration(playlist.durationSeconds)}")
                    append("  •  Only you see it")
                },
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
            )
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Actions(playlist: PersonalPlaylist, list: SongList, station: Station?, save: Mutation, onRename: () -> Unit, onDelete: () -> Unit) = FlowRow(
    Modifier.fillMaxWidth().padding(horizontal = PagePad, vertical = 16.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
    itemVerticalAlignment = Alignment.CenterVertically,
) {
    val nav = LocalNavigator.current
    if (playlist.songCount > 0) {
        ListButtons(list, playlist.name, primary = true)
        PlaylistStationButton(playlist.id, playlist.name, station, save)
    }
    OwIconButton(Icons.Default.Edit, "Rename ${playlist.name}", onRename, size = 48.dp)
    OwIconButton(Icons.Default.Delete, "Delete ${playlist.name}", onDelete, size = 48.dp)
    if (station != null) {
        Text(
            "Go to its station",
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clickable(role = Role.Button) { nav.push(Route.Station(station.id)) }.padding(vertical = 14.dp),
        )
    }
}
