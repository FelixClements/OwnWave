package io.github.felixclements.ownwave.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.felixclements.ownwave.playback.Source

/** The pages of the web app (apps/web/src/App.tsx routes). */
sealed interface Route {
    data object Home : Route
    data object Search : Route
    data object Library : Route
    data object Playlists : Route
    data object Admin : Route
    data object Stations : Route

    /** All stations, with those of the genres chosen. */
    data object GenreStations : Route
    data object Settings : Route
    data object Downloads : Route
    data class Station(val id: String) : Route
    data class Playlist(val id: String) : Route

    /** One of the user's own. */
    data class PersonalPlaylist(val id: String) : Route
    data class Genre(val id: String) : Route
    data class Artist(val id: String) : Route
    data class Release(val id: String) : Route

    /** A tab of the library, and the text that filters all tracks: where a list plays from. */
    data class LibraryList(val tab: LibraryTab, val filter: String = "") : Route
    data class SearchFor(val query: String) : Route

    /** A string form, so the back stack survives configuration changes and process death. */
    fun encode(): String = when (this) {
        Home -> "home"
        Search -> "search"
        Library -> "library"
        Playlists -> "playlists"
        Admin -> "admin"
        Stations -> "stations"
        GenreStations -> "stations/genre"
        Settings -> "settings"
        Downloads -> "downloads"
        is Station -> "station/$id"
        is Playlist -> "playlist/$id"
        is PersonalPlaylist -> "personal-playlist/$id"
        is Genre -> "genre/$id"
        is Artist -> "artist/$id"
        is Release -> "release/$id"
        is LibraryList -> "library/${tab.name}/$filter"
        is SearchFor -> "search/$query"
    }

    companion object {
        fun decode(s: String): Route = when {
            s.startsWith("station/") -> Station(s.removePrefix("station/"))
            s.startsWith("playlist/") -> Playlist(s.removePrefix("playlist/"))
            s.startsWith("personal-playlist/") -> PersonalPlaylist(s.removePrefix("personal-playlist/"))
            s.startsWith("genre/") -> Genre(s.removePrefix("genre/"))
            s.startsWith("artist/") -> Artist(s.removePrefix("artist/"))
            s.startsWith("release/") -> Release(s.removePrefix("release/"))
            s.startsWith("library/") -> s.removePrefix("library/").split('/', limit = 2).let { (tab, filter) ->
                LibraryTab.of(tab)?.let { LibraryList(it, filter) } ?: Library
            }
            s.startsWith("search/") -> SearchFor(s.removePrefix("search/"))
            s == "search" -> Search
            s == "library" -> Library
            s == "playlists" -> Playlists
            s == "admin" -> Admin
            s == "stations" -> Stations
            s == "stations/genre" -> GenreStations
            s == "settings" -> Settings
            s == "downloads" -> Downloads
            else -> Home
        }
    }
}

/** The tabs of the Library, in their order. The first one opens. Their names are in saved back stacks, so they stay. */
enum class LibraryTab(val label: String) {
    Liked("Liked songs"),
    Playlists("Playlists"),
    Releases("Releases"),
    Artists("Artists"),
    Tracks("All tracks"),
    History("Recently played"),
    Banned("Banned"),
    ;

    companion object {
        fun of(name: String): LibraryTab? = entries.find { it.name == name }
    }
}

/** The tab that a page of the Library opens. */
fun openTab(route: Route): LibraryTab = (route as? Route.LibraryList)?.tab ?: LibraryTab.entries.first()

/** The page of what plays. */
fun Source.route(): Route? = when (type) {
    Source.STATION -> id?.let(Route::Station)
    Source.ARTIST -> id?.let(Route::Artist)
    Source.RELEASE -> id?.let(Route::Release)
    Source.PLAYLIST -> id?.let(Route::Playlist)
    Source.PERSONAL_PLAYLIST -> id?.let(Route::PersonalPlaylist)
    Source.LIKED -> Route.LibraryList(LibraryTab.Liked)
    Source.LIBRARY -> if (recent) Route.LibraryList(LibraryTab.History) else Route.LibraryList(LibraryTab.Tracks, query)
    Source.SEARCH -> Route.SearchFor(query)
    Source.SIMILAR -> after?.route()
    else -> null
}

/** One back stack. A bottom-nav tab starts a new one, like the web's links. */
class Navigator(private val stack: SnapshotStateList<String>, private val restarts: MutableIntState) {
    val current: Route get() = Route.decode(stack.last())

    /** The tab the stack started from: the bottom nav highlights it. */
    val root: Route get() = Route.decode(stack.first())

    /** One key per open page, the current one last. A page opened twice has two, and a tab opened from scratch has a new one. */
    val keys: List<String> get() = stack.mapIndexed { i, page -> "${restarts.intValue}:$i:$page" }

    val canGoBack: Boolean get() = stack.size > 1

    /** Where [back] leads. */
    val previous: Route? get() = stack.getOrNull(stack.size - 2)?.let(Route::decode)

    fun push(route: Route) {
        val r = route.encode()
        if (stack.last() != r) stack.add(r)
    }

    fun back() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
    }

    /** Opens a tab from scratch; tapping the open tab again goes back to its top. */
    fun tab(route: Route) {
        if (canGoBack) restarts.intValue++
        stack.clear()
        stack.add(route.encode())
    }

    /** Replaces the current page, e.g. after deleting what it showed. */
    fun replace(route: Route) {
        stack[stack.lastIndex] = route.encode()
    }
}

@Composable
fun rememberNavigator(): Navigator {
    val stack = rememberSaveable(
        saver = listSaver<SnapshotStateList<String>, String>(save = { it.toList() }, restore = { it.toMutableStateList() }),
    ) { mutableStateListOf(Route.Home.encode()) }
    val restarts = rememberSaveable { mutableIntStateOf(0) }
    return remember(stack) { Navigator(stack, restarts) }
}

private fun List<String>.toMutableStateList() = mutableStateListOf<String>().also { it.addAll(this) }

val LocalNavigator = staticCompositionLocalOf<Navigator> { error("No Navigator") }
