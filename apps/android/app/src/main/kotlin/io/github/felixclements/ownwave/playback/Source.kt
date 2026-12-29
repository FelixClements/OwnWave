package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.api.models.CreditedArtist

/**
 * What the player plays: a station, or a list of songs (ADR 0010). [type] is a `from_type` of the API.
 */
data class Source(
    val type: String,
    val id: String? = null,
    val name: String = "",
    /** The text that filters all tracks, or that was searched for. */
    val query: String = "",
    /** The recently played songs. The API has no type for them, so they count as `library`. */
    val recent: Boolean = false,
    /** The list that similar songs follow. It has the page, and they have none. */
    val after: Source? = null,
) {
    val isStation: Boolean get() = type == STATION
    val isSimilar: Boolean get() = type == SIMILAR

    /** Two sources are the same when their page is: a name can change. */
    fun samePage(other: Source?): Boolean =
        other != null && copy(name = other.name, after = other.after) == other && (after == null || after.samePage(other.after))

    companion object {
        const val STATION = "station"
        const val LIKED = "liked"
        const val LIBRARY = "library"
        const val ARTIST = "artist"
        const val RELEASE = "release"
        const val PLAYLIST = "playlist"
        const val PERSONAL_PLAYLIST = "personal_playlist"
        const val SEARCH = "search"

        /** Songs that sound like a list, after its end. Not a list that can be started, read or saved as one. */
        const val SIMILAR = "similar"

        /** What a list can be. A type that is not here is not read from a media id or a resume point. */
        val LISTS = setOf(LIKED, LIBRARY, ARTIST, RELEASE, PLAYLIST, PERSONAL_PLAYLIST, SEARCH)

        fun station(id: String) = Source(STATION, id)
        val Liked = Source(LIKED, name = "Liked songs")
        val Recent = Source(LIBRARY, name = "Recently played", recent = true)
        fun allTracks(query: String = "") = Source(LIBRARY, name = if (query.isEmpty()) "All tracks" else "All tracks: $query", query = query)
        fun artist(id: String, name: String) = Source(ARTIST, id, name)
        fun release(id: String, name: String) = Source(RELEASE, id, name)
        fun playlist(id: String, name: String) = Source(PLAYLIST, id, name)
        fun personalPlaylist(id: String, name: String) = Source(PERSONAL_PLAYLIST, id, name)
        fun search(query: String) = Source(SEARCH, name = "Search: $query", query = query)

        /** [like]: what they sound like, for the user. */
        fun similar(after: Source, like: String) = Source(SIMILAR, name = "Similar to $like", after = after)
    }
}

/** A song to play, whatever endpoint it came from. */
data class Song(
    val id: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val durationMs: Long? = null,
    /** The credited artists; empty when not known: then [artist] is shown. */
    val artists: List<CreditedArtist> = emptyList(),
    val liked: Boolean = false,
    val banned: Boolean = false,
    /** A similar song of an artist station. */
    val similar: Boolean = false,
    /** Tells the rows of a list apart: a song can be in a list twice. Never has a `|`. */
    val row: String = id,
    /** Which time the list plays, when it repeats. */
    val round: Int = 0,
    /** Set for a song the user queued, a new one each time: the same song can be queued twice. */
    val key: String? = null,
    /** The release its file is on, for "Go to release"; null when it has none. */
    val releaseId: String? = null,
)

/** A song the user queued, and what they queued it from. It counts as played from there. */
data class Queued(val song: Song, val from: Source) {
    val key: String get() = song.key.orEmpty()
}

/** What happens after the last song of a list ([ALL]), or after each song ([ONE]). */
enum class Repeat { OFF, ALL, ONE }

/** Rows of a list, the first of them at place [at] of it. The rows after them are read from [next] on. */
data class SongPage(
    val songs: List<Song>,
    val at: Int,
    val next: Int,
    val more: Boolean,
    /** Where the list is now, when that is not where it was asked for: a scan gives a release another id. */
    val source: Source? = null,
    /**
     * All that the phone has of a list, from its first song on, whatever was asked for. A list that was
     * read from the server so far takes only the songs that it does not know: the rows and the places
     * can be others.
     */
    val isDownload: Boolean = false,
)

/** A list of songs in the order it plays, as far as its page has loaded it. */
data class SongList(val source: Source, val loaded: SongPage) {
    val songs: List<Song> get() = loaded.songs

    companion object {
        /** A list its page has all songs of. */
        fun whole(source: Source, songs: List<Song>) = SongList(source, SongPage(songs, at = 0, next = songs.size, more = false))
    }
}
