package io.github.felixclements.ownwave.playback

/**
 * The player asks for the next song as soon as it has all of the current one. When the user taps
 * quickly through a list that would be two requests for each song, and the server allows 60 a minute.
 * So the next song of a list waits until the current one is on for [delayMs], as on the web.
 */
class PreloadDelay(
    private val delayMs: Long = 3_000,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    @Volatile private var current: Pair<String, Long>? = null

    /** This song is on now. Null: nothing has to wait. */
    fun current(trackId: String?) {
        current = trackId?.let { it to clock() }
    }

    /** How long a request for [trackId] has to wait. Ask again meanwhile: the song may become the current one. */
    fun waitMs(trackId: String?): Long {
        val (id, since) = current ?: return 0
        return if (id == trackId) 0 else (since + delayMs - clock()).coerceAtLeast(0)
    }
}
