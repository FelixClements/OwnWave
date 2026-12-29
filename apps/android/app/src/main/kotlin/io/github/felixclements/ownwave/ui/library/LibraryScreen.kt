package io.github.felixclements.ownwave.ui.library

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.ui.LibraryTab
import io.github.felixclements.ownwave.ui.LocalKeyboard
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.LocalTopInset
import io.github.felixclements.ownwave.ui.common.OwIconButton
import io.github.felixclements.ownwave.ui.common.PageTitle
import io.github.felixclements.ownwave.ui.common.TabItem
import io.github.felixclements.ownwave.ui.common.TabLine
import io.github.felixclements.ownwave.ui.common.TopSpacer
import io.github.felixclements.ownwave.ui.offline.LocalWhy
import io.github.felixclements.ownwave.ui.offline.showsDownloads
import io.github.felixclements.ownwave.ui.player.Announcement
import io.github.felixclements.ownwave.ui.rememberPageGridState

/** What a tab shows below the title and the tabs. */
internal class TabContent(
    /** What stands above the rows or cards, by key. */
    val above: List<Pair<String, @Composable () -> Unit>> = emptyList(),
    /** The ids of all rows or cards, in order. Null while they, or enough of them, are still to come. */
    val ids: (() -> List<String>)? = null,
    /** The rows or cards, each with a [placeKey]. */
    val items: LazyGridScope.() -> Unit = {},
    /** Over the end of the page, as high as [BAR]. */
    val bar: (@Composable () -> Unit)? = null,
    /** For a screen reader. */
    val said: String = "",
    /** What stands below the rows or cards, or instead of them. */
    val below: @Composable () -> Unit,
)

internal val BAR = 56.dp

private val CARD_TABS = setOf(LibraryTab.Playlists, LibraryTab.Releases, LibraryTab.Artists)

private const val ROW = "row "

/** The key of a row or card, by which the page finds its place again. */
internal fun placeKey(id: String) = ROW + id

/** The place of the page: where it was left, until what was there is there again, and then where it is. */
internal class PagePlace(val grid: LazyGridState, left: CardPlace? = null) {
    var left: CardPlace? = left
        private set

    /** Where it was put, until the user scrolls. Another number of columns moves the cards of a row, and turning the phone back would not find the place. */
    private var put: CardPlace? = null
    private var above = 0

    /** How far down the top bar covers the page, and how far down the card that it was left at may be. */
    var top = 0
    var low = Int.MAX_VALUE

    fun goTo(place: CardPlace) {
        left = place
    }

    /** Another tab begins where this one is, with the tabs in sight. */
    fun forget() {
        left = null
        put = null
    }

    fun scrolled() {
        put = null
    }

    /** Before the page is laid out, so it never shows another place first. */
    fun settle(content: TabContent) {
        above = 1 + content.above.size
        val place = left ?: return
        val ids = content.ids ?: return
        grid.requestScrollToItem((above + place.indexIn(ids())).coerceAtLeast(0), place.offset.coerceAtLeast(-low))
        left = null
        put = place
    }

    /** That of the first card that is not under the top bar. */
    private fun now(): CardPlace {
        val first = grid.firstVisibleItemIndex - above
        val cards = grid.layoutInfo.visibleItemsInfo.filter { (it.key as? String)?.startsWith(ROW) == true }
        val card = cards.firstOrNull { it.offset.y + it.size.height / 2 > top }
        if (first < 0 || card == null) return CardPlace(emptyList(), first, grid.firstVisibleItemScrollOffset)
        return CardPlace(cards.filter { it.index >= card.index }.map { (it.key as String).removePrefix(ROW) }, card.index - above, -card.offset.y)
    }

    companion object {
        fun saver(grid: LazyGridState) = Saver<PagePlace, ArrayList<String>>(
            save = { ArrayList((it.left ?: it.put ?: it.now()).save()) },
            restore = { PagePlace(grid, CardPlace.restore(it)) },
        )
    }
}

/** An earlier version kept the tab itself instead of its name. */
private val TabSaver = Saver<LibraryTab, Any>(save = { it.name }, restore = { it as? LibraryTab ?: LibraryTab.of(it.toString()) })

