package io.github.felixclements.ownwave.ui.home

import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.felixclements.ownwave.api.models.DismissStationSuggestionRequest
import io.github.felixclements.ownwave.api.models.HomeItem
import io.github.felixclements.ownwave.api.models.HomeSection
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.api.models.StationRequest
import io.github.felixclements.ownwave.api.models.StationSuggestion
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.data.HomeFeed
import io.github.felixclements.ownwave.data.HomeSections
import io.github.felixclements.ownwave.data.HomeState
import io.github.felixclements.ownwave.data.apiBody
import io.github.felixclements.ownwave.data.apiCall
import io.github.felixclements.ownwave.data.firstStation
import io.github.felixclements.ownwave.data.sectionsOf
import io.github.felixclements.ownwave.downloads.startable
import io.github.felixclements.ownwave.ui.LibraryTab
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.ErrorText
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.LocalTopInset
import io.github.felixclements.ownwave.ui.common.MediaCard
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.OwIconButton
import io.github.felixclements.ownwave.ui.common.PagePad
import io.github.felixclements.ownwave.ui.common.SectionHeader
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.common.cardGrid
import io.github.felixclements.ownwave.ui.common.rememberMutation
import io.github.felixclements.ownwave.ui.common.rememberQuery
import io.github.felixclements.ownwave.ui.offline.DownloadedHome
import io.github.felixclements.ownwave.ui.offline.LocalWhy
import io.github.felixclements.ownwave.ui.offline.rememberDownloads
import io.github.felixclements.ownwave.ui.offline.showsDownloads
import io.github.felixclements.ownwave.ui.rememberPageListState
import io.github.felixclements.ownwave.ui.stations.StationEditor
import io.github.felixclements.ownwave.ui.theme.Ow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How often the page looks whether the user has left it alone, see [HomeFeed.tick]. */
private const val LOOK_AGAIN_MS = 5_000L

/** The sign of a pull shows at least so long: Compose does not take back one that ends in the same moment. */
private const val PULL_MS = 400L

/** Sections with at most six cards. The sixth would be alone in a second row of five. */
private val UP_TO_SIX = setOf(HomeSections.STATIONS_TO_TRY, HomeSections.NEW_IN_LIBRARY)

/** apps/web/src/pages/Home.tsx: what the server puts on Home (ADR 0015), and suggestions for admins. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(session: Session, feed: HomeFeed) {
    val app = LocalAppData.current
    val state by feed.state.collectAsStateWithLifecycle()
    val why = LocalWhy.current.value
    val scope = rememberCoroutineScope()
    val listState = rememberPageListState()
    var creating by rememberSaveable { mutableStateOf(false) }
    var isPulling by remember { mutableStateOf(false) }
    val touches = visits(feed)
    LaunchedEffect(feed, why == null) { if (why == null) feed.back() }
    if (showsDownloads(state.shown != null, state.error != null)) return DownloadedHome(listState)

    fun refresh() {
        isPulling = true
        app.hurry()
        app.invalidate()
        scope.launch {
            val answer = feed.pull()
            delay(PULL_MS)
            answer.join()
            isPulling = false
        }
    }
    val shown = state.shown
    val sections = remember(shown) { shown?.let(::sectionsOf).orEmpty() }
    val start = remember(sections) { firstStation(sections) }
    val here = if (why != null) rememberDownloads(Unit) { it.shelf.startable() }.orEmpty() else null
    val suggestions = rememberQuery("suggestions", enabled = session.isAdmin) { apiBody { apis.admin.listStationSuggestions() } }
    val fontScale = LocalDensity.current.fontScale

    PullToRefreshBox(isRefreshing = isPulling, onRefresh = ::refresh, modifier = Modifier.fillMaxSize().then(touches)) {
        BoxWithConstraints {
            val cards = cardColumns(maxWidth)
            val tiles = tileColumns(maxWidth, fontScale)
            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                item(key = "top") { Greeting(state, ::refresh) }
                if (shown == null) {
                    item(key = "none") { if (state.error == null) Spinner() else NotLoaded(state, ::refresh) }
                } else {
                    val none = sections.isEmpty()
                    if (shown.newUser && start != null) item(key = "start") { StartHere(start, state.made[start.id], here) }
                    if (none) item(key = "nothing") { NoStations(session, nothing = true, shown.newUser, state.isAsking, ::refresh) { creating = true } }
                    sections.forEach { section(it, cards, tiles, state, here) }
                    if (start == null && !none) item(key = "no-stations") { NoStations(session, nothing = false, shown.newUser, state.isAsking, ::refresh) { creating = true } }
                }
                // After the rest has come: they are below it, and nothing pushes them down.
                val suggested = suggestions.data?.suggestions.orEmpty()
                if ((shown != null || state.error != null) && suggested.isNotEmpty()) suggestions(suggested, cards)
                item(key = "end") { Spacer(Modifier.height(40.dp)) }
            }
        }
    }
    if (creating) StationEditor(onDismiss = { creating = false })
}

/** Tells the [feed] when somebody comes to the page, and what tells it that they are at something there. */
@Composable
private fun visits(feed: HomeFeed): Modifier {
    // Kept while a page is open over this one, and gone with the tab.
    var isKnown by rememberSaveable { mutableStateOf(false) }
    var wasLeft by remember { mutableStateOf(false) }
    var hasFocus by remember { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val reader = LocalContext.current.getSystemService(AccessibilityManager::class.java)
    LifecycleStartEffect(feed) {
        feed.isExploring = reader.isTouchExplorationEnabled
        // Whoever comes back to the app has nothing in mind yet.
        feed.open(isNew = !isKnown || wasLeft)
        isKnown = true
        onStopOrDispose {
            wasLeft = true
            feed.close()
        }
    }
    LaunchedEffect(feed) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                feed.isExploring = reader.isTouchExplorationEnabled || hasFocus
                feed.tick()
                delay(LOOK_AGAIN_MS)
            }
        }
    }
    return Modifier
        .onFocusChanged { hasFocus = it.hasFocus }
        .pointerInput(feed) {
            awaitPointerEventScope {
                while (true) {
                    awaitPointerEvent(PointerEventPass.Initial)
                    feed.touched()
                }
            }
        }
}

