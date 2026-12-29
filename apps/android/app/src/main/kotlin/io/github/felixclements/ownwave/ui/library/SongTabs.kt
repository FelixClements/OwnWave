package io.github.felixclements.ownwave.ui.library

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.items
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import io.github.felixclements.ownwave.api.apis.PlaybackApi.FeedbackListFeedback
import io.github.felixclements.ownwave.container
import io.github.felixclements.ownwave.data.bannedOrLiked
import io.github.felixclements.ownwave.data.songPage
import io.github.felixclements.ownwave.outbox.owner
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.SongPage
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LibraryTab
import io.github.felixclements.ownwave.ui.common.Empty
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.ListButtons
import io.github.felixclements.ownwave.ui.common.LoadFailed
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.PagePad
import io.github.felixclements.ownwave.ui.common.SearchField
import io.github.felixclements.ownwave.ui.common.SongRow
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.common.rememberSongRows
import io.github.felixclements.ownwave.ui.downloads.DownloadSwitch
import io.github.felixclements.ownwave.ui.downloads.PageNotLoaded
import io.github.felixclements.ownwave.ui.offline.LocalWhy
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.theme.Ow
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.delay

/** The most that the server gives at once. */
private const val PAGE = 200

/** The rows below the place of a page that fill a screen. */
private const val SCREEN = 30

internal fun cacheKey(tab: LibraryTab) = "library:$tab"

/**
 * A tab of songs: liked, all tracks (filterable), recently played or banned. Each loads more as it
 * scrolls, and a tap plays the list from there. Banned songs do not play.
 */
@Composable
internal fun songsTab(tab: LibraryTab, openFilter: String, place: PagePlace): TabContent {
    val app = LocalAppData.current
    val player = LocalPlayer.current
    var filter by rememberSaveable { mutableStateOf(openFilter) }
    var query by rememberSaveable { mutableStateOf(openFilter) }
    LaunchedEffect(filter) {
        delay(250)
        query = filter.trim()
    }
    val scope = rememberCoroutineScope()
    // The pages stay cached for this visit, so back finds the list as long as it was.
    val visit = rememberSaveable { UUID.randomUUID().toString() }
    val key = cacheKey(tab)
    val source = when (tab) {
        LibraryTab.Tracks -> Source.allTracks(query)
        LibraryTab.Liked -> Source.Liked
        LibraryTab.History -> Source.Recent
        else -> null
    }
    val songs = remember(source) {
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

    // Load the next page near the end of the list, like the web's sentinel.
    LaunchedEffect(place, songs) {
        // Android ended the app, or the phone was turned: first what was above the place it was left at.
        place.left?.let { songs.loadTo(it.reach + SCREEN) }
        snapshotFlow { place.grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index to place.grid.layoutInfo.totalItemsCount }
            .collect { (last, total) -> if (last != null && last >= total - 10) songs.loadMore() }
    }
    val why = LocalWhy.current.value
    LifecycleStartEffect(songs, why == null) {
        // Back online after a page was missing: that one, and what is there stays.
        if (why == null) if (songs.error != null) songs.retry() else songs.readAgain()
        onStopOrDispose {}
    }

    val downloads = LocalContext.current.container.downloads
    if (tab == LibraryTab.Liked) {
        LaunchedEffect(songs.page) { if (!songs.restoring && songs.page.songs.isNotEmpty()) downloads.sawFirst(app.session.owner, Source.Liked, songs.page.songs.map { it.id }) }
    }

    val above = buildList<Pair<String, @Composable () -> Unit>> {
        if (tab == LibraryTab.Tracks) {
            add(
                "filter" to {
                    SearchField(
                        filter,
                        { filter = it },
                        "Filter by title, artist or album",
                        Icons.Default.Search,
                        Modifier.padding(horizontal = PagePad).padding(bottom = 16.dp),
                        height = 40.dp,
                        shape = RoundedCornerShape(6.dp),
                    )
                },
            )
        }
        if (tab == LibraryTab.Liked && list.songs.isNotEmpty()) {
            add("play" to { ListButtons(list, "liked songs", Modifier.padding(horizontal = PagePad), primary = true) })
            add("download" to { DownloadSwitch(Source.Liked, Modifier.padding(horizontal = PagePad, vertical = 8.dp)) })
        }
    }
    if (list.songs.isEmpty() || songs.restoring) {
        val waits = songs.error == null && list.loaded.more
        return TabContent(above, ids = if (waits || songs.error != null) null else ({ emptyList() })) {
            if (songs.error != null) {
                if (tab == LibraryTab.Liked) PageNotLoaded(Source.Liked, "Could not load your liked songs", songs.error, songs::retry) else LoadFailed(songs.error, songs::retry)
            } else if (waits) Spinner() else NoSongs(tab, query)
        }
    }
    // One that was allowed again from its menu goes, as with the button.
    val shown = if (tab == LibraryTab.Banned) list.songs.filter { player.banned(it.id, true) } else list.songs
    return TabContent(
        above,
        ids = { shown.map { it.row } },
        items = {
            items(shown, key = { placeKey(it.row) }, span = { GridItemSpan(maxLineSpan) }) { song ->
                SongRow(song, rows, from = list.source) {
                    when (tab) {
                        LibraryTab.Tracks -> Text(Format.duration(song.durationMs?.let { it / 1000.0 }), fontSize = 13.sp, color = Ow.Muted)
                        LibraryTab.History -> Text(playedAt(song), fontSize = 13.sp, color = Ow.Muted)
                        else -> {
                            val action = if (tab == LibraryTab.Liked) "Unlike" else "Allow again"
                            OwButton(
                                action,
                                {
                                    if (tab == LibraryTab.Liked) player.unlike(song.id) else player.allow(song.id)
                                    songs.remove(song.row)
                                },
                                Modifier.semantics { contentDescription = "$action ${song.title}" },
                                variant = Variant.Ghost,
                                small = true,
                            )
                        }
                    }
                }
            }
        },
        below = { if (songs.error != null) LoadFailed("Could not load more songs", songs::retry) else if (list.loaded.more) Spinner() },
    )
}

/** When this row of recently played was played: the server's time is part of its row. */
private fun playedAt(song: Song): String =
    runCatching { Format.timeAgo(OffsetDateTime.parse(song.row.substringAfter(' '))) }.getOrDefault("")

@Composable
private fun NoSongs(tab: LibraryTab, query: String) = when (tab) {
    LibraryTab.Liked -> Empty("No liked songs yet", icon = Icons.Default.FavoriteBorder, body = "Tap the heart while a song plays.")
    LibraryTab.History -> Empty("Nothing played yet", icon = Icons.Default.History)
    LibraryTab.Banned -> Empty("Nothing banned", icon = Icons.Default.Block, body = "Songs you ban never play again on any station.")
    else -> Empty(
        if (query.isNotEmpty()) "No tracks match “$query”" else "Your library is empty",
        icon = Icons.Default.LibraryMusic,
        body = if (query.isEmpty()) "An admin scans the music folder from the Admin page." else null,
    )
}
