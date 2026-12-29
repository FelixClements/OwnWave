package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.playback.Song

/** When a song had its turn on a downloaded station. [played]: it counted as played, and was not only skipped. */
data class Turn(val at: Long, val played: Boolean)

/** Which songs a downloaded station keeps, and in what order it plays them without the server (ADR 0014). */
object StationOrder {
    /**
     * The [most] songs to keep from now on: those of [kept] that were not played yet, in the order they
     * have, then new ones of the [answer] of the server, and then the played ones, longest ago first. So
     * no more songs are exchanged than were played or left the station (for which [stays] is false), and
     * a station with fewer songs than [most] keeps all of them.
     */
    fun fresh(kept: List<String>, turns: Map<String, Turn>, answer: List<String>, most: Int, stays: (String) -> Boolean = { true }): List<String> {
        val known = kept.toHashSet()
        val (played, unplayed) = kept.filter(stays).partition { turns[it]?.played == true }
        return (unplayed + answer.filter { it !in known } + played.sortedBy { turns.getValue(it).at }).distinct().take(most)
    }

    /**
     * Songs that had no turn yet come first, in the order they have, and then those that had it longest
     * ago. Within both, songs of one artist are kept apart as the server does, also from what was heard last.
     */
    fun offline(songs: List<Song>, turns: Map<String, Turn>): List<Song> {
        val (heard, unheard) = songs.partition { it.id in turns }
        val byTurn = heard.sortedBy { turns.getValue(it.id).at }
        val last = byTurn.takeLast(GAP)
        val first = spread(last, unheard)
        return first + spread((last + first).takeLast(GAP), byTurn)
    }

    /** As `spread` in `internal/stations/order.go`: the first song that is not of an artist of the last ones, but before it one of an artist whose songs only just fit. */
    private fun spread(before: List<Song>, songs: List<Song>): List<Song> {
        val left = HashMap<String, Int>()
        songs.forEach { song -> song.credits().forEach { left[it] = (left[it] ?: 0) + 1 } }
        val most = left.values.maxOrNull() ?: 0
        // An artist with many of the songs: as far apart as all of theirs fit.
        val gap = (GAP downTo 0).first { (most - 1) * (it + 1) + 1 <= songs.size }
        if (gap == 0) return songs
        val rest = songs.toMutableList()
        val recent = ArrayDeque(before.takeLast(gap).map { it.credits() })
        return List(songs.size) {
            val free = rest.indices.filter { i -> rest[i].credits().none { artist -> recent.any { artist in it } } }
            val tight = free.firstOrNull { i -> rest[i].credits().any { (left.getValue(it) - 1) * (gap + 1) + 1 >= rest.size } }
            val song = rest.removeAt(tight ?: free.firstOrNull() ?: 0)
            val credits = song.credits()
            credits.forEach { left[it] = left.getValue(it) - 1 }
            recent += credits
            if (recent.size > gap) recent.removeFirst()
            song
        }
    }

    private fun Song.credits(): Set<String> =
        artists.mapTo(HashSet()) { it.id }.ifEmpty { listOfNotNull(artist?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }).toSet() }

    /** `artistGap` of the server. */
    private const val GAP = 3
}
