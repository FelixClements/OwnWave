package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.api.models.Quality
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source

/** How much of a station or a list is here. Banned songs do not count. */
data class ListStatus(
    val done: Int = 0,
    val total: Int = 0,
    /** Of all its songs, also those that another list has too. */
    val bytes: Long = 0,
    /** Those that the server did not give. */
    val failed: Int = 0,
) {
    val isWhole get() = done == total
}

fun Shelf.statusOf(list: DownloadList): ListStatus {
    val wanted = list.songs.mapNotNull { songs[it] }.filter { !it.banned }
    return ListStatus(wanted.count { !it.isMissing }, wanted.size, wanted.sumOf { it.file?.size ?: 0 }, wanted.count { it.hasFailed })
}

/** The songs of a list that can be played without the server. */
fun Shelf.songsHere(list: DownloadList): List<Song> = list.songs.mapNotNull { id -> songs[id]?.takeIf { it.file != null }?.song }

/** All songs of a list that the phone knows, in its order, also those whose files are not here. */
fun Shelf.songsOf(list: DownloadList): List<Song> = list.songs.mapNotNull { songs[it]?.song }

/** The songs that the phone knows of a list: see [songsOf], or those of a release or an artist that came with other lists. Null when there are none. */
fun Shelf.known(source: Source): List<Song>? {
    val id = source.id
    return lists[DownloadList.keyOf(source)]?.let(::songsOf) ?: when {
        id == null -> null
        source.type == Source.RELEASE -> songsOn(id).ifEmpty { null }
        source.type == Source.ARTIST -> songsBy(id).ifEmpty { null }
        else -> null
    }
}

/** The downloaded station that was heard last on this phone, or else the one that was downloaded last. */
fun Shelf.lastStation(): String? = shown.filter { it.source.isStation && songsHere(it).isNotEmpty() }
    .maxByOrNull { list -> turns[list.key]?.values?.maxOfOrNull { it.at } ?: 0 }?.source?.id

/** All songs that can be played without the server. Banned ones have no file. */
val Shelf.allHere: List<Song> get() = songs.values.filter { it.file != null && !it.banned }.map { it.song }

/** Those of a release or an artist, whatever they came with. */
fun Shelf.songsOn(releaseId: String): List<Song> = allHere.filter { it.releaseId == releaseId }
fun Shelf.songsBy(artistId: String): List<Song> = allHere.filter { song -> song.artists.any { it.id == artistId } }

/** What can start without the server, by [DownloadList.keyOf]: lists with a song here, and the releases and artists of all songs that are. */
fun Shelf.startable(): Set<String> {
    val keys = shown.filter { songsHere(it).isNotEmpty() }.mapTo(HashSet()) { it.key }
    for (song in allHere) {
        song.releaseId?.let { keys += DownloadList.keyOf(Source.release(it, "")) }
        song.artists.forEach { keys += DownloadList.keyOf(Source.artist(it.id, "")) }
    }
    return keys
}

/** What the user downloaded, the last first. */
val Shelf.shown: List<DownloadList> get() = lists.values.filter { it.source != Downloads.InPlayer }.reversed()

/** Refused by the server, or tried again after a longer wait. */
val DownloadedSong.hasFailed get() = isMissing && (refused || later != null)

/** What a download would take. [isRough]: the size of the original files is not known. */
data class SizeEstimate(val songs: Int, val bytes: Long, val isRough: Boolean) {
    /** Whether the user should know before. */
    fun isLarge(room: Long) = bytes >= LARGE || bytes > room

    companion object {
        const val LARGE = 1_000_000_000L

        /** What is lossless takes about this much, and other files a third of it. */
        private const val ORIGINAL_KBPS = 900
        private const val UNKNOWN_MS = 240_000L

        /** The server says how long songs are, and not how large. Those that are here already count nothing. */
        fun of(songs: List<Song>, shelf: Shelf, quality: Quality): SizeEstimate {
            val new = songs.distinctBy { it.id }.filter { !it.banned && shelf.songs[it.id]?.file == null }
            val kbps = when (quality) {
                Quality.ORIGINAL -> ORIGINAL_KBPS
                Quality.HIGH -> 160
                Quality.NORMAL -> 96
                Quality.LOW -> 64
                Quality.AAC -> 128
            }
            return SizeEstimate(new.size, new.sumOf { (it.durationMs?.takeIf { ms -> ms > 0 } ?: UNKNOWN_MS) * kbps / 8 }, quality == Quality.ORIGINAL)
        }
    }
}
