package io.github.felixclements.ownwave.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.github.felixclements.ownwave.api.models.FollowedArtist
import io.github.felixclements.ownwave.api.models.PersonalPlaylist
import io.github.felixclements.ownwave.api.models.SavedRelease
import io.github.felixclements.ownwave.container
import io.github.felixclements.ownwave.data.LibrarySort
import io.github.felixclements.ownwave.ui.LibraryTab
import io.github.felixclements.ownwave.ui.LocalKeyboard
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.Empty
import io.github.felixclements.ownwave.ui.common.FollowedArtistCard
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.OwIconButton
import io.github.felixclements.ownwave.ui.common.PagePad
import io.github.felixclements.ownwave.ui.common.PersonalPlaylistCard
import io.github.felixclements.ownwave.ui.common.SavedReleaseCard
import io.github.felixclements.ownwave.ui.common.SearchField
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.offline.LocalWhy
import io.github.felixclements.ownwave.ui.playlists.LocalPersonalPlaylists
import io.github.felixclements.ownwave.ui.playlists.NewPlaylistDialog
import io.github.felixclements.ownwave.ui.theme.Ow
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val PLAYLISTS = CardKind<PersonalPlaylist>("playlist", "your playlists", "Last used", { it.id }, { it.name })
private val RELEASES = CardKind<SavedRelease>("release", "your saved releases", "Recently added", { it.id }, { it.title }, { it.albumArtist })
private val ARTISTS = CardKind<FollowedArtist>("artist", "the artists you follow", "Recently added", { it.id }, { it.name })

/** The number of results is said once it has stayed the same this long. */
private const val SAID_AFTER_MS = 700L

@Composable
internal fun playlistsTab(place: PagePlace): TabContent {
    val nav = LocalNavigator.current
    val playlists = LocalPersonalPlaylists.current
    val all by playlists.all.collectAsStateWithLifecycle()
    var making by rememberSaveable { mutableStateOf(false) }
    if (making) {
        NewPlaylistDialog(
            onMade = {
                making = false
                nav.push(Route.PersonalPlaylist(it.id))
            },
            onClose = { making = false },
        )
    }
    return cardsTab(
        LibraryTab.Playlists, PLAYLISTS, all, playlists::refresh, place,
        above = {
            FlowRow(
                Modifier.padding(horizontal = PagePad).padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!all.isNullOrEmpty()) OwButton("New playlist", { making = true }, icon = Icons.Default.Add)
                OwButton("Playlists from Spotify", { nav.push(Route.Playlists) }, variant = Variant.Ghost)
            }
        },
        empty = {
            Empty("Make your first playlist", icon = Icons.AutoMirrored.Filled.PlaylistAdd, body = "For songs you want to hear together, in your own order. Only you see it.") {
                OwButton("New playlist", { making = true }, variant = Variant.Primary, icon = Icons.Default.Add)
            }
        },
    ) { PersonalPlaylistCard(it) }
}

@Composable
internal fun releasesTab(place: PagePlace): TabContent {
    val releases = LocalYourMusic.current.releases
    val all by releases.all.collectAsStateWithLifecycle(releases.now())
    return cardsTab(
        LibraryTab.Releases, RELEASES, all, releases::refresh, place,
        empty = { ToFind("No saved releases yet", "Press “Save” on the page of a release to keep it here. Only you see what you save.", "Find releases", Icons.Default.Album) },
    ) { SavedReleaseCard(it) }
}

@Composable
internal fun artistsTab(place: PagePlace): TabContent {
    val artists = LocalYourMusic.current.artists
    val all by artists.all.collectAsStateWithLifecycle(artists.now())
    return cardsTab(
        LibraryTab.Artists, ARTISTS, all, artists::refresh, place,
        empty = { ToFind("You follow no artists yet", "Press “Follow” on the page of an artist to keep them here. Only you see whom you follow.", "Find artists", Icons.Default.Person) },
    ) { FollowedArtistCard(it) }
}

@Composable
private fun ToFind(title: String, body: String, find: String, icon: ImageVector) {
    val nav = LocalNavigator.current
    Empty(title, icon = icon, body = body) { OwButton(find, { nav.tab(Route.Search) }, variant = Variant.Primary) }
}

