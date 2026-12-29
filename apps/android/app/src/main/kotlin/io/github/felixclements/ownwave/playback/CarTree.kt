package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.api.models.PersonalPlaylist
import io.github.felixclements.ownwave.api.models.SavedRelease
import io.github.felixclements.ownwave.artwork.ArtworkUris
import io.github.felixclements.ownwave.ui.common.Format
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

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
)

/** A list of the signed-in user that the app keeps. */
interface CarList<T> {
    /** What is known, in the order of the Library by date; null until it was read. */
    fun now(): List<T>?

    /** Asks the server. Says whether that worked. */
    suspend fun read(): Boolean
}

/**
 * What Android Auto browses: the tree of the server with "Your music" in it (ADR 0012).
 *
 * ```
 * root          Stations, Recently played, Your music, Genres
 * your-music    Liked songs, Playlists, Releases, Stations by playlist
 * ```
 *
 * Auto shows four folders at most, and the server has four. So its `playlists`, the stations by Spotify
 * playlist, is in Your music here. The server's tree stays as it is, for apps that were installed before.
 *
 * What is known of a list shows at once and is read again in the background; whoever watches the list
 * then tells the car that it changed. Plain Kotlin. Main thread only.
 */
class CarTree(
    private val texts: CarTexts,
    private val playlists: CarList<PersonalPlaylist>,
    private val releases: CarList<SavedRelease>,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** When each list was read last. */
    private var readAt = HashMap<String, Long>()

    /** What each browser pages through, by node. Its first page starts anew, so the pages after it fit to that one. */
    private var paging = HashMap<Pair<Any, String>, List<BrowseEntry>>()

    /** A page of the children of [node], for [browser]. [server] has the nodes that are not the app's own. */
    suspend fun children(
        node: String,
        browser: Any,
        page: Int,
        pageSize: Int,
        server: suspend (String) -> Result<List<BrowseEntry>>,
    ): Result<List<BrowseEntry>> {
        val entries = when (node) {
            MediaIds.ROOT -> server(node).map(::root)
            YOUR_MUSIC -> Result.success(yourMusic())
            PLAYLISTS -> paged(node, browser, page, playlists) { list -> list.filter { it.songCount > 0 }.map(::entry) }
            RELEASES -> paged(node, browser, page, releases) { list -> list.map(::entry) }
            else -> server(node)
        }
        return entries.map { BrowseTree.page(it, page, pageSize) }
    }

    /** Another user: nothing is kept, and what is on its way does not come back in. */
    fun clear() {
        readAt = HashMap()
        paging = HashMap()
    }

    /** After the second folder, so that Auto shows it also when a server has more of them. */
    private fun root(server: List<BrowseEntry>): List<BrowseEntry> {
        val others = server.filter { it.mediaId != STATIONS_BY_PLAYLIST }
        return others.take(2) + folder(YOUR_MUSIC, texts.yourMusic) + others.drop(2)
    }

    private fun yourMusic() = listOf(
        BrowseEntry(MediaIds.list(Source.LIKED, null), texts.liked, null, browsable = false, playable = true, artworkUri = null),
        folder(PLAYLISTS, texts.playlists),
        folder(RELEASES, texts.releases),
        folder(STATIONS_BY_PLAYLIST, texts.stationsByPlaylist),
    )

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

        /** A node of the server: the Spotify playlists that stations play. */
        private const val STATIONS_BY_PLAYLIST = "playlists"

        /** A car asks again whenever a list changed, and on every change of its screen. */
        const val READ_AGAIN_MS = 10_000L

        /** Only for who [ControllerAccess.seesYourMusic]. */
        fun isYourMusic(node: String) = node == YOUR_MUSIC || node == PLAYLISTS || node == RELEASES

        private fun folder(id: String, title: String) = BrowseEntry(id, title, null, browsable = true, playable = false, artworkUri = null)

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
