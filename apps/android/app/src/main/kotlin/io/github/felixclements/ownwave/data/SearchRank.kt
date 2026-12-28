package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.Artist
import io.github.felixclements.ownwave.api.models.PersonalPlaylistHit
import io.github.felixclements.ownwave.api.models.ReleaseHit
import io.github.felixclements.ownwave.api.models.SearchHit
import io.github.felixclements.ownwave.api.models.Track
import java.text.Normalizer

// The order of search results (ADR 0011), as in apps/web/src/lib/search.ts.

private val MARKS = Regex("[\\p{M}'’]")
private val BETWEEN_WORDS = Regex("[^\\p{L}\\p{N}]+")

/** The words of a text, as search compares them: without case, accents and punctuation. */
internal fun words(text: String): List<String> =
    Normalizer.normalize(text, Normalizer.Form.NFKD).replace(MARKS, "").lowercase().split(BETWEEN_WORDS).filter { it.isNotEmpty() }

/** The weakest `match_rank` of the API, that of a typo. */
private const val WEAKEST = 4

/**
 * How well a station matches, on the scale of the API's `match_rank`: 0 is its name, 1 the start of
 * it, 2 further on in it or its genre. The server does not say how well a playlist or an artist in it
 * matches, so those are 3. What is only a part of a word, or has only a part of the text, is 4.
 *
 * [searched]: the text the server looked for, without words such as "play" and "radio". A station it
 * only finds without them is no exact match.
 */
fun stationRank(text: String, hit: SearchHit, searched: String = text): Int {
    val typed = words(searched)
    val wanted = typed.joinToString(" ")
    if (wanted.isEmpty()) return WEAKEST
    return when (hit.reason) {
        SearchHit.Reason.PLAYLIST, SearchHit.Reason.ARTIST -> 3
        SearchHit.Reason.GENRE -> {
            val genres = words(hit.subtitle.orEmpty())
            if (typed.all { w -> genres.any { it.startsWith(w) } }) 2 else WEAKEST
        }
        SearchHit.Reason.STATION -> {
            val name = words(hit.title).joinToString(" ")
            val rank = when {
                name == wanted -> 0
                name.startsWith(wanted) -> 1
                " $wanted" in " $name" -> 2
                else -> WEAKEST
            }
            if (wanted == words(text).joinToString(" ")) rank else maxOf(1, rank)
        }
    }
}

/** What a search found, each kind with its best match first. */
data class Found(
    val text: String,
    /** What the server looked for to find the stations. */
    val searched: String = text,
    val stations: List<SearchHit> = emptyList(),
    /** The user's own. */
    val playlists: List<PersonalPlaylistHit> = emptyList(),
    val artists: List<Artist> = emptyList(),
    val releases: List<ReleaseHit> = emptyList(),
    val songs: List<Track> = emptyList(),
    val banned: (Track) -> Boolean = { false },
)

sealed interface TopResult {
    data class OfStation(val hit: SearchHit) : TopResult
    data class OfPlaylist(val playlist: PersonalPlaylistHit) : TopResult
    data class OfArtist(val artist: Artist) : TopResult
    data class OfRelease(val release: ReleaseHit) : TopResult
    data class OfSong(val song: Track) : TopResult
}

/**
 * The one result to show first: what matches best. On a tie a station wins, because stations are the
 * heart of OwnWave, then a playlist, which the user named themselves, and then an artist, a release and
 * a song: what has more music goes first. Never a banned song, and nothing the server gives no rank.
 */
fun topResult(found: Found): TopResult? {
    val all = found.stations.map { stationRank(found.text, it, found.searched) to TopResult.OfStation(it) } +
        found.playlists.map { it.matchRank to TopResult.OfPlaylist(it) } +
        found.artists.map { it.matchRank to TopResult.OfArtist(it) } +
        found.releases.map { it.matchRank to TopResult.OfRelease(it) } +
        found.songs.filterNot(found.banned).map { it.matchRank to TopResult.OfSong(it) }
    // The first one of the best rank.
    return all.filter { it.first != null }.minByOrNull { it.first!! }?.second
}
