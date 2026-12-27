package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.Track

/** A disc of a release. */
data class Disc(val number: Int, val songs: List<Row>) {
    /** [n]: the number the row shows. */
    data class Row(val track: Track, val n: Int)
}

/**
 * The songs of a release by disc, in the order they come, as on the web (`lib/discs.ts`). A song
 * without a disc number is on the first disc: until a scan has read the numbers, a release can have
 * them for some songs only, or for none.
 *
 * A row shows the track number of its file, so a release that is not complete shows what is missing.
 * When a disc has a song without a number, or a number twice, its songs are counted instead.
 */
fun discsOf(songs: List<Track>): List<Disc> = songs.groupBy { it.discNumber ?: 1 }.toSortedMap().map { (number, on) ->
    val numbers = on.mapNotNull { it.trackNumber }
    val numbered = numbers.size == on.size && numbers.zipWithNext().all { (a, b) -> a < b }
    Disc(number, on.mapIndexed { i, track -> Disc.Row(track, if (numbered) numbers[i] else i + 1) })
}
