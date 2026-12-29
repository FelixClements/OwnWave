package io.github.felixclements.ownwave.ui.library

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.data.searchable
import io.github.felixclements.ownwave.data.textFilter
import io.github.felixclements.ownwave.downloads.DownloadList
import io.github.felixclements.ownwave.downloads.allHere
import io.github.felixclements.ownwave.downloads.songsOf
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LibraryTab
import io.github.felixclements.ownwave.ui.common.Empty
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.ListButtons
import io.github.felixclements.ownwave.ui.common.PagePad
import io.github.felixclements.ownwave.ui.common.SearchField
import io.github.felixclements.ownwave.ui.common.SongRow
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.common.rememberSongRows
import io.github.felixclements.ownwave.ui.downloads.DownloadSwitch
import io.github.felixclements.ownwave.ui.offline.DownloadedCard
import io.github.felixclements.ownwave.ui.offline.NeedsServer
import io.github.felixclements.ownwave.ui.offline.NothingHere
import io.github.felixclements.ownwave.ui.offline.rememberDownloads
import io.github.felixclements.ownwave.ui.offline.rememberListsHere
import io.github.felixclements.ownwave.ui.theme.Ow

/** A tab of the Library without the server: what is on the phone of it. */
@Composable
internal fun downloadedTab(tab: LibraryTab, openFilter: String): TabContent = when (tab) {
    LibraryTab.Playlists -> cardsHere(tab, setOf(Source.PERSONAL_PLAYLIST, Source.PLAYLIST))
    LibraryTab.Releases -> cardsHere(tab, setOf(Source.RELEASE))
    LibraryTab.Liked -> likedHere()
    LibraryTab.Tracks -> tracksHere(openFilter)
    LibraryTab.Artists, LibraryTab.History, LibraryTab.Banned -> TabContent { NeedsServer() }
}

@Composable
private fun cardsHere(tab: LibraryTab, types: Set<String>): TabContent {
    val lists = rememberListsHere(tab) { it.type in types }
    return when {
        lists == null -> TabContent { Spinner() }
        lists.isEmpty() -> TabContent { NothingHere() }
        else -> TabContent(ids = { lists.map { it.list.key } }, items = { items(lists, key = { placeKey(it.list.key) }) { DownloadedCard(it) } }) {}
    }
}

@Composable
private fun likedHere(): TabContent {
    val songs = rememberDownloads(Source.Liked) { state -> state.shelf.lists[DownloadList.keyOf(Source.Liked)]?.let(state.shelf::songsOf).orEmpty() } ?: return TabContent { Spinner() }
    if (songs.isEmpty()) return TabContent { NeedsServer() }
    val list = remember(songs) { SongList.whole(Source.Liked, songs) }
    return songsHere(
        list,
        listOf(
            "play" to { ListButtons(list, "liked songs", Modifier.padding(horizontal = PagePad), primary = true) },
            "download" to { DownloadSwitch(Source.Liked, Modifier.padding(horizontal = PagePad, vertical = 8.dp)) },
        ),
    )
}

/** All songs that are here, whatever they came with. */
@Composable
private fun tracksHere(openFilter: String): TabContent {
    var filter by rememberSaveable { mutableStateOf(openFilter) }
    val query = filter.trim()
    val songs = rememberDownloads(query) { state ->
        val fits = textFilter(query)
        state.shelf.allHere.filter { query.isEmpty() || fits(searchable(it.title, it.artist, it.album)) }
    }
    val field: Pair<String, @Composable () -> Unit> = "filter" to {
        SearchField(
            filter,
            { filter = it },
            stringResource(R.string.offline_filter),
            Icons.Default.Search,
            Modifier.padding(horizontal = PagePad).padding(bottom = 16.dp),
            height = 40.dp,
            shape = RoundedCornerShape(6.dp),
        )
    }
    if (songs == null) return TabContent(listOf(field)) { Spinner() }
    if (songs.isEmpty()) return TabContent(listOf(field)) { if (query.isEmpty()) NothingHere() else Empty(stringResource(R.string.offline_no_match, query)) }
    // What the server calls all tracks is more than this.
    val list = remember(songs) { SongList.whole(Source(Source.SEARCH, name = "Downloads"), songs) }
    return songsHere(list, listOf(field))
}

@Composable
private fun songsHere(list: SongList, above: List<Pair<String, @Composable () -> Unit>>): TabContent {
    val rows = rememberSongRows(list)
    return TabContent(
        above,
        ids = { list.songs.map { it.row } },
        items = {
            items(list.songs, key = { placeKey(it.row) }, span = { GridItemSpan(maxLineSpan) }) { song: Song ->
                SongRow(song, rows, from = list.source) { Text(Format.duration(song.durationMs?.let { it / 1000.0 }), fontSize = 13.sp, color = Ow.Muted) }
            }
        },
    ) {}
}
