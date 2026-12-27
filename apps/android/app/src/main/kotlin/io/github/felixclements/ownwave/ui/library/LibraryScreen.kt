package io.github.felixclements.ownwave.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.felixclements.ownwave.api.apis.PlaybackApi.FeedbackListFeedback
import io.github.felixclements.ownwave.data.bannedOrLiked
import io.github.felixclements.ownwave.data.songPage
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.SongPage
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LibraryTab
import io.github.felixclements.ownwave.ui.common.Empty
import io.github.felixclements.ownwave.ui.common.ErrorText
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.ListButtons
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.PagePad
import io.github.felixclements.ownwave.ui.common.PageTitle
import io.github.felixclements.ownwave.ui.common.SearchField
import io.github.felixclements.ownwave.ui.common.SongRow
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.common.TabItem
import io.github.felixclements.ownwave.ui.common.Tabs
import io.github.felixclements.ownwave.ui.common.TopSpacer
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.common.rememberMutation
import io.github.felixclements.ownwave.ui.common.rememberSongRows
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.rememberPageListState
import io.github.felixclements.ownwave.ui.theme.Ow
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val PAGE = 100

private val LibraryTab.label
    get() = when (this) {
        LibraryTab.Tracks -> "All tracks"
        LibraryTab.Liked -> "Liked"
        LibraryTab.History -> "Recently played"
        LibraryTab.Banned -> "Banned"
    }

/**
 * apps/web/src/pages/Library.tsx: all tracks (filterable), liked, recently played, banned. Each loads
 * more as it scrolls, and a tap plays the list from there. Banned songs do not play.
 */
