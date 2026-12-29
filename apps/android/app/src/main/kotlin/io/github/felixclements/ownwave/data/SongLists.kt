package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.apis.PlaybackApi.FeedbackListFeedback
import io.github.felixclements.ownwave.api.models.ArtistPage
import io.github.felixclements.ownwave.api.models.HistoryEntry
import io.github.felixclements.ownwave.api.models.PlaylistItem
import io.github.felixclements.ownwave.api.models.QueueTrack
import io.github.felixclements.ownwave.api.models.Track
import io.github.felixclements.ownwave.playback.PlayedFrom
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongPage
import io.github.felixclements.ownwave.playback.Source
import java.util.UUID

/** The most rows the server gives at once. */
const val MAX_PAGE = 200

/**
 * The rows of a list from [offset] on, in the order its page shows them. The pages and the player
 * both read a list with this, so they agree on its rows. An artist, a release and a playlist
 * come whole, from their first song on, whatever the [offset].
 */
suspend fun ApiFactory.Apis.songPage(source: Source, offset: Int, limit: Int = MAX_PAGE): Result<SongPage> {
    fun page(songs: List<Song>, total: Int?): SongPage {
        val next = offset + songs.size
        return SongPage(songs, offset, next, if (total != null) songs.isNotEmpty() && next < total else songs.size == limit)
    }
    fun whole(songs: List<Song>) = SongPage(songs, at = 0, next = songs.size, more = false)
    return when {
        source.recent -> apiBody { playback.listHistory(limit, offset) }.map { page(it.history.orEmpty().map(HistoryEntry::toSong), it.total) }
        source.type == Source.LIKED -> bannedOrLiked(FeedbackListFeedback.LIKE, offset, limit).map { page(it.first, it.second) }
        source.type == Source.LIBRARY ->
            apiBody { library.listTracks(limit, offset, source.query.ifEmpty { null }) }.map { page(it.tracks.map(Track::toSong), null) }
        source.type == Source.ARTIST -> apiBody { library.getArtist(UUID.fromString(source.id)) }.map { whole(it.songs()) }
        source.type == Source.RELEASE -> apiBody { library.getRelease(UUID.fromString(source.id)) }.map { whole(it.songs.inOrder()) }
        source.type == Source.PERSONAL_PLAYLIST ->
            apiBody { personalPlaylists.getPersonalPlaylist(UUID.fromString(source.id), limit, offset) }
                .map { page(it.songs(), it.playlist.songCount) }
                // It was deleted: what was read of it plays to its end.
                .recoverCatching { if ((it as? ApiException)?.code == 404) SongPage(emptyList(), offset, offset, more = false) else throw it }
        source.type == Source.PLAYLIST -> apiBody { playlists.getPlaylist(UUID.fromString(source.id)) }.map { whole(it.items.toSongs()) }
        // A search result plays alone.
        else -> Result.success(whole(emptyList()))
    }
}

/**
 * As [songPage], also for a release that a scan has made again: it has another id then, which [moved]
 * finds. The page says where it is now.
 */
suspend fun ApiFactory.Apis.songPage(source: Source, offset: Int, limit: Int, moved: suspend (String) -> String?): Result<SongPage> {
    val page = songPage(source, offset, limit)
    val gone = source.type == Source.RELEASE && (page.exceptionOrNull() as? ApiException)?.code == 404
    val now = (if (gone) moved(source.id.orEmpty()) else null)?.let { source.copy(id = it) } ?: return page
    return songPage(now, offset, limit).map { it.copy(source = now) }
}

/** The list that a media id names, with the name that it has on the server. */
suspend fun ApiFactory.Apis.source(from: PlayedFrom): Result<Source> {
    val id = from.id.orEmpty()
    return when (from.type) {
        Source.RELEASE -> apiBody { library.getRelease(UUID.fromString(id)) }.map { Source.release(id, it.title) }
        Source.PLAYLIST -> apiBody { playlists.getPlaylist(UUID.fromString(id)) }.map { Source.playlist(id, it.playlist.name) }
        Source.PERSONAL_PLAYLIST -> apiBody { personalPlaylists.getPersonalPlaylist(UUID.fromString(id), 1, 0) }.map { Source.personalPlaylist(id, it.playlist.name) }
        else -> Result.success(Source.Liked)
    }
}

/** The songs the user liked or banned, newest first, and how many there are in all. */
suspend fun ApiFactory.Apis.bannedOrLiked(kind: FeedbackListFeedback, offset: Int, limit: Int = MAX_PAGE): Result<Pair<List<Song>, Int?>> =
    apiBody { playback.listFeedback(kind, limit, offset) }.map { it.tracks.map(Track::toSong) to it.total }

fun Track.toSong() =
    Song(id, title, artist, album, durationSeconds.toMs(), artists.orEmpty(), liked == true, banned == true, releaseId = releaseId)

/** All songs of an artist, release by release. */
fun ArtistPage.songs(): List<Song> = releases.flatMap { r -> r.songs.map(Track::toSong) }

/** The songs of a release as its page shows them, disc by disc. */
fun List<Track>.inOrder(): List<Song> = discsOf(this).flatMap { disc -> disc.songs.map { it.track.toSong() } }

/** The songs of a playlist that can be played: those with a file in the library, and not hidden. */
fun List<PlaylistItem>.toSongs(): List<Song> = mapNotNull { if (it.hidden) null else it.toSong() }

fun PlaylistItem.toSong(): Song? = trackId?.let {
    Song(
        id = it,
        title = localTitle ?: title,
        artist = localArtist ?: artists.joinToString(", "),
        durationMs = durationSeconds.toMs() ?: durationMs?.toLong(),
        artists = localArtists.orEmpty(),
        liked = liked == true,
        banned = banned == true,
        row = spotifyTrackId,
        releaseId = releaseId,
    )
}

/** One row for each time it was played. */
private fun HistoryEntry.toSong() = Song(
    trackId, title, artist, album, durationSeconds.toMs(), artists.orEmpty(), liked == true, banned == true,
    row = "$trackId $playedAt", releaseId = releaseId,
)

private fun Double?.toMs(): Long? = this?.let { (it * 1000).toLong() }

fun QueueTrack.toSong() =
    Song(id, title, artist, album, durationSeconds.toMs(), artists.orEmpty(), liked, similar = similar == true, releaseId = releaseId)
