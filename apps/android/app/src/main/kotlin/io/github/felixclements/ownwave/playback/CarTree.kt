package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.api.models.HomeItem
import io.github.felixclements.ownwave.api.models.PersonalPlaylist
import io.github.felixclements.ownwave.api.models.SavedRelease
import io.github.felixclements.ownwave.artwork.ArtworkUris
import io.github.felixclements.ownwave.data.aboutDaily
import io.github.felixclements.ownwave.data.madeForYou
import io.github.felixclements.ownwave.ui.common.Format
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The names of the folders that the app adds. */
class CarTexts(
    val yourMusic: String,
    val liked: String,
    val playlists: String,
    val releases: String,
    val stationsByPlaylist: String,
    /** For a download whose name is not known yet. */
    val unnamed: String = "",
    /** As the server calls it. */
    val stations: String = "Stations",
    val madeForYou: String = "",
)

/** A list of the signed-in user that the app keeps. */
interface CarList<T> {
    /** What is known, in the order of the Library by date; null until it was read. */
    fun now(): List<T>?

    /** Asks the server. Says whether that worked. */
    suspend fun read(): Boolean
}

/**
 * What Android Auto browses: the tree of the server with "Your music" (ADR 0012) and "Made for you"
 * (ADR 0015) in it.
 *
 * ```
 * root           Stations, Recently played, Your music, Made for you
 * your-music     Liked songs, Playlists, Releases, Genres, Stations by playlist
 * made-for-you   the daily mixes and Rediscover
 * ```
 *
 * Auto shows four folders at most, and the server has four. So its `playlists`, the stations by Spotify
 * playlist, is in Your music here. A user without daily stations has no Made for you, and Genres in the
 * root in its place. A car says how many folders it shows ([limit]): what does not fit is in Your music.
 * The server's tree stays as it is, for apps that were installed before.
 *
 * What is known of a list shows at once and is read again in the background; whoever watches the list
 * then tells the car that it changed. Plain Kotlin. Main thread only.
 */
