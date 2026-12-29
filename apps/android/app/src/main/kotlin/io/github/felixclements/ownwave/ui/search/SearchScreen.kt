package io.github.felixclements.ownwave.ui.search

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.recalculateWindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.api.models.Artist
import io.github.felixclements.ownwave.api.models.PersonalPlaylistHit
import io.github.felixclements.ownwave.api.models.ReleaseHit
import io.github.felixclements.ownwave.container
import io.github.felixclements.ownwave.data.Found
import io.github.felixclements.ownwave.data.RecentSearches
import io.github.felixclements.ownwave.data.apiBody
import io.github.felixclements.ownwave.data.toSong
import io.github.felixclements.ownwave.data.topResult
import io.github.felixclements.ownwave.downloads.statusOf
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.CardContent
import io.github.felixclements.ownwave.ui.common.Colors
import io.github.felixclements.ownwave.ui.common.Empty
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.OwIconButton
import io.github.felixclements.ownwave.ui.common.PagePad
import io.github.felixclements.ownwave.ui.common.PlayableCard
import io.github.felixclements.ownwave.ui.common.SearchField
import io.github.felixclements.ownwave.ui.common.SectionHeader
import io.github.felixclements.ownwave.ui.common.SongRow
import io.github.felixclements.ownwave.ui.common.SongRows
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.common.TabItem
import io.github.felixclements.ownwave.ui.common.TabLine
import io.github.felixclements.ownwave.ui.common.TopSpacer
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.common.cardGrid
import io.github.felixclements.ownwave.ui.common.rememberQuery
import io.github.felixclements.ownwave.ui.common.rememberSongRows
import io.github.felixclements.ownwave.ui.common.toColor
import io.github.felixclements.ownwave.ui.offline.OnPhone
import io.github.felixclements.ownwave.ui.offline.downloadedCard
import io.github.felixclements.ownwave.ui.offline.showsDownloads
import io.github.felixclements.ownwave.ui.player.Announcement
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.playlists.LocalPersonalPlaylists
import io.github.felixclements.ownwave.ui.rememberPageListState
import io.github.felixclements.ownwave.ui.theme.Ow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How many of each kind show without a filter. */
private const val FEW = 6

/** Typing is over after this, and only then something is searched for. */
private const val TYPED_AFTER_MS = 250L

/** What was found is said once it has stayed the same this long. */
private const val SAID_AFTER_MS = 700L

private val FILTERS = listOf(TabItem<Kind?>(null, "All")) + Kind.entries.map { TabItem<Kind?>(it, it.label) }

/**
 * apps/web/src/pages/Search.tsx: recent searches and genres to browse, or everything that matches the
 * text: the best result, then stations, songs, the user's playlists, artists and releases, or one kind of them (ADR 0011).
 */
