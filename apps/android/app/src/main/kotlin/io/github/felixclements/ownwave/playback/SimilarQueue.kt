package io.github.felixclements.ownwave.playback

/**
 * The songs that follow a list because they sound like it, those that have played too (ADR 0010,
 * rules 22 to 31). They stand behind the list and are not part of it. No song is there twice. Pure
 * Kotlin, so it is unit tested without a player.
 */
class SimilarQueue(songs: List<Song> = emptyList(), beyond: Boolean = false, at: String? = null) {
    var songs = songs
        private set

    /** The list is behind the player, which is in these songs. */
    var beyond = beyond
        private set

    /** The song that plays, or played last. Null when that was banned and none is before it. */
    var at = at
        private set

    /** Those that did not play yet. */
    val toCome: List<Song> get() = if (beyond) songs.drop(index(at) + 1) else songs

    operator fun contains(trackId: String) = index(trackId) >= 0

    /** The player is at this song. */
    fun goTo(trackId: String) {
        beyond = true
        at = trackId
    }

    /** The player is in the list. */
    fun leave() {
        beyond = false
        at = null
    }

    fun add(fresh: List<Song>) {
        songs = songs + fresh
    }

    /** Banned, or the user queued it: then it does not come once more. */
    fun remove(trackId: String) {
        if (at == trackId) at = songs.getOrNull(index(trackId) - 1)?.id
        songs = songs.filter { it.id != trackId }
    }

    fun dropToCome() {
        songs = songs.dropLast(toCome.size)
    }

    /** What played before this song. When it is gone: what played last. */
    fun before(trackId: String?, count: Int): List<Song> {
        val to = if (trackId != null && trackId in this) index(trackId) else index(at) + 1
        return songs.take(to).takeLast(count)
    }

    private fun index(trackId: String?) = if (trackId == null) -1 else songs.indexOfFirst { it.id == trackId }
}

/**
 * Which songs must not come as similar ones: those that are to come, [played] with the last one first,
 * and [ids] of the whole list. The server takes [MAX_LEFT_OUT], so if there are more, the first ones count.
 */
fun leftOut(toCome: List<Song>, played: List<Song>, ids: Iterable<String>): List<String> =
    ((toCome.asSequence() + played.asSequence()).map { it.id } + ids).distinct().take(MAX_LEFT_OUT).toList()

const val MAX_LEFT_OUT = 11_000