@Composable
private fun Greeting(state: HomeState, refresh: () -> Unit) {
    val isStale = state.shown != null && state.error != null
    Column(
        Modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Ow.HomeWash.copy(alpha = 0.8f), Color.Transparent)))
            .padding(top = LocalTopInset.current + 16.dp, start = PagePad, end = PagePad, bottom = 20.dp),
    ) {
        Text(
            Format.greeting(),
            style = MaterialTheme.typography.headlineLarge,
            // Nobody can pull with a screen reader.
            modifier = Modifier.semantics {
                heading()
                customActions = listOf(CustomAccessibilityAction("Refresh") { refresh(); true })
            },
        )
        if (isStale) {
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Not up to date", fontSize = 13.sp, color = Ow.Muted)
                OwButton("Try again", refresh, small = true, loading = state.isAsking)
            }
        }
    }
}

@Composable
private fun NotLoaded(state: HomeState, refresh: () -> Unit) = Panel("Could not load Home", { ErrorText(state.error) }) {
    OwButton("Try again", refresh, loading = state.isAsking)
}

private fun LazyListScope.section(section: HomeSection, cards: Int, tiles: Int, state: HomeState, here: Set<String>?) {
    val type = section.type
    fun key(item: HomeItem) = "$type ${item.type} ${item.id}"
    item(key = "$type-h") {
        SectionHeader(section.title, Modifier.padding(horizontal = PagePad)) {
            when (type) {
                HomeSections.YOUR_STATIONS -> ShowAll("stations", Route.Stations)
                HomeSections.GENRE_STATIONS -> ShowAll("genre stations", Route.GenreStations)
            }
        }
    }
    if (type == HomeSections.JUMP_BACK_IN) {
        items(section.items.chunked(tiles), key = { row -> row.joinToString("|", transform = ::key) }) { row ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(start = PagePad, end = PagePad, bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { HomeTile(it, state.made[it.id], here, Modifier.weight(1f).fillMaxHeight()) }
                repeat(tiles - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    } else {
        val shown = if (type in UP_TO_SIX && cards == 5) section.items.take(5) else section.items
        cardGrid(shown, key = ::key, columns = cards) { HomeCard(it, state.made[it.id], here) }
    }
    item(key = "$type-end") { Spacer(Modifier.height(28.dp)) }
}

@Composable
private fun ShowAll(what: String, route: Route) {
    val nav = LocalNavigator.current
    Text(
        "Show all",
        fontSize = 13.sp,
        fontWeight = FontWeight.Bold,
        color = Ow.Muted,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .clickable(role = Role.Button) { nav.push(route) }
            .semantics { contentDescription = "Show all $what" }
            .padding(8.dp),
    )
}

// --- When there is little ------------------------------------------------------------------------

/** A way on when there is nothing to play yet, or no station. It says only what is true in each of these cases. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Panel(title: String, text: @Composable () -> Unit, actions: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(start = PagePad, end = PagePad, bottom = 28.dp).clip(RoundedCornerShape(8.dp)).background(Ow.Card).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
        text()
        FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
    }
}

@Composable
private fun PanelText(text: String) = Text(text, fontSize = 14.sp, color = Ow.Muted)

/** For a new user: a station to play, and songs to like. */
@Composable
private fun StartHere(item: HomeItem, made: Station?, here: Set<String>?) {
    val nav = LocalNavigator.current
    val card = homeCard(item, made, here)
    val isGenre = item.station?.kind == Station.Kind.GENRE
    Panel("Start with a station", {
        PanelText(
            "Play ${if (isGenre) "a genre station" else "one of the stations below"}, or like songs with the heart. " +
                "What you hear and like shapes this page: with time it has daily mixes and stations to try.",
        )
    }) {
        OwButton(card.playLabel, card.onPlay ?: {}, variant = Variant.Primary, enabled = card.onPlay != null, icon = if (card.playing) Icons.Default.Pause else Icons.Default.PlayArrow)
        OwButton("Find songs to like", { nav.push(Route.LibraryList(LibraryTab.Tracks)) })
    }
}

/** For whoever has no station here. The server can have left some out, so it does not say that there are none. */
@Composable
private fun NoStations(session: Session, nothing: Boolean, isNew: Boolean, isAsking: Boolean, refresh: () -> Unit, create: () -> Unit) {
    val nav = LocalNavigator.current
    val isGone = nothing && !isNew
    val scans = session.isAdmin && nothing && isNew
    Panel(if (isGone) "Nothing to show right now" else "No stations to show", {
        if (isGone) {
            PanelText("What you played last, your stations and new music show up here.")
        } else {
            PanelText("A genre gets a station once enough songs of the library have it. You can also start one from an artist or a song, and play and like any song of the library.")
            if (nothing) PanelText(if (scans) "If your music is not in the library yet, scan it first." else "If the library is still empty: an admin adds the music.")
        }
    }) {
        if (scans) OwButton("Scan your music", { nav.tab(Route.Admin) })
        OwButton("Look through the library", { nav.push(Route.LibraryList(LibraryTab.Tracks)) })
        OwButton("Create a station", create)
        if (isGone) OwButton("Try again", refresh, loading = isAsking)
    }
}

// --- For admins ----------------------------------------------------------------------------------

/** Stations of Spotify playlists that nobody made yet. */
private fun LazyListScope.suggestions(list: List<StationSuggestion>, columns: Int) {
    item(key = "sugg-h") {
        SectionHeader("Suggested stations", Modifier.padding(horizontal = PagePad)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.AutoAwesome, null, tint = Ow.Muted, modifier = Modifier.size(16.dp))
                Text(" One per playlist", fontSize = 13.sp, color = Ow.Muted)
            }
        }
    }
    cardGrid(list.take(12), key = { "s-${it.playlistIds.joinToString(",")}" }, columns = columns) { SuggestionCard(it) }
}

@Composable
private fun SuggestionCard(s: StationSuggestion) {
    val app = LocalAppData.current
    val nav = LocalNavigator.current
    val save = rememberMutation()
    val dismiss = rememberMutation()
    MediaCard(
        art = s.playlistIds.firstOrNull()?.let(app::playlistCover),
        name = s.name,
        subtitle = "Playlist · ${Format.plural(s.trackCount, "track")}",
        onClick = {},
        overlay = {
            OwIconButton(
                Icons.Default.Close,
                "Dismiss ${s.name}",
                { dismiss.run { apiCall { apis.admin.dismissStationSuggestion(DismissStationSuggestionRequest(playlistIds = s.playlistIds)) } } },
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
                size = 32.dp,
                iconSize = 16.dp,
                tint = Ow.Ink,
                background = Color.Black.copy(alpha = 0.6f),
            )
        },
        footer = {
            Box {
                OwButton(
                    "Create station",
                    {
                        save.run<Station?>(onSuccess = { st -> st?.let { nav.push(Route.Station(it.id)) } }) {
                            apiCall { apis.stations.createStation(StationRequest(name = s.name, playlistIds = s.playlistIds, genres = emptyList())) }.onSuccess { it?.let(::stationSaved) }
                        }
                    },
                    variant = Variant.Primary,
                    small = true,
                    loading = save.pending,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            ErrorText(save.error ?: dismiss.error)
        },
    )
}