/** Two cards beside each other, or as many as have the width that they have then on a phone. */
private object Cells : GridCells {
    override fun Density.calculateCrossAxisCellSizes(availableSize: Int, spacing: Int): List<Int> {
        val n = (availableSize / 180.dp.roundToPx()).coerceAtLeast(2)
        return List(n) { availableSize / n + if (it < availableSize % n) 1 else 0 }
    }

    override fun hashCode() = 1
    override fun equals(other: Any?) = other === this
}

/** The cards have 12 dp around them, and this much more at the edges of the page, to be in line with its title. */
private val EDGE = 4.dp

/** As wide as the page, over the [EDGE]. */
private fun Modifier.overEdge(edge: Dp) = layout { measurable, constraints ->
    val more = edge.roundToPx()
    val width = constraints.maxWidth + 2 * more
    val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
    layout(constraints.maxWidth, placeable.height) { placeable.place(-more, 0) }
}

/**
 * apps/web/src/pages/Library.tsx: the songs the user liked, their playlists, the releases they saved,
 * the artists they follow, all tracks, recently played and banned songs.
 */
@Composable
fun LibraryScreen(openTab: LibraryTab, openFilter: String = "") {
    val app = LocalAppData.current
    val nav = LocalNavigator.current
    var tab by rememberSaveable(stateSaver = TabSaver) { mutableStateOf(openTab) }
    val grid = rememberPageGridState()
    val place = rememberSaveable(saver = PagePlace.saver(grid)) { PagePlace(grid) }
    place.top = with(LocalDensity.current) { LocalTopInset.current.roundToPx() }
    place.low = LocalWindowInfo.current.containerSize.height / 3
    LaunchedEffect(place) { snapshotFlow { grid.isScrollInProgress }.collect { if (it) place.scrolled() } }
    val tabs = rememberScrollState()
    val why = LocalWhy.current.value
    val content = key(tab) {
        val had = remember { booleanArrayOf(false) }
        // Only the tab itself asks the server, so it is there again as soon as that can be done.
        if (showsDownloads(had[0] || why == null)) downloadedTab(tab, openFilter) else when (tab) {
            LibraryTab.Playlists -> playlistsTab(place)
            LibraryTab.Releases -> releasesTab(place)
            LibraryTab.Artists -> artistsTab(place)
            LibraryTab.Liked, LibraryTab.Tracks, LibraryTab.History, LibraryTab.Banned -> songsTab(tab, openFilter, place)
        }.also { if (it.ids != null) had[0] = true }
    }
    SideEffect { place.settle(content) }

    val bar = content.bar
    val edge = if (tab in CARD_TABS) EDGE else 0.dp
    val bottom = if (bar == null) WindowInsets(0) else LocalKeyboard.current.add(WindowInsets(bottom = BAR))
    fun LazyGridScope.wide(key: String, item: @Composable () -> Unit) =
        item(key, span = { GridItemSpan(maxLineSpan) }) { Box(Modifier.overEdge(edge)) { item() } }
    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(Cells, Modifier.fillMaxSize(), grid, contentPadding = bottom.add(WindowInsets(left = edge, right = edge)).asPaddingValues()) {
            wide("head") {
                Column {
                    TopSpacer()
                    PageTitle("Library", Modifier.padding(top = 8.dp)) {
                        OwIconButton(Icons.Default.Download, stringResource(R.string.downloads), { nav.push(Route.Downloads) }, size = 48.dp, iconSize = 24.dp)
                    }
                    TabLine(
                        LibraryTab.entries.map { TabItem(it, it.label) },
                        tab,
                        {
                            if (it != tab) {
                                // Songs may have been liked or played since. The tracks keep the length they had.
                                if (it != LibraryTab.Tracks) app.cache.remove(cacheKey(it))
                                place.forget()
                                tab = it
                            }
                        },
                        Modifier.padding(bottom = 8.dp),
                        tabs,
                    )
                }
            }
            content.above.forEach { (key, item) -> wide(key, item) }
            content.items(this)
            wide("below", content.below)
            wide("end") { Spacer(Modifier.height(32.dp)) }
        }
        bar?.let { Box(Modifier.align(Alignment.BottomCenter)) { it() } }
        Announcement(content.said)
    }
}
