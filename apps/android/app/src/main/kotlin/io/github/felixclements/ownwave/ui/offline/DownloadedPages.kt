package io.github.felixclements.ownwave.ui.offline

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.container
import io.github.felixclements.ownwave.downloads.DownloadList
import io.github.felixclements.ownwave.downloads.DownloadsState
import io.github.felixclements.ownwave.downloads.ListStatus
import io.github.felixclements.ownwave.downloads.dailyType
import io.github.felixclements.ownwave.downloads.known
import io.github.felixclements.ownwave.downloads.shown
import io.github.felixclements.ownwave.downloads.songsOf
import io.github.felixclements.ownwave.downloads.statusOf
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.Art
import io.github.felixclements.ownwave.ui.common.CardContent
import io.github.felixclements.ownwave.ui.common.Empty
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.HeroHeader
import io.github.felixclements.ownwave.ui.common.ListButtons
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.LocalTopInset
import io.github.felixclements.ownwave.ui.common.PagePad
import io.github.felixclements.ownwave.ui.common.PlayButton
import io.github.felixclements.ownwave.ui.common.PlayableCard
import io.github.felixclements.ownwave.ui.common.SectionHeader
import io.github.felixclements.ownwave.ui.common.SongRow
import io.github.felixclements.ownwave.ui.common.SongRows
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.common.aspectSquare
import io.github.felixclements.ownwave.ui.common.cardGrid
import io.github.felixclements.ownwave.ui.common.rememberArtColor
import io.github.felixclements.ownwave.ui.common.rememberMutation
import io.github.felixclements.ownwave.ui.common.rememberSongRows
import io.github.felixclements.ownwave.ui.downloads.DownloadSwitch
import io.github.felixclements.ownwave.ui.downloads.coverOf
import io.github.felixclements.ownwave.ui.downloads.kindOf
import io.github.felixclements.ownwave.ui.downloads.name
import io.github.felixclements.ownwave.ui.downloads.playOrToggle
import io.github.felixclements.ownwave.ui.downloads.played
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.player.playsOn
import io.github.felixclements.ownwave.ui.route
import io.github.felixclements.ownwave.ui.stations.PlaylistStationButton
import io.github.felixclements.ownwave.ui.theme.Ow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/** A list, with how much of it is here. */
internal data class OnPhone(val list: DownloadList, val status: ListStatus)

/** What a page shows of the downloads, made away from the main thread: a list can have thousands of songs. Null until they were read. */
@Composable
internal fun <T : Any> rememberDownloads(key: Any?, make: (DownloadsState) -> T): T? {
    val downloads = LocalContext.current.container.downloads
    fun of(state: DownloadsState) = if (state.owner == null) null else make(state)
    val shown by remember(key) { downloads.state.map(::of).distinctUntilChanged().flowOn(Dispatchers.Default) }.collectAsStateWithLifecycle(remember(key) { of(downloads.state.value) })
    return shown
}

/** The lists that are here and that [wanted] takes, the last first. */
@Composable
internal fun rememberListsHere(key: Any? = null, wanted: (Source) -> Boolean = { true }): List<OnPhone>? =
    rememberDownloads(key) { state -> state.shelf.shown.filter { wanted(it.source) }.map { OnPhone(it, state.shelf.statusOf(it)) } }

@Composable
private fun songsHere(status: ListStatus): String {
    val songs = LocalResources.current.getQuantityString(R.plurals.song_count, status.total, status.total)
    return if (status.isWhole) songs else stringResource(R.string.offline_songs_here, status.done, songs)
}

@Composable
internal fun DownloadedCard(here: OnPhone, used: () -> Unit = {}) = PlayableCard(downloadedCard(here), used = used)

@Composable
internal fun downloadedCard(here: OnPhone): CardContent {
    val player = LocalPlayer.current
    val downloads = LocalContext.current.container.downloads
    val source = here.list.source
    val name = here.list.name()
    val kind = kindOf(here.list)?.let { stringResource(it) }.orEmpty()
    val active = playsOn(source.played(), player.state)
    return CardContent(
        name = name,
        kind = kind,
        about = listOfNotNull(kind.takeIf { it.isNotEmpty() && source.type in KINDS }, songsHere(here.status)).joinToString(" · "),
        art = LocalAppData.current.coverOf(here.list),
        shape = RoundedCornerShape(6.dp),
        route = source.route() ?: Route.Downloads,
        active = active,
        playing = active && player.state.isPlaying,
        what = name,
        onPlay = { player.playOrToggle(here.list, downloads.state.value) }.takeIf { here.status.done > 0 },
    )
}

/** The kinds that have a short name. */
private val KINDS = setOf(Source.STATION, Source.RELEASE, Source.PLAYLIST, Source.PERSONAL_PLAYLIST)

internal fun LazyListScope.listsHere(lists: List<OnPhone>) = cardGrid(lists, key = { it.list.key }) { DownloadedCard(it) }

/** For a page of cards without anything to show. */
@Composable
internal fun NothingHere() = Empty(stringResource(R.string.offline_nothing), icon = Icons.Default.Download, body = stringResource(R.string.downloads_empty_hint))