@Composable
fun SearchScreen(text: String = "") {
    val session = LocalAppData.current.session
    val focus = LocalFocusManager.current
    val app = LocalContext.current.container
    val recentTexts by remember { app.recentSearches.of(session.userId) }.collectAsState(emptyList())
    /** Changes them, also when the page closes meanwhile. */
    fun recent(change: suspend RecentSearches.(String) -> Unit) {
        app.appScope.launch { app.recentSearches.change(session.userId) }
    }

    var input by rememberSaveable(stateSaver = listSaver({ it.save() }, SearchInput::restore)) { mutableStateOf(SearchInput(text)) }
    var query by rememberSaveable { mutableStateOf(input.query) }
    LaunchedEffect(input.query) {
        if (input.query.isNotEmpty() && input.query != query) delay(TYPED_AFTER_MS)
        query = input.query
    }
    BackHandler(enabled = input.canGoBack) { input = input.back() }

    /** Searches for a whole text at once. */
    fun search(whole: SearchInput) {
        input = whole
        query = whole.query
        focus.clearFocus()
        recent { remember(it, whole.query) }
    }

    val searching = query.isNotEmpty() && input.query.isNotEmpty()
    // The requests for a text end when there is another one, and their answers belong to it alone.
    val stationSearch = rememberQuery("search-stations:$query", enabled = searching) { apiBody { apis.stations.searchStations(query) } }
    val librarySearch = rememberQuery("search-library:$query", enabled = searching) { apiBody { apis.library.search(query) } }
    // Without the server: what the downloads have. The last results stay until there are others, which is a moment.
    val offline = key(query) {
        showsDownloads(hasContent = stationSearch.data != null && librarySearch.data != null, failed = stationSearch.error != null || librarySearch.error != null)
    }
    val downloads by app.downloads.state.collectAsStateWithLifecycle()
    var here by remember { mutableStateOf<Found?>(null) }
    LaunchedEffect(query, searching && offline, downloads.shelf) { here = if (searching && offline) app.downloadSearch.find(query) else null }
    val fromStations = if (offline) Part.ofDownloads(waits = here == null) else Part.of(stationSearch, "stations")
    val fromLibrary = if (offline) Part.ofDownloads(waits = here == null) else Part.of(librarySearch, "songs, playlists, artists and releases")
    // The best of all, so it waits for both. A request that failed has nothing to add.
    val ready = !fromStations.waits && !fromLibrary.waits

    val list = rememberPageListState()
    // After the process was ended, the results come a moment later than the place the user was at.
    val place = remember { list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset }
    var placed by remember { mutableStateOf(place.first == 0) }
    LaunchedEffect(ready, searching) {
        if (placed || (searching && !ready)) return@LaunchedEffect
        placed = true
        list.scrollToItem(place.first, place.second)
    }
    // The keyboard goes once the user looks at the results.
    LaunchedEffect(list) {
        list.interactionSource.interactions.collect {
            if (it is DragInteraction.Start) {
                placed = true
                focus.clearFocus()
            }
        }
    }

    val found = if (offline) {
        here ?: Found(query)
    } else {
        Found(
            query,
            stationSearch.data?.query ?: query,
            stationSearch.data?.results.orEmpty().filter { it.stationId != null },
            librarySearch.data?.personalPlaylists.orEmpty(),
            librarySearch.data?.artists.orEmpty(),
            librarySearch.data?.releases.orEmpty(),
            librarySearch.data?.tracks.orEmpty(),
        )
    }
    val stations = found.stations
    val tracks = found.songs
    val playlists = found.playlists
    val artists = found.artists
    val releases = found.releases
    val counts = mapOf(Kind.Stations to stations.size, Kind.Songs to tracks.size, Kind.Playlists to playlists.size, Kind.Artists to artists.size, Kind.Releases to releases.size)
    var said by remember { mutableStateOf("") }
    val onlyDownloads = stringResource(R.string.search_downloads_only)
    val summary = when {
        !searching || !ready || found.text != query -> ""
        offline -> "${summaryOf(query, input.filter, counts)}. $onlyDownloads"
        else -> summaryOf(query, input.filter, counts)
    }
    LaunchedEffect(summary) {
        said = ""
        delay(SAID_AFTER_MS)
        said = summary
    }

    // Their covers need the version.
    val mine = LocalPersonalPlaylists.current
    LaunchedEffect(playlists) { if (!offline && playlists.any { found -> mine.all.value.orEmpty().none { it.id == found.id } }) mine.refresh() }

    val player = LocalPlayer.current
    val songs = remember(tracks) { tracks.map { it.toSong() } }
    // A song that was found plays by itself: the others only match the text.
    val rows = rememberSongRows(remember(songs, query) { SongList.whole(Source.search(query), songs) }, only = true)
    val top = if (!ready) {
        null
    } else {
        topResult(found.copy(banned = { player.banned(it.id, it.banned == true) }))
    }
    /** Of a downloaded list, which is not always the user's own. */
    val downloaded: @Composable (PersonalPlaylistHit) -> CardContent? = { hit ->
        downloads.shelf.lists[hit.id]?.let { downloadedCard(OnPhone(it, downloads.shelf.statusOf(it))) }
    }
    // A search counts once one of its results is used.
    val used = {
        val pressed = query
        focus.clearFocus()
        recent { remember(it, pressed) }
    }

    // The page ends above the mini player, so only what the keyboard covers of it is left out.
    Box(Modifier.fillMaxSize().recalculateWindowInsets().imePadding()) {
        LazyColumn(state = list, modifier = Modifier.fillMaxSize()) {
            item(key = "field") {
                Column(Modifier.padding(horizontal = PagePad)) {
                    TopSpacer()
                    SearchField(
                        input.text,
                        {
                            placed = true
                            input = input.type(it)
                        },
                        "Stations, songs, playlists, artists",
                        Icons.Default.Search,
                        Modifier.padding(top = 4.dp, bottom = if (searching) 4.dp else 24.dp),
                        onSearch = { search(input) },
                    )
                }
            }
            if (!searching) {
                recentSearches(
                    recentTexts,
                    onSearch = { search(input.type(it)) },
                    onForget = { text -> recent { forget(it, text) } },
                    onForgetAll = { recent { forgetAll(it) } },
                )
                item(key = "genres") { BrowseGenres() }
            } else {
                item(key = "filters") { TabLine(FILTERS, input.filter, { input = input.show(it) }, Modifier.padding(bottom = 8.dp)) }
                if (offline) {
                    item(key = "offline") { Text(onlyDownloads, fontSize = 14.sp, color = Ow.Muted, modifier = Modifier.padding(horizontal = PagePad).padding(bottom = 16.dp)) }
                }
                fun playlistCards(playlists: List<PersonalPlaylistHit>) = cardGrid(playlists, key = { "playlist-${it.id}" }) { hit ->
                    if (offline) downloaded(hit)?.let { PlayableCard(it, used = used) } else PlaylistCard(hit, used)
                }
                when (val filter = input.filter) {
                    null -> if (ready && !fromStations.failed && !fromLibrary.failed && counts.values.all { it == 0 }) {
                        item(key = "none") { Empty("No results for “$query”", body = if (offline) null else "Try a genre, a playlist name or an artist.") }
                    } else {
                        // Without any answer its empty place would only push the errors under the keyboard.
                        if (!fromStations.failed || !fromLibrary.failed) {
                            item(key = "top") {
                                Column(Modifier.padding(horizontal = PagePad).padding(bottom = 32.dp)) {
                                    SectionHeader("Top result")
                                    if (ready) TopCard(top, rows, used, downloaded.takeIf { offline }) else TopPlace()
                                }
                            }
                        }
                        item(key = "stations") {
                            Column(Modifier.padding(bottom = 32.dp)) {
                                SectionHeader(Kind.Stations.label, Modifier.padding(horizontal = PagePad))
                                if (stations.isNotEmpty()) StationTiles(stations.take(FEW), used) else NoStationTiles(fromStations)
                            }
                        }
                        header(Kind.Songs)
                        if (songs.isNotEmpty()) {
                            songRows(songs.take(FEW), rows, used)
                        } else if (fromLibrary.waits) {
                            songPlaces()
                        } else {
                            item(key = "no-songs") { Instead(fromLibrary) { NoMatch("songs") } }
                        }
                        gap("songs")
                        if (playlists.isNotEmpty()) {
                            header(Kind.Playlists)
                            playlistCards(playlists.take(FEW))
                            gap("playlists")
                        }
                        if (artists.isNotEmpty()) {
                            header(Kind.Artists)
                            artistCards(artists.take(FEW), used)
                            gap("artists")
                        }
                        if (releases.isNotEmpty()) {
                            header(Kind.Releases)
                            releaseCards(releases.take(FEW), used)
                        }
                    }
                    else -> {
                        header(filter)
                        val part = if (filter == Kind.Stations) fromStations else fromLibrary
                        when {
                            counts.getValue(filter) > 0 -> when (filter) {
                                Kind.Stations -> cardGrid(stations, key = { "station-${it.stationId}" }) { StationHitCard(it, used) }
                                Kind.Songs -> songRows(songs, rows, used)
                                Kind.Playlists -> playlistCards(playlists)
                                Kind.Artists -> artistCards(artists, used)
                                Kind.Releases -> releaseCards(releases, used)
                            }
                            part.waits && filter == Kind.Songs -> songPlaces()
                            part.waits -> cardGrid((1..FEW).toList(), key = { "card-place-$it" }) { CardPlace() }
                            else -> item(key = "none") {
                                Instead(part) { Empty(if (filter == Kind.Playlists) "No playlist of yours matches “$query”" else "No ${filter.label.lowercase()} match “$query”") }
                            }
                        }
                    }
                }
            }
            item(key = "end") { Spacer(Modifier.height(32.dp)) }
        }
        Announcement(said)
    }
}

