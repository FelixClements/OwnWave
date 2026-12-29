package io.github.felixclements.ownwave.playback

/**
 * Media ids and URIs the player, the session and Android Auto agree on.
 *
 * - A station to play: `station:<stationId>`.
 * - A list to play, from its first song: `list:liked`, `list:release:<id>`, `list:personal_playlist:<id>`
 *   or, for one that is on the phone, `list:playlist:<id>`.
 *   Only what Android Auto shows; the app itself starts lists with [Commands.PLAY_LIST].
 * - A track of a station: `track:<trackId>|station:<stationId>`.
 * - A track of a list: `track:<trackId>|<type>|<row>`, or `track:<trackId>|<type>:<id>|<row>` when the
 *   list has an id. The type is one of [Source.LISTS], and the row tells a song that is there twice apart.
 * - A track of a list that repeats, from the second time on: `track:<trackId>|<type>|<row>|<round>`.
 * - A similar song after a list: `track:<trackId>|similar|<trackId>`. It is not a row of the list.
 * - A track the user queued: `track:<trackId>|<type>||<key>`, with the type (and its id) it was queued
 *   from, also when that is a station. It has no row: the source goes on where it was. The key tells
 *   it from the same song in the queue once more.
 * - A track's URI: `ownwave://track/<trackId>`. [StreamResolver] turns it into the stream URL when the
 *   track loads, so stored items never hold the server host, the token or a fixed quality.
 */
object MediaIds {
    const val SCHEME = "ownwave"
    const val ROOT = "root"

    data class TrackRef(
        val trackId: String,
        val stationId: String?,
        /** The list it is played from, and its row there. */
        val list: PlayedFrom? = null,
        val row: String? = null,
        /** Which time the list plays. */
        val round: Int = 0,
        /** Set when the user queued it, see [Song.key]. */
        val key: String? = null,
    ) {
        /** For its listen. A bare track can only come from another controller. */
        val from: PlayedFrom get() = if (stationId != null) PlayedFrom(Source.STATION, stationId) else list ?: PlayedFrom(Source.LIBRARY)

        /** A song that sounds like the list that ended, see [SimilarQueue]. Not one of those that the user queued. */
        val isSimilar: Boolean get() = key == null && list?.type == Source.SIMILAR
    }

    fun station(stationId: String) = "station:$stationId"

    fun track(trackId: String, stationId: String?) =
        if (stationId == null) "track:$trackId" else "track:$trackId|station:$stationId"

    fun track(song: Song, source: Source): String {
        val from = if (source.id == null) source.type else "${source.type}:${source.id}"
        return when {
            song.key != null -> "track:${song.id}|$from||${song.key}"
            source.isStation -> track(song.id, source.id)
            song.round > 0 -> "track:${song.id}|$from|${song.row}|${song.round}"
            else -> "track:${song.id}|$from|${song.row}"
        }
    }

    fun trackUri(trackId: String) = "$SCHEME://track/$trackId"

    fun parseStation(mediaId: String): String? =
        mediaId.removePrefix("station:").takeIf { it != mediaId && it.isNotEmpty() && '|' !in it }

    fun list(type: String, id: String?) = if (id == null) "list:$type" else "list:$type:$id"

    fun parseList(mediaId: String): PlayedFrom? {
        val match = LIST.matchEntire(mediaId) ?: return null
        val (type, id) = match.destructured
        return if (type.isEmpty()) PlayedFrom(Source.LIKED) else PlayedFrom(type, id)
    }

    private val LIST = Regex("list:(?:${Source.LIKED}|(${Source.RELEASE}|${Source.PERSONAL_PLAYLIST}|${Source.PLAYLIST}):([0-9a-fA-F-]{36}))")

    fun parseTrack(mediaId: String): TrackRef? {
        if (!mediaId.startsWith("track:")) return null
        val parts = mediaId.split('|')
        val trackId = parts[0].removePrefix("track:").takeIf { it.isNotEmpty() } ?: return null
        val (type, id) = parts.getOrElse(1) { "" }.split(':', limit = 2).let { it[0] to it.getOrNull(1)?.takeIf(String::isNotEmpty) }
        val extra = parts.getOrNull(3)?.takeIf { it.isNotEmpty() }
        val key = extra?.takeIf { parts[2].isEmpty() }
        return when (type) {
            Source.STATION -> TrackRef(trackId, id, key = key)
            in Source.LISTS, Source.SIMILAR -> {
                val row = if (key != null) null else parts.getOrNull(2) ?: trackId
                TrackRef(trackId, null, PlayedFrom(type, id), row, if (key != null) 0 else extra?.toIntOrNull() ?: 0, key)
            }
            else -> TrackRef(trackId, null)
        }
    }

    /** The track id in an `ownwave://track/<id>` URI, or null for any other URI. */
    fun trackIdFromUri(uri: String): String? =
        uri.removePrefix("$SCHEME://track/").takeIf { it != uri && it.isNotEmpty() && '/' !in it }
}
