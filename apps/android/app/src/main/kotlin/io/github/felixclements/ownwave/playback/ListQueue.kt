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
 *   the same order back later, also for a list that has changed. A list that was shuffled while it
 *   played keeps its own order up to the song that played then ([mixed]).
 * - What cannot be played now ([here]) is passed over, and keeps its place for when it can.
 */
class ListQueue(
    source: Source,
    began: String? = null,
    val seed: Long? = null,
    from: Int = 0,
    private val banned: (Song) -> Boolean = { it.banned },
    /** Only what comes after this row is shuffled. */
    mixed: Mark? = null,
    private val here: (Song) -> Boolean = { true },
) {
    /** A row and the place it had in the list, for when it is gone. */
    data class Mark(val row: String, val place: Int)

    private class Entry(val song: Song, val place: Int, val rank: Long)

    /** What was asked for, or where the server has it now ([SongPage.source]). */
    var source: Source = source
        private set

    var mixed: Mark? = mixed
        private set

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

    /** Every song that was read, also the ones that are left out. */
    val known: Set<String> get() = read
    private val read = HashSet<String>()

    /** A saved song that is no longer in the list. */
    private var kept: String? = null

    val songs: List<Song> get() = entries.map { it.song }
    val isEmpty: Boolean get() = entries.isEmpty()

    /** Whether some of it can be played now. */
    val isPlayable: Boolean get() = entries.any { here(it.song) }

    /** False when reading began in the middle, and what comes before that is not known. */
    val fromTop: Boolean get() = first == 0

    /** Takes the page that was read from [next] on. */
    fun read(page: SongPage) {
        if (rows.isEmpty()) first = page.at
        page.source?.let { source = it }
        // What a download has before the first song that is known came on top of the list since.
        val before = if (page.isDownload) read.toSet() else emptySet()
        val from = page.songs.indexOfFirst { it.id in before }.coerceAtLeast(0)
        page.songs.mapTo(read) { it.id }
        val fresh = page.songs.mapIndexedNotNull { i, song -> if (i >= from && song.id !in before && rows.add(song.row)) entry(song, page.at + i) else null }
        more = page.more && fresh.isNotEmpty()
        next = page.next
        val start = fresh.indexOfFirst { it.song.row == began }.coerceAtLeast(0)
        val new = (fresh.drop(start) + fresh.take(start)).filter {
            (it.song.row == began || !banned(it.song)) && (!source.recent || ids.add(it.song.id))
        }
        entries = if (seed == null) entries + new.sortedBy { it.place } else inTurn(entries + new)
    }

    /** All of [entries] in the order they play. */
    private fun inTurn(entries: List<Entry>): List<Entry> {
        if (seed == null) return entries.sortedBy { it.place }
        val last = ordered(entries)
        val (played, rest) = entries.partition { it.place <= last }
        return played.sortedBy { it.place } + rest.sortedBy { it.rank }
    }

    /** The last place that is not shuffled. When its row is gone, the one after it can have that place now. */
    private fun ordered(entries: List<Entry> = this.entries): Int {
        val mark = mixed ?: return -1
        return entries.find { it.song.row == mark.row }?.place ?: (mark.place - 1)
    }

    /** The same songs, with what comes after [row] shuffled. All of the list has to be read. */
    fun shuffled(seed: Long, row: String?): ListQueue = copy(seed, row?.let(::placeOf)?.let { Mark(row, it) })

    /** The same songs in the order of the list. */
    fun inOrder(): ListQueue = copy(null, null)

    /** The next round, when the list repeats. With a [seed] in a new order. */
    fun again(seed: Long?): ListQueue = copy(seed, null).apply { restart() }

    private fun copy(seed: Long?, mixed: Mark?) = ListQueue(source, began, seed, banned = banned, mixed = mixed, here = here).also {
        it.more = more
        it.next = next
        it.first = first
        it.rows += rows
        it.ids += ids
        it.read += read
        it.kept = kept
        it.entries = it.inTurn(entries.map { e -> it.entry(e.song, e.place) })
    }

    /** Puts the song that was playing back at its [place], or its turn when shuffled, if it is gone from the list. */
    fun keep(song: Song, place: Int) {
        if (indexOf(song.row) >= 0) return
        rows += song.row
        ids += song.id
        read += song.id
        kept = song.row
        entries = entries.toMutableList().apply { add(turn(song.row, place), entry(song, place)) }
    }

    /** Where in [entries] a row belongs that had this [place]. */
    private fun turn(row: String, place: Int): Int {
        val last = if (row == mixed?.row) place else ordered()
        val i = if (seed == null || place <= last) {
            entries.indexOfFirst { it.place >= place }
        } else {
            val rank = rank(seed, row)
            entries.indexOfFirst { it.place > last && it.rank > rank }
        }
        return if (i < 0) entries.size else i
    }

    /** [row], or the one that plays before it when it is gone from the list. Null: it was before the first. */
    fun rowAt(row: String, place: Int): String? = if (indexOf(row) >= 0) row else entries.getOrNull(turn(row, place) - 1)?.song?.row

    /** The row that plays before [row] and is not this song. */
    fun rowBefore(row: String?, trackId: String): String? =
        entries.take(indexOf(row).coerceAtLeast(0)).lastOrNull { it.song.id != trackId }?.song?.row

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
        // The songs before the one it was shuffled at were in order for that round only.
        if (mixed != null) {
            mixed = entries.firstOrNull()?.let { Mark(it.song.row, it.place) }
            entries = inTurn(entries)
        }
    }

    /**
     * The song of [row] with those around it, and its index in that part. Without a row: the first song.
     * One that cannot be played gives way to the next one, unless there is none at all.
     */
    fun around(row: String?, before: Int, after: Int): Pair<List<Song>, Int> {
        if (entries.isEmpty()) return emptyList<Song>() to 0
        val from = indexOf(row).coerceAtLeast(0)
        val i = (from until entries.size).firstOrNull { here(entries[it].song) } ?: entries.indexOfFirst { here(it.song) }.takeIf { it >= 0 } ?: from
        val earlier = last(before, i)
        return earlier + entries[i].song + first(after, i + 1) to earlier.size
    }

    /** What plays after [row], or from the first song on without one. A shuffled list has no order before all of it is read. */
    fun after(row: String?, count: Int): List<Song> {
        val i = indexOf(row)
        return if ((i < 0 && row != null) || (seed != null && more)) emptyList() else first(count, i + 1)
    }

    fun before(row: String?, count: Int): List<Song> = last(count, indexOf(row))

    /** [row] and what plays before it. */
    fun upTo(row: String?, count: Int): List<Song> = last(count, indexOf(row) + 1)

    /** Whether there is more after [row], of which nothing can be played now. */
    fun isCutAfter(row: String?): Boolean = indexOf(row).let { (it >= 0 || row == null) && it < entries.lastIndex } && after(row, 1).isEmpty()

    /** So many of the entries from [from] on. */
    private fun first(count: Int, from: Int): List<Song> =
        entries.listIterator(from.coerceIn(0, entries.size)).asSequence().map { it.song }.filter(here).take(count).toList()

    /** So many of the entries before [to], those nearest to it. */
    private fun last(count: Int, to: Int): List<Song> =
        entries.subList(0, to.coerceIn(0, entries.size)).asReversed().asSequence().map { it.song }.filter(here).take(count).toList().asReversed()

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
