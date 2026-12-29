package io.github.felixclements.ownwave.ui.stations

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.api.models.StationRequest
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.data.StationPreviews
import io.github.felixclements.ownwave.data.apiBody
import io.github.felixclements.ownwave.data.apiCall
import io.github.felixclements.ownwave.data.toSong
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.Art
import io.github.felixclements.ownwave.ui.common.ArtistLinks
import io.github.felixclements.ownwave.ui.common.Colors
import io.github.felixclements.ownwave.ui.common.ConfirmDialog
import io.github.felixclements.ownwave.ui.common.Empty
import io.github.felixclements.ownwave.ui.common.ErrorText
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.HeroHeader
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.LocalTopInset
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.OwIconButton
import io.github.felixclements.ownwave.ui.common.PagePad
import io.github.felixclements.ownwave.ui.common.PageTitle
import io.github.felixclements.ownwave.ui.common.PlayButton
import io.github.felixclements.ownwave.ui.common.SimilarIcon
import io.github.felixclements.ownwave.ui.common.SongMenu
import io.github.felixclements.ownwave.ui.common.SongMenuTarget
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.common.TabItem
import io.github.felixclements.ownwave.ui.common.Tabs
import io.github.felixclements.ownwave.ui.common.TopSpacer
import io.github.felixclements.ownwave.ui.common.TrackListRow
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.common.aspectSquare
import io.github.felixclements.ownwave.ui.common.cardGrid
import io.github.felixclements.ownwave.ui.common.onHold
import io.github.felixclements.ownwave.ui.common.rememberArtColor
import io.github.felixclements.ownwave.ui.common.rememberArtist
import io.github.felixclements.ownwave.ui.common.rememberMutation
import io.github.felixclements.ownwave.ui.common.rememberPlaylists
import io.github.felixclements.ownwave.ui.common.rememberQuery
import io.github.felixclements.ownwave.ui.common.rememberSongMenu
import io.github.felixclements.ownwave.ui.common.rememberStationGenreLabel
import io.github.felixclements.ownwave.ui.common.rememberStations
import io.github.felixclements.ownwave.ui.common.toColor
import io.github.felixclements.ownwave.ui.downloads.DownloadSwitch
import io.github.felixclements.ownwave.ui.downloads.PageNotLoaded
import io.github.felixclements.ownwave.ui.offline.DownloadedPage
import io.github.felixclements.ownwave.ui.offline.LocalWhy
import io.github.felixclements.ownwave.ui.offline.NeedsServer
import io.github.felixclements.ownwave.ui.offline.NothingHere
import io.github.felixclements.ownwave.ui.offline.listsHere
import io.github.felixclements.ownwave.ui.offline.rememberListsHere
import io.github.felixclements.ownwave.ui.offline.showsDownloads
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.rememberPageListState
import io.github.felixclements.ownwave.ui.theme.Ow
import java.util.UUID

/** The station page lists this many of the queue, not the whole pool. */
private const val PREVIEW_TRACKS = 100

private enum class Filter { All, Genre, Style, Shared, Mine }

private fun Filter.matches(s: Station) = when (this) {
    Filter.All -> true
    Filter.Genre -> s.kind == Station.Kind.GENRE && s.parentGenre.isNullOrEmpty()
    Filter.Style -> !s.parentGenre.isNullOrEmpty()
    Filter.Shared -> s.shared && s.kind != Station.Kind.GENRE
    Filter.Mine -> !s.shared
}