/** Home without the server: what is on the phone, the stations first. */
@Composable
internal fun DownloadedHome(state: LazyListState) {
    val lists = rememberListsHere()
    LazyColumn(state = state, modifier = Modifier.fillMaxSize()) {
        item(key = "top") {
            Text(
                Format.greeting(),
                style = MaterialTheme.typography.headlineLarge,
                modifier = Modifier.padding(top = LocalTopInset.current + 16.dp, start = PagePad, end = PagePad, bottom = 24.dp),
            )
        }
        when {
            lists == null -> item(key = "spin") { Spinner() }
            lists.isEmpty() -> item(key = "empty") { NothingHere() }
            else -> {
                val (daily, lasting) = lists.partition { it.list.dailyType != null }
                val (stations, others) = lasting.partition { it.list.source.isStation }
                section("daily", R.string.auto_made_for_you, daily)
                section("stations", R.string.offline_stations, stations)
                section("lists", R.string.offline_lists, others)
            }
        }
        item(key = "end") { Spacer(Modifier.height(32.dp)) }
    }
}

private fun LazyListScope.section(key: String, title: Int, lists: List<OnPhone>) {
    if (lists.isEmpty()) return
    item(key = key) { SectionHeader(stringResource(title), Modifier.padding(horizontal = PagePad)) }
    listsHere(lists)
    item(key = "$key-end") { Spacer(Modifier.height(32.dp)) }
}

/** Songs that are on the phone, or of a list that is, as a page shows them. */
private data class SongsHere(val name: String, val songs: List<Song>, val status: ListStatus, val list: DownloadList? = null)

/** The songs as they are now. Without the list itself, those of a release or an artist that came with other lists. */
private fun DownloadsState.songsOf(source: Source): SongsHere? {
    val list = shelf.lists[DownloadList.keyOf(source)]
    if (list != null) return SongsHere(list.source.name, shelf.songsOf(list), shelf.statusOf(list), list)
    val songs = shelf.known(source) ?: return null
    val first = songs.first()
    val name = if (source.type == Source.ARTIST) first.artists.first { it.id == source.id }.name else first.album.orEmpty()
    return SongsHere(name, songs, ListStatus(songs.size, songs.size))
}

/**
 * The page of a station or a list without the server: all songs that the phone knows of it, also those
 * whose files are not here.
 */
@Composable
internal fun DownloadedPage(source: Source, state: LazyListState, retry: () -> Unit) {
    val here = rememberDownloads(source) { Found(it.songsOf(source)) }
    val songs = here?.songs
    if (songs == null) {
        Column(Modifier.fillMaxSize()) {
            Spacer(Modifier.height(LocalTopInset.current))
            if (here == null) Spinner() else NeedsServer(stringResource(if (source.type == Source.ARTIST) R.string.offline_no_artist_songs else R.string.offline_not_here), retry)
        }
        return
    }
    val player = LocalPlayer.current
    val app = LocalAppData.current
    val named = source.copy(name = songs.name.ifEmpty { stringResource(R.string.downloads_unnamed) })
    val list = remember(songs) { SongList.whole(named.played(), songs.songs) }
    val rows = rememberSongRows(list)
    val cover = songs.list?.let(app::coverOf) ?: app.coverOf(source)
    LazyColumn(state = state, modifier = Modifier.fillMaxSize()) {
        item(key = "hero") {
            HeroHeader(
                color = rememberArtColor(cover, named.name),
                art = { Art(cover, named.name, Modifier.fillMaxWidth().aspectSquare()) },
                kind = stringResource(songs.list?.let(::kindOf) ?: kindOf(source) ?: R.string.offline_artist),
                title = named.name,
                titleSize = if (named.name.length > LONG_TITLE) 24.sp else 36.sp,
                meta = { Text(songsHere(songs.status), fontSize = 14.sp, textAlign = TextAlign.Center) },
                actions = {
                    if (source.isStation) {
                        val id = source.id.orEmpty()
                        val plays = player.isPlaying(id)
                        PlayButton(plays, "${if (plays) "Pause" else "Play"} ${named.name}", { player.playOrToggle(id, named.name) })
                    } else {
                        ListButtons(list, named.name, primary = true)
                    }
                },
            )
        }
        item(key = "head") {
            Column(Modifier.padding(horizontal = PagePad)) {
                if (source.type == Source.PERSONAL_PLAYLIST) PlaylistStationButton(source.id.orEmpty(), named.name, station = null, rememberMutation())
                if (songs.list != null) DownloadSwitch(named, Modifier.padding(vertical = 8.dp))
            }
        }
        songRows(songs.songs, if (source.isStation) null else rows, named)
        item(key = "end") { Spacer(Modifier.height(32.dp)) }
    }
}

private data class Found(val songs: SongsHere?)

private const val LONG_TITLE = 24

private fun LazyListScope.songRows(songs: List<Song>, rows: SongRows?, from: Source) =
    itemsIndexed(songs, key = { _, song -> song.row }) { i, song ->
        SongRow(song, rows, index = i + 1, from = from) {
            Text(Format.duration(song.durationMs?.let { it / 1000.0 }), fontSize = 13.sp, color = Ow.Muted)
        }
    }
