package io.github.felixclements.ownwave.playback

/**
 * The songs of a list in the order they play, as far as they have been read. Pure Kotlin, so it is
 * unit tested without a player. The rules are those of the web player (ADR 0010):
 *
 * - No row is there twice. A row that comes again in a later page, because the list changed
 *   meanwhile, is left out, and a page without a new row is the end.
 * - Banned songs are left out, but not the row the user picked.
 * - Recently played has each song once: of the rows of a song, the first one from the picked row on.
 * - A shuffled list is in the order of a number made from [seed] and the row. So the seed alone gives
 *   the same order back later, also for a list that has changed.
 */
class ListQueue(
    val source: Source,
    began: String? = null,
    val seed: Long? = null,
    from: Int = 0,
    private val banned: (Song) -> Boolean = { it.banned },
) {
    private class Entry(val song: Song, val place: Int, val rank: Long)

    /** The row the user picked. For recently played also the first one, see [remove]. */
    var began: String? = began
        private set

    /** Whether there is more to read, from [next] on. */
    var more = true
        private set
    var next = from
        private set

    private var first = from
    private var entries = listOf<Entry>()
    private val rows = HashSet<String>()
    private val ids = HashSet<String>()

    /** A saved song that is no longer in the list. */
    private var kept: String? = null

    val songs: List<Song> get() = entries.map { it.song }
    val isEmpty: Boolean get() = entries.isEmpty()

    /** False when reading began in the middle, and what comes before that is not known. */
    val fromTop: Boolean get() = first == 0

    /** Takes the page that was read from [next] on. */
    fun read(page: SongPage) {
        if (rows.isEmpty()) first = page.at
        val fresh = page.songs.mapIndexedNotNull { i, song -> if (rows.add(song.row)) entry(song, page.at + i) else null }
        more = page.more && fresh.isNotEmpty()
        next = page.next
        val start = fresh.indexOfFirst { it.song.row == began }.coerceAtLeast(0)
        val new = (fresh.drop(start) + fresh.take(start)).filter {
            (it.song.row == began || !banned(it.song)) && (!source.recent || ids.add(it.song.id))
        }
        entries = if (seed == null) entries + new.sortedBy { it.place } else (entries + new).sortedBy { it.rank }
    }

    /** Puts the song that was playing back at its [place], or its turn when shuffled, if it is gone from the list. */
    fun keep(song: Song, place: Int) {
        if (indexOf(song.row) >= 0) return
        rows += song.row
        ids += song.id
        kept = song.row
        val entry = entry(song, place)
        val i = entries.indexOfFirst { if (seed == null) it.place >= place else it.rank > entry.rank }
        entries = entries.toMutableList().apply { add(if (i < 0) size else i, entry) }
    }

    fun placeOf(row: String): Int? = entries.getOrNull(indexOf(row))?.place

    fun remove(trackId: String) {
        val start = indexOf(began)
        if (entries.getOrNull(start)?.song?.id == trackId) {
            // Recently played needs it to choose the same rows again when it resumes.
            began = if (source.recent) entries.drop(start).firstOrNull { it.song.id != trackId }?.song?.row else null
        }
        entries = entries.filter { it.song.id != trackId }
    }

    /** The list starts over. */
    fun restart() {
        if (entries.size > 1) entries = entries.filter { it.song.row != kept }
        kept = null
    }

    /** The song of [row] with those around it, and its index in that part. Without a row: the first song. */
    fun around(row: String?, before: Int, after: Int): Pair<List<Song>, Int> {
        val i = indexOf(row).coerceAtLeast(0)
        val start = (i - before).coerceAtLeast(0)
        return part(start, i + after + 1) to i - start
    }

    /** What plays after [row]. A shuffled list has no order before all of it is read. */
    fun after(row: String?, count: Int): List<Song> {
        val i = indexOf(row)
        return if (i < 0 || (seed != null && more)) emptyList() else part(i + 1, i + 1 + count)
    }

    fun before(row: String?, count: Int): List<Song> = indexOf(row).let { part((it - count).coerceAtLeast(0), it) }

    private fun part(from: Int, to: Int) =
        if (from >= to) emptyList() else entries.subList(from.coerceAtMost(entries.size), to.coerceAtMost(entries.size)).map { it.song }

    private fun indexOf(row: String?): Int = if (row == null) -1 else entries.indexOfFirst { it.song.row == row }

    private fun entry(song: Song, place: Int) = Entry(song, place, if (seed == null) 0 else rank(seed, song.row))

    private companion object {
        /** FNV-1a of the row, mixed with the seed by the last step of SplitMix64: evenly spread, and the same on every phone. */
        fun rank(seed: Long, row: String): Long {
            var h = -0x340d631b7bdddcdbL
            row.forEach { h = (h xor it.code.toLong()) * 0x100000001b3L }
            var z = seed xor h
            z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
            z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
            return z xor (z ushr 31)
        }
    }
}