@Composable
fun LibraryScreen(openTab: LibraryTab = LibraryTab.Tracks, openFilter: String = "") {
    val app = LocalAppData.current
    val player = LocalPlayer.current
    var tab by rememberSaveable { mutableStateOf(openTab) }
    var filter by rememberSaveable { mutableStateOf(openFilter) }
    var query by rememberSaveable { mutableStateOf(openFilter) }
    LaunchedEffect(filter) {
        delay(250)
        query = filter.trim()
    }
    val listState = rememberPageListState()
    val scope = rememberCoroutineScope()
    // The pages stay cached for this visit, so back finds the list as long as it was.
    val visit = rememberSaveable { UUID.randomUUID().toString() }
    val key = "library:$tab"
    val source = when (tab) {
        LibraryTab.Tracks -> Source.allTracks(query)
        LibraryTab.Liked -> Source.Liked
        LibraryTab.History -> Source.Recent
        LibraryTab.Banned -> null
    }
    val songs = remember(tab, source) {
        val id = "$visit|$source"
        LoadedSongs(
            scope,
            (app.cache[key] as? Pair<*, *>)?.takeIf { it.first == id }?.second as? SongPage,
            keep = { app.cache[key] = id to it },
        ) { offset ->
            if (source != null) {
                app.apis.songPage(source, offset, PAGE)
            } else {
                app.apis.bannedOrLiked(FeedbackListFeedback.BAN, offset, PAGE).map { (rows, total) ->
                    SongPage(rows, offset, offset + rows.size, rows.isNotEmpty() && offset + rows.size < (total ?: Int.MAX_VALUE))
                }
            }
        }
    }
    val list = remember(songs.page, source) { SongList(source ?: Source(Source.LIBRARY, name = "Banned songs"), songs.page) }
    val rows = rememberSongRows(list).takeIf { source != null }
    val remove = rememberMutation()

    // Load the next page near the end of the list, like the web's sentinel.
    LaunchedEffect(listState, songs) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index to listState.layoutInfo.totalItemsCount }
            .collect { (last, total) -> if (last != null && last >= total - 10) songs.loadMore() }
    }

    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        item(key = "head") {
            Column(Modifier.padding(horizontal = PagePad)) {
                TopSpacer()
                PageTitle("Library", Modifier.padding(top = 8.dp))
                Tabs(
                    LibraryTab.entries.map { TabItem(it, it.label) },
                    tab,
                    {
                        // Songs may have been liked or played since. The tracks keep the length they had.
                        if (it != tab && it != LibraryTab.Tracks) app.cache.remove("library:$it")
                        tab = it
                    },
                    Modifier.padding(vertical = 16.dp),
                )
                ErrorText(remove.error)
            }
        }
        if (tab == LibraryTab.Tracks) {
            item(key = "filter") {
                SearchField(
                    filter,
                    { filter = it },
                    "Filter by title, artist or album",
                    Icons.Default.Search,
                    Modifier.padding(horizontal = PagePad).padding(bottom = 16.dp),
                    height = 40.dp,
                    shape = RoundedCornerShape(6.dp),
                )
            }
        }
        if (list.songs.isEmpty()) {
            item(key = "empty") {
                when {
                    songs.error != null -> LoadFailed(songs.error, songs::retry)
                    list.loaded.more -> Spinner()
                    else -> NoSongs(tab, query)
                }
            }
        } else {
            if (tab == LibraryTab.Liked) {
                item(key = "play") {
                    ListButtons(list, "liked songs", Modifier.padding(horizontal = PagePad).padding(bottom = 16.dp), primary = true)
                }
            }
            // One that was allowed again from its menu goes, as with the button.
            val songsShown = if (tab == LibraryTab.Banned) list.songs.filter { player.banned(it.id, true) } else list.songs
            items(songsShown, key = { "s-${it.row}" }) { song ->
                SongRow(song, rows, from = list.source) {
                    when (tab) {
                        LibraryTab.Tracks -> Text(Format.duration(song.durationMs?.let { it / 1000.0 }), fontSize = 13.sp, color = Ow.Muted)
                        LibraryTab.History -> Text(playedAt(song), fontSize = 13.sp, color = Ow.Muted)
                        else -> {
                            val action = if (tab == LibraryTab.Liked) "Unlike" else "Allow again"
                            OwButton(
                                action,
                                {
                                    remove.run<Unit?>(tag = song.id, onSuccess = { songs.remove(song.row) }) {
                                        if (tab == LibraryTab.Liked) player.unlike(song.id) else player.allow(song.id)
                                    }
                                },
                                Modifier.semantics { contentDescription = "$action ${song.title}" },
                                variant = Variant.Ghost,
                                small = true,
                                loading = remove.pending && remove.tag == song.id,
                            )
                        }
                    }
                }
            }
            if (songs.error != null) {
                item(key = "error") { LoadFailed("Could not load more songs", songs::retry) }
            } else if (list.loaded.more) {
                item(key = "more") { Spinner() }
            }
        }
        item(key = "end") { Spacer(Modifier.height(32.dp)) }
    }
}

@Composable
private fun LoadFailed(error: String?, retry: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ErrorText(error)
        OwButton("Try again", retry, small = true)
    }
}

/** When this row of recently played was played: the server's time is part of its row. */
private fun playedAt(song: Song): String =
    runCatching { Format.timeAgo(OffsetDateTime.parse(song.row.substringAfter(' '))) }.getOrDefault("")

@Composable
private fun NoSongs(tab: LibraryTab, query: String) = when (tab) {
    LibraryTab.Tracks -> Empty(
        if (query.isNotEmpty()) "No tracks match “$query”" else "Your library is empty",
        icon = Icons.Default.LibraryMusic,
        body = if (query.isEmpty()) "An admin scans the music folder from the Admin page." else null,
    )
    LibraryTab.Liked -> Empty("No liked songs yet", icon = Icons.Default.FavoriteBorder, body = "Tap the heart while a song plays.")
    LibraryTab.History -> Empty("Nothing played yet", icon = Icons.Default.History)
    LibraryTab.Banned -> Empty("Nothing banned", icon = Icons.Default.Block, body = "Songs you ban never play again on any station.")
}
