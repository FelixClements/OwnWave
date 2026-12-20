package io.github.felixclements.ownwave.playback

/**
 * Keeps a station playing without end: decides when to fetch the station queue again and which of
 * the fetched tracks to append. Pure Kotlin, so it is unit tested without a player.
 */
class StationQueue(
    /** A track comes back after this many others, or after all others of a smaller station. */
    private val recentLimit: Int = 50,
    private val refillWhenLeft: Int = 3,
) {
    /** True when the player is [refillWhenLeft] items or fewer from the end of its list. */
    fun needsRefill(currentIndex: Int, itemCount: Int): Boolean =
        itemCount == 0 || itemCount - currentIndex <= refillWhenLeft

    /**
     * The tracks in [fetched] to append to [queued], the track ids in the player, played ones
     * included: in the server's order, without those still to come and the last [recentLimit] played
     * before [currentIndex]. When that leaves nothing, the station is small and plays again.
     */
    fun <T> next(fetched: List<T>, id: (T) -> String, queued: List<String>, currentIndex: Int): List<T> {
        val page = fetched.distinctBy(id)
        val skip = queued.drop((currentIndex - recentLimit).coerceAtLeast(0)).toSet()
        return page.filter { id(it) !in skip }.ifEmpty { again(page, id, queued) }
    }

    /**
     * One more round of a small station: each time the first track of the page that enough others
     * were queued after. One always is: of n tracks, the one queued longest ago has at least n - 1
     * after it. The web player does the same (`again` in apps/web/src/player/engine.ts).
     */
    private fun <T> again(page: List<T>, id: (T) -> String, queued: List<String>): List<T> {
        val others = minOf(recentLimit, page.size - 1)
        val last = HashMap<String, Int>()
        queued.forEachIndexed { i, trackId -> last[trackId] = i }
        val left = page.toMutableList()
        return List(page.size) { n ->
            val at = queued.size + n
            val i = left.indexOfFirst { t -> last[id(t)].let { it == null || at - it > others } }
            left.removeAt(i.coerceAtLeast(0)).also { last[id(it)] = at }
        }
    }
}