private fun LazyListScope.header(kind: Kind) =
    item(key = "h-${kind.name}") { SectionHeader(kind.label, Modifier.padding(horizontal = PagePad)) }

private fun LazyListScope.gap(name: String) = item(key = "gap-$name") { Spacer(Modifier.height(32.dp)) }

private fun LazyListScope.songRows(songs: List<Song>, rows: SongRows, used: () -> Unit) =
    items(songs, key = { "song-${it.id}" }) { SongRow(it, rows, withRelease = true, kind = "song", onUse = used) }

private fun LazyListScope.songPlaces() = items(FEW, key = { "song-place-$it" }) { SongPlace() }

private fun LazyListScope.artistCards(artists: List<Artist>, used: () -> Unit) =
    cardGrid(artists, key = { "artist-${it.id}" }) { ArtistCard(it, used) }

private fun LazyListScope.releaseCards(releases: List<ReleaseHit>, used: () -> Unit) =
    cardGrid(releases, key = { "release-${it.id}" }) { ReleaseCard(it, used) }

/** What this user searched for on this device. */
private fun LazyListScope.recentSearches(texts: List<String>, onSearch: (String) -> Unit, onForget: (String) -> Unit, onForgetAll: () -> Unit) {
    if (texts.isEmpty()) return
    item(key = "recent") {
        SectionHeader("Recent searches", Modifier.padding(horizontal = PagePad)) {
            OwButton("Clear all", onForgetAll, Modifier.semantics { contentDescription = "Clear all recent searches" }, variant = Variant.Ghost, small = true)
        }
    }
    items(texts, key = { "recent-$it" }) { text ->
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(role = Role.Button, onClickLabel = "search again") { onSearch(text) }
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(Icons.Default.History, contentDescription = null, tint = Ow.Muted, modifier = Modifier.size(18.dp))
                Text(text, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OwIconButton(Icons.Default.Close, "Remove “$text” from recent searches", { onForget(text) }, size = 48.dp, iconSize = 16.dp)
        }
    }
    gap("recent")
}