/** A tab of cards: the whole list, to sort and to filter by text. [all] is null until it was read. */
@Composable
private fun <T> cardsTab(
    tab: LibraryTab,
    kind: CardKind<T>,
    all: List<T>?,
    read: () -> Deferred<Boolean>,
    place: PagePlace,
    above: (@Composable () -> Unit)? = null,
    /** How to fill it. */
    empty: @Composable () -> Unit,
    card: @Composable (T) -> Unit,
): TabContent {
    val app = LocalAppData.current
    val settings = LocalContext.current.container.settingsStore
    val scope = rememberCoroutineScope()
    val sort = settings.sorts.collectAsStateWithLifecycle().value?.of(tab)
    var text by rememberSaveable { mutableStateOf("") }
    val filter = text.trim()
    var failed by remember { mutableStateOf(false) }
    var again by remember { mutableIntStateOf(0) }
    // Another device can have changed it since. What was read before shows meanwhile.
    val why = LocalWhy.current.value
    LifecycleStartEffect(tab, again, why == null) {
        if (why != null) return@LifecycleStartEffect onStopOrDispose {}
        val reading = lifecycleScope.launch { failed = !read().await() }
        onStopOrDispose { reading.cancel() }
    }

    val cards = remember(all) { all?.let { cardsOf(app.cache, tab, it, kind) } }
    var shown by remember { mutableStateOf(if (sort != null) cards?.ready(sort, filter) else null) }
    LaunchedEffect(cards, sort, filter) {
        if (cards == null || sort == null) return@LaunchedEffect
        val now = cards.ready(sort, filter) ?: withContext(Dispatchers.Default) { cards.of(sort, filter) }
        // The user asked for others: the first of them, below the top bar.
        if (shown?.let { it.sort != sort || it.filter != filter } == true) place.goTo(CardPlace(emptyList(), index = 0, offset = -place.top))
        shown = now
    }
    var said by remember { mutableStateOf("") }
    LaunchedEffect(shown) {
        delay(SAID_AFTER_MS)
        said = shown?.let { kind.said(it.items.size, it.filter) }.orEmpty()
    }

    val focus = LocalFocusManager.current
    LaunchedEffect(place) { place.grid.interactionSource.interactions.collect { if (it is DragInteraction.Start) focus.clearFocus() } }
    val field = remember { FocusRequester() }
    val head = listOfNotNull(above?.let { "above" to it })
    val now = shown
    if (all == null || now == null) {
        return TabContent(head) {
            if (all == null && failed) Empty("Could not load ${kind.all}", action = { OwButton("Try again", { failed = false; again++ }) }) else Spinner()
        }
    }
    if (all.isEmpty()) return TabContent(head, ids = { emptyList() }, below = empty)
    return TabContent(
        head,
        ids = { now.items.map(kind.idOf) },
        items = { items(now.items, key = { placeKey(kind.idOf(it)) }) { card(it) } },
        below = {
            if (now.items.isEmpty()) {
                Empty("No ${kind.one} matches “${now.filter}”", action = {
                    OwButton("Clear filter", {
                        text = ""
                        field.requestFocus()
                    })
                })
            }
        },
        bar = {
            Row(
                Modifier.fillMaxWidth().windowInsetsPadding(LocalKeyboard.current).background(Ow.Panel).height(BAR).padding(start = PagePad, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SearchField(
                    text,
                    { text = it },
                    "Filter",
                    Icons.Default.Search,
                    Modifier.weight(1f).focusRequester(field),
                    height = 40.dp,
                    shape = RoundedCornerShape(6.dp),
                    label = "Filter ${kind.all}",
                    onSearch = { focus.clearFocus() },
                )
                SortMenu(kind, sort ?: LibrarySort.ADDED) { scope.launch { settings.setSort(tab, it) } }
            }
        },
        said = said,
    )
}

/** For this visit to the app, so back does not sort them again. */
@Suppress("UNCHECKED_CAST")
private fun <T> cardsOf(cache: MutableMap<String, Any>, tab: LibraryTab, all: List<T>, kind: CardKind<T>): Cards<T> {
    (cache[cacheKey(tab)] as? Cards<T>)?.let { if (it.all === all) return it }
    return Cards(all, kind).also { cache[cacheKey(tab)] = it }
}

@Composable
private fun SortMenu(kind: CardKind<*>, sort: LibrarySort, onSort: (LibrarySort) -> Unit) {
    val names = listOf(LibrarySort.ADDED to kind.newest, LibrarySort.NAME to "Name")
    var open by remember { mutableStateOf(false) }
    Box {
        OwIconButton(
            Icons.AutoMirrored.Filled.Sort,
            "Sort ${kind.all}",
            { open = true },
            Modifier.semantics { stateDescription = names.first { it.first == sort }.second },
            active = sort != LibrarySort.ADDED,
            size = 48.dp,
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = Ow.Raised) {
            names.forEach { (it, name) ->
                DropdownMenuItem(
                    text = { Text(name, fontSize = 14.sp) },
                    trailingIcon = { if (it == sort) Icon(Icons.Default.Check, contentDescription = null, tint = Ow.Accent) },
                    onClick = {
                        open = false
                        onSort(it)
                    },
                    modifier = Modifier.semantics { selected = it == sort },
                )
            }
        }
    }
}