class CarTree(
    private val texts: CarTexts,
    private val playlists: CarList<PersonalPlaylist>,
    private val releases: CarList<SavedRelease>,
    /** The daily stations, in the order of the server. */
    private val daily: CarList<HomeItem>,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** When each list was read last. */
    private var readAt = HashMap<String, Long>()

    /** What each browser pages through, by node. Its first page starts anew, so the pages after it fit to that one. */
    private var paging = HashMap<Pair<Any, String>, List<BrowseEntry>>()

    /** How many folders each browser shows in the root. */
    private val limits = HashMap<Any, Int>()

    /** What the server has in its root, as far as that is known. */
    private var folders: List<BrowseEntry>? = null

    /** Whether the root that was given out last has Made for you. */
    private var rootHasDaily: Boolean? = null

    private val hasDaily get() = !daily.now().isNullOrEmpty()

    /** [browser] shows at most so many folders in the root. Null: it did not say. */
    fun limit(browser: Any, most: Int?) {
        limits[browser] = most?.takeIf { it > 0 } ?: ROOT_FOLDERS
    }

    /** Whether a car that has the root should ask for it again: the daily stations came, or went. */
    fun isRootOld() = rootHasDaily != null && rootHasDaily != hasDaily

    /** A page of the children of [node], for [browser]. [server] has the nodes that are not the app's own. */
    suspend fun children(
        node: String,
        browser: Any,
        page: Int,
        pageSize: Int,
        server: suspend (String) -> Result<List<BrowseEntry>>,
    ): Result<List<BrowseEntry>> {
        val entries = when (node) {
            MediaIds.ROOT -> server(node).map {
                folders = it
                firstDaily()
                rootHasDaily = hasDaily
                root(it, browser).first
            }
            YOUR_MUSIC -> {
                // A car can come back to this folder without the root.
                val known = folders ?: if (hasDaily) server(MediaIds.ROOT).getOrNull()?.also { folders = it } else null
                Result.success(yourMusic(root(known.orEmpty(), browser).second))
            }
            MADE_FOR_YOU -> paged(node, browser, page, daily) { list -> list.map(::entry) }
            PLAYLISTS -> paged(node, browser, page, playlists) { list -> list.filter { it.songCount > 0 }.map(::entry) }
            RELEASES -> paged(node, browser, page, releases) { list -> list.map(::entry) }
            else -> server(node).map(::ofToday)
        }
        return entries.map { BrowseTree.page(it, page, pageSize) }
    }

    /** Another user: nothing is kept, and what is on its way does not come back in. */
    fun clear() {
        readAt = HashMap()
        paging = HashMap()
        folders = null
        rootHasDaily = null
    }

    /** The covers of the daily stations are others every day, and a car keeps those it has by their address. */
    fun ofToday(entries: List<BrowseEntry>): List<BrowseEntry> {
        val today = daily.now().orEmpty().associateBy { MediaIds.station(it.id.orEmpty()) }
        return if (today.isEmpty()) entries else entries.map { entry -> today[entry.mediaId]?.let { entry.copy(artworkUri = coverOf(it)) } ?: entry }
    }

    /** The root for this browser, and what is in Your music because it does not fit. */
    private fun root(server: List<BrowseEntry>, browser: Any): Pair<List<BrowseEntry>, List<BrowseEntry>> {
        val others = server.filter { it.mediaId != STATIONS_BY_PLAYLIST }
        val own = listOfNotNull(folder(YOUR_MUSIC, texts.yourMusic), folder(MADE_FOR_YOU, texts.madeForYou).takeIf { hasDaily })
        val all = others.take(2) + own + others.drop(2)
        val most = limits[browser] ?: ROOT_FOLDERS
        if (all.size <= most) return all to emptyList()
        val kept = (listOf(YOUR_MUSIC) + all.map { it.mediaId }).distinct().take(most).toSet()
        return all.partition { it.mediaId in kept }
    }

    private fun yourMusic(more: List<BrowseEntry>) = listOf(
        BrowseEntry(MediaIds.list(Source.LIKED, null), texts.liked, null, browsable = false, playable = true, artworkUri = null),
        folder(PLAYLISTS, texts.playlists),
        folder(RELEASES, texts.releases),
    ) + more + folder(STATIONS_BY_PLAYLIST, texts.stationsByPlaylist)

    /** The root needs to know whether there are daily stations. It does not wait long for that: the car hears of them later. */
    private suspend fun firstDaily() {
        if (now() - (readAt[MADE_FOR_YOU] ?: Long.MIN_VALUE / 2) < READ_AGAIN_MS) return
        readAt[MADE_FOR_YOU] = now()
        if (daily.now() != null) scope.launch { daily.read() } else withTimeoutOrNull(FIRST_READ_MS) { daily.read() }
    }

    private suspend fun <T> paged(node: String, browser: Any, page: Int, list: CarList<T>, entries: (List<T>) -> List<BrowseEntry>): Result<List<BrowseEntry>> {
        val pages = paging
        if (page > 0) pages[browser to node]?.let { return Result.success(it) }
        val read = readAt
        if (list.now() == null) {
            read[node] = now()
            if (!list.read()) return Result.failure(IllegalStateException("Could not load $node"))
        } else if (now() - (read[node] ?: Long.MIN_VALUE / 2) >= READ_AGAIN_MS) {
            read[node] = now()
            scope.launch { list.read() }
        }
        return Result.success(entries(list.now().orEmpty()).also { pages[browser to node] = it })
    }

    companion object {
        const val YOUR_MUSIC = "your-music"
        const val PLAYLISTS = "$YOUR_MUSIC:playlists"
        const val RELEASES = "$YOUR_MUSIC:releases"
        const val MADE_FOR_YOU = "made-for-you"

        /** What Android Auto shows, for a browser that does not say it. */
        const val ROOT_FOLDERS = 4
        const val FIRST_READ_MS = 2_000L

        /** A node of the server: the Spotify playlists that stations play. */
        private const val STATIONS_BY_PLAYLIST = "playlists"

        /** A car asks again whenever a list changed, and on every change of its screen. */
        const val READ_AGAIN_MS = 10_000L

        /** Only for who [ControllerAccess.seesYourMusic]. */
        fun isYourMusic(node: String) = node == YOUR_MUSIC || node == PLAYLISTS || node == RELEASES || node == MADE_FOR_YOU

        private fun folder(id: String, title: String) = BrowseEntry(id, title, null, browsable = true, playable = false, artworkUri = null)

        private fun coverOf(daily: HomeItem) = ArtworkUris.station(daily.id.orEmpty(), daily.madeForYou?.date)

        fun entry(daily: HomeItem) = BrowseEntry(MediaIds.station(daily.id.orEmpty()), daily.title, aboutDaily(daily), browsable = false, playable = true, coverOf(daily))

        fun entry(p: PersonalPlaylist) = BrowseEntry(
            MediaIds.list(Source.PERSONAL_PLAYLIST, p.id),
            p.name,
            Format.plural(p.songCount, "song"),
            browsable = false,
            playable = true,
            ArtworkUris.personalPlaylist(p.id, p.version),
        )

        fun entry(r: SavedRelease) = BrowseEntry(
            MediaIds.list(Source.RELEASE, r.id),
            r.title,
            listOfNotNull(r.albumArtist?.ifBlank { null }?.let(Format::isolated), r.year?.toString(), Format.plural(r.songCount, "song")).joinToString(" · "),
            browsable = false,
            playable = true,
            ArtworkUris.release(r.id),
        )
    }
}