@Composable
private fun BrowseGenres() {
    val nav = LocalNavigator.current
    val genres = rememberQuery("browse:genres") { apiBody { apis.stations.browse("genres") } }
    val items = genres.data?.items.orEmpty()
    when {
        showsDownloads(genres) -> Empty(stringResource(R.string.offline_genres), body = stringResource(R.string.offline_genres_hint))
        genres.loading -> Spinner()
        items.isEmpty() -> Empty("Nothing to browse yet", body = genres.error ?: "Genres appear here once stations use them.")
        else -> Column(Modifier.padding(horizontal = PagePad)) {
            SectionHeader("Browse genres")
            items.chunked(2).forEach { row ->
                Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    row.forEach { g ->
                        Box(
                            Modifier
                                .weight(1f)
                                .aspectRatio(16f / 10f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Colors.nameColor(g.title).toColor())
                                .clickable { nav.push(Route.Genre(g.id.removePrefix("genre:"))) }
                                .padding(16.dp),
                        ) {
                            Text(g.title, fontSize = 20.sp, lineHeight = 24.sp, fontWeight = FontWeight.Black)
                            g.subtitle?.let {
                                Text(
                                    it,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color.White.copy(alpha = 0.7f),
                                    modifier = Modifier.align(Alignment.BottomStart),
                                )
                            }
                        }
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}