/** apps/web/src/pages/Stations.tsx */
@Composable
fun StationsScreen(genresOnly: Boolean = false) {
    val stations = rememberStations()
    var filter by rememberSaveable { mutableStateOf(if (genresOnly) Filter.Genre else Filter.All) }
    var creating by rememberSaveable { mutableStateOf(false) }
    val all = stations.data.orEmpty()
    val list = all.filter(filter::matches)
    val listState = rememberPageListState()
    val isOffline = showsDownloads(stations)
    val here = rememberListsHere { it.isStation }
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        item(key = "top") {
            Column(Modifier.padding(horizontal = PagePad)) {
                TopSpacer()
                PageTitle("Stations", Modifier.padding(top = 8.dp)) {
                    OwButton("New station", { creating = true }, variant = Variant.Primary, icon = Icons.Default.Add)
                }
                if (!isOffline) Tabs(
                    listOf(
                        TabItem(Filter.All, "All", all.size),
                        TabItem(Filter.Genre, "Genres", all.count(Filter.Genre::matches)),
                        TabItem(Filter.Style, "Styles", all.count(Filter.Style::matches)),
                        TabItem(Filter.Shared, "Shared", all.count(Filter.Shared::matches)),
                        TabItem(Filter.Mine, "Yours", all.count(Filter.Mine::matches)),
                    ),
                    filter,
                    { filter = it },
                    Modifier.padding(vertical = 16.dp),
                )
            }
        }
        when {
            isOffline && here?.isEmpty() == true -> item(key = "empty") { NothingHere() }
            isOffline && here != null -> listsHere(here)
            stations.loading || isOffline -> item(key = "spin") { Spinner() }
            stations.data == null -> item(key = "err") { ErrorText(stations.error, Modifier.padding(PagePad)) }
            list.isEmpty() -> item(key = "empty") {
                Empty(
                    "Nothing here yet",
                    icon = Icons.Default.Radio,
                    body = "A station plays the songs of one or more playlists that are in your library, optionally only some genres, or the songs of an artist. “Start station” in the menu of a song makes one of songs that sound like it, and on the page of a playlist you made one of its songs and similar ones. Each genre and style gets its own station once enough of your library's songs are in it.",
                )
            }
            else -> cardGrid(list, key = { it.id }) { StationCard(it) }
        }
        item(key = "end") { Spacer(Modifier.height(32.dp)) }
    }
    if (creating) StationEditor(onDismiss = { creating = false })
}

/**
 * apps/web/src/pages/Genre.tsx: a genre's page, from the browse tree: its
 * stations, then the stations of its styles (House, then Deep House, Tech House).
 */
@Composable
fun GenreScreen(id: String) {
    val node = rememberQuery("browse:genre:$id") { apiBody { apis.stations.browse("genre:$id") } }
    val stations = rememberStations().data.orEmpty()
    LazyColumn(state = rememberPageListState(), modifier = Modifier.fillMaxSize()) {
        val n = node.data
        when {
            node.loading -> item(key = "spin") {
                TopSpacer()
                Spinner()
            }
            n == null -> item(key = "missing") {
                TopSpacer()
                if (LocalWhy.current.value != null) NeedsServer(retry = node.refresh) else Empty("Genre not found", body = node.error)
            }
            else -> {
                // The browse node keeps the order: the genre's stations first, then its styles'.
                val byId = stations.associateBy { it.id }
                val list = n.items.mapNotNull { item -> item.stationId?.let { byId[it] } }
                // A custom station is on the page of a genre most of its songs have.
                fun fromPlaylist(s: Station) = id !in s.genres && id in s.mainGenres
                val (own, styles) = list.partition { id in it.genres || fromPlaylist(it) }
                item(key = "head") {
                    val c = Colors.nameColor(n.title).toColor()
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(c, Color.Transparent)))
                            .padding(top = LocalTopInset.current + 48.dp, bottom = 32.dp, start = PagePad, end = PagePad),
                    ) {
                        Text("Genre", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(n.title, fontSize = 48.sp, lineHeight = 52.sp, fontWeight = FontWeight.Black, letterSpacing = (-1.2).sp)
                    }
                }
                if (list.isEmpty()) {
                    item(key = "empty") { Empty("No ${n.title} stations") }
                } else {
                    if (own.isNotEmpty()) cardGrid(own, key = { it.id }) { StationCard(it, if (fromPlaylist(it)) "From a playlist" else null) }
                    if (styles.isNotEmpty()) {
                        item(key = "styles") {
                            Text(
                                "Styles",
                                fontSize = 24.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(start = PagePad, end = PagePad, top = if (own.isEmpty()) 0.dp else 24.dp, bottom = 8.dp),
                            )
                        }
                        cardGrid(styles, key = { it.id }) { StationCard(it) }
                    }
                }
            }
        }
        item(key = "end") { Spacer(Modifier.height(32.dp)) }
    }
}

/** Why an artist station plays nothing: the artist's songs are gone, or the user took them all off. */
@Composable
private fun EmptyArtistStation(artist: CreditedArtist) {
    val page = rememberArtist(artist.id)
    when {
        page.loading -> Spinner()
        (page.data?.songCount ?: 0) > 0 -> Empty("No tracks left", body = "You hid or banned every song of this station.")
        else -> Empty("No tracks right now", body = "${artist.name} has no songs in the library right now. The station plays again when they are back.")
    }
}

/** apps/web/src/pages/Station.tsx: hero, play and edit, the queue (or what plays next), hidden tracks. */
@Composable
fun StationScreen(id: String, session: Session) {
    val app = LocalAppData.current
    val nav = LocalNavigator.current
    val player = LocalPlayer.current
    val uuid = remember(id) { runCatching { UUID.fromString(id) }.getOrNull() }
    val station = rememberQuery("station:$id", enabled = uuid != null) { apiBody { apis.stations.getStation(uuid!!) } }
    val active = player.isActive(id)
    val preview = rememberQuery("queue:$id", enabled = uuid != null && !active) { apiBody { apis.stations.getQueue(uuid!!) }.map { it.queue } }
    val hidden = rememberQuery("hidden:$id", enabled = uuid != null) { apiBody { apis.stations.listHiddenTracks(uuid!!) }.map { it.tracks } }
    // Without those the user has just taken off, also when the server cannot be asked again.
    val coming = preview.data?.filterNot { player.banned(it.id, false) || player.hidden(id, it.id, false) }
    // Play starts the list shown here, not a fresh shuffle.
    LaunchedEffect(id, coming, active) {
        if (!active && coming != null) StationPreviews.put(session.server, id, coming)
    }
    DisposableEffect(id) { onDispose { StationPreviews.remove(session.server, id) } }
    val playlists = rememberPlaylists().data.orEmpty()
    val genreLabel = rememberStationGenreLabel()
    val color = rememberArtColor(station.data?.let(app::stationCover) ?: app.stationCover(id), station.data?.name ?: id)
    val save = rememberMutation()
    val del = rememberMutation()
    var editing by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    var showHidden by rememberSaveable { mutableStateOf(false) }

    val listState = rememberPageListState()
    val s = station.data
    if (showsDownloads(station)) return DownloadedPage(Source.station(id), listState, station.refresh)
    // One that was deleted can still be here from an earlier visit.
    if (s == null || station.errorCode == 404) {
        Column(Modifier.fillMaxSize()) {
            TopSpacer()
            when {
                station.loading -> Spinner()
                uuid == null || station.errorCode == 404 -> Empty("Station not found", body = "It may have been deleted or hidden.")
                else -> PageNotLoaded(Source.station(id), "Could not load this station", station.error, station.refresh)
            }
        }
        return
    }
    val genreStation = s.kind == Station.Kind.GENRE
    /** It plays one thing, and similar songs if the user wants them. */
    val ofOne = s.artist != null || s.personalPlaylist != null
    val isDaily = s.madeForYou != null
    val canChange = canChange(s, session.isAdmin)
    val hasOrder = hasOrder(s)
    val names = if (s.allPlaylists) emptyList() else s.playlistIds.mapNotNull { pid -> playlists.find { it.id == pid } }
    // Each with what it plays from: the user can have queued songs from elsewhere.
    val from = Source.station(s.id).copy(name = s.name)
    val tracks: List<Pair<Song, Source>> = if (active) {
        (listOfNotNull(player.state.current) + player.state.queued + player.state.upNext).mapNotNull { t -> t.toSong()?.let { it to (t.from ?: from) } }
    } else {
        coming.orEmpty().map { it.toSong() to from }
    }
    val queued = if (active) player.state.queued.size + (if (player.state.isQueued) 1 else 0) else 0
    val shown = minOf(tracks.size - queued, PREVIEW_TRACKS)
    // A small station's list can hold the playing track again further down.
    val playingAt = tracks.indexOfFirst { it.first.id == player.state.current?.trackId }
    val hiddenList = hidden.data.orEmpty().filter { player.hidden(id, it.trackId, true) }
    fun change(body: StationRequest) =
        save.run<Station?> { apiCall { apis.stations.updateStation(UUID.fromString(s.id), body) }.onSuccess { it?.let(::stationSaved) } }

    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        item(key = "hero") {
            HeroHeader(
                color = color,
                art = { Art(app.stationCover(s), s.name, Modifier.fillMaxWidth().aspectSquare()) },
                kind = stationKind(s),
                title = s.name,
                meta = {
                    val text = buildAnnotatedString {
                        if (!ofOne && s.song == null) {
                            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(if (isDaily) "New every day" else genreLabel(s)) }
                            append("  •  ")
                        }
                        append(Format.plural(s.trackCount, "track"))
                        if (s.allPlaylists || genreStation) {
                            append("  •  ")
                            append(if (genreStation) "from your whole library" else "from every playlist")
                        }
                        if (s.artist != null) {
                            append("  •  ${Format.number(s.artistTrackCount ?: 0)} by the artist")
                            if (s.similarSongs == true) append(", ${Format.number(s.similarTrackCount ?: 0)} similar")
                        }
                        if (s.personalPlaylist != null) append("  •  ${fromPlaylist(s)}")
                    }
                    // The genre's page lists its style stations; a style opens its genre's.
                    val genrePage = if (genreStation) s.parentGenre?.takeIf { it.isNotEmpty() } ?: s.genres.firstOrNull() else null
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        s.artist?.let { ArtistLinks(listOf(it), it.name, fontSize = 14.sp, color = Ow.Ink, fontWeight = FontWeight.SemiBold, underline = true, linkPadding = PaddingValues(bottom = 4.dp)) }
                        s.song?.let { StartSong(it) }
                        s.personalPlaylist?.let { StartPlaylist(it) }
                        Text(
                            text,
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center,
                            modifier = if (genrePage != null) Modifier.clickable { nav.push(Route.Genre(genrePage)) } else Modifier,
                        )
                        if (names.isNotEmpty()) {
                            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("from ", fontSize = 14.sp)
                                names.forEachIndexed { i, p ->
                                    if (i > 0) Text(", ", fontSize = 14.sp)
                                    Text(
                                        p.name,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.clickable { nav.push(Route.Playlist(p.id)) },
                                    )
                                }
                            }
                        }
                    }
                },
                actions = {
                    PlayButton(
                        playing = active && player.state.isPlaying,
                        label = if (active && player.state.isPlaying) "Pause" else "Play ${s.name}",
                        onClick = { player.playOrToggle(s.id, s.name) },
                    )
                    // A song station starts with its song, and then those most like it.
                    if (!active && !hasOrder) OwIconButton(Icons.Default.Refresh, "Shuffle the preview", preview.refresh)
                    if (canChange && ofOne) {
                        val similar = s.similarSongs == true
                        OwButton(
                            "Similar songs",
                            { change(StationRequest(similarSongs = !similar)) },
                            Modifier.semantics { stateDescription = if (similar) "On" else "Off" },
                            variant = if (similar) Variant.Primary else Variant.Ghost,
                            small = true,
                            loading = save.pending,
                            icon = SimilarIcon,
                        )
                    } else if (canChange && !genreStation && s.song == null) {
                        OwButton(
                            if (s.enhance) "Enhanced" else "Enhance",
                            { change(StationRequest(enhance = !s.enhance)) },
                            variant = if (s.enhance) Variant.Primary else Variant.Ghost,
                            small = true,
                            loading = save.pending,
                            icon = Icons.Default.AutoAwesome,
                        )
                    }
                    if (canChange) {
                        OwIconButton(Icons.Default.Edit, if (genreStation || s.song != null) "Rename station" else "Edit station", { editing = true })
                        // Genre stations are hidden in Admin, not deleted.
                        if (!genreStation) OwIconButton(Icons.Default.Delete, "Delete station", { deleting = true })
                    }
                },
            )
        }
        item(key = "head") {
            Column(Modifier.padding(horizontal = PagePad)) {
                ErrorText(del.error ?: save.error)
                s.song?.let { SongStationNotes(it, s.trackCount) }
                DownloadSwitch(from, Modifier.padding(vertical = 8.dp))
                Text(
                    buildAnnotatedString {
                        append(if (active) "Now playing and up next" else "Coming up when you press play" + if (hasOrder) "" else " (shuffled each time)")
                        if (shown in 1 until s.trackCount) {
                            withStyle(SpanStyle(fontWeight = FontWeight.Normal)) { append(" · showing $shown of ${Format.plural(s.trackCount, "track")}") }
                        }
                    },
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Ow.Muted,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
        }
        if (preview.loading && !active) {
            item(key = "spin") { Spinner() }
        } else if (tracks.isEmpty()) {
            item(key = "empty") {
                val artist = s.artist
                val song = s.song
                val playlist = s.personalPlaylist
                if (artist != null) {
                    EmptyArtistStation(artist)
                } else if (song != null) {
                    Empty("No tracks right now", body = noSongs(song))
                } else if (playlist != null) {
                    EmptyPlaylistStation(playlist)
                } else {
                    Empty(
                        "No tracks yet",
                        body = if (genreStation) {
                            "No song in your library has this main genre right now. Rescan, or check the genres in Admin."
                        } else {
                            "None of this station's playlist tracks are in your library with these genres. Rescan, or widen the genres."
                        },
                    )
                }
            }
        } else {
            itemsIndexed(tracks.take(PREVIEW_TRACKS), key = { i, (t) -> "${t.id}-$i" }) { i, (t, source) ->
                TrackListRow(t, source, i + 1, current = i == playingAt)
            }
        }
        if (hiddenList.isNotEmpty()) {
            item(key = "hidden-h") {
                Row(
                    Modifier
                        .padding(horizontal = PagePad)
                        .padding(top = 32.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .clickable { showHidden = !showHidden }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(if (showHidden) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, tint = Ow.Muted)
                    Text("Hidden on this station (${hiddenList.size})", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Ow.Muted)
                }
            }
            if (showHidden) {
                itemsIndexed(hiddenList, key = { _, t -> "h-${t.trackId}" }) { _, t ->
                    val menu = rememberSongMenu()
                    val target = SongMenuTarget(t.title, Song(t.trackId, t.title, t.artist, artists = t.artists.orEmpty()), from, hidden = true)
                    Row(
                        Modifier.fillMaxWidth().padding(start = PagePad, end = PagePad - 8.dp).padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f).onHold { menu.open = target }) {
                            Text(t.title, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            ArtistLinks(t.artists, t.artist)
                        }
                        OwButton(
                            "Bring back",
                            { player.bringBack(s.id, t.trackId) },
                            small = true,
                        )
                        SongMenu(target, state = menu)
                    }
                }
            }
        }
        item(key = "end") { Spacer(Modifier.height(32.dp)) }
    }
    if (editing) StationEditor(onDismiss = { editing = false }, station = s)
    if (deleting) {
        ConfirmDialog(
            text = deleteQuestion(s),
            confirm = "Delete",
            onConfirm = {
                deleting = false
                del.run<Unit?>(onSuccess = { nav.replace(Route.Stations) }) {
                    apiCall { apis.stations.deleteStation(UUID.fromString(s.id)) }.onSuccess { stationDeleted(s.id) }
                }
            },
            onDismiss = { deleting = false },
        )
    }
}
