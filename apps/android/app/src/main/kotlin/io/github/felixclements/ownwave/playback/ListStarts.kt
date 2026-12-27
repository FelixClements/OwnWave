package io.github.felixclements.ownwave.playback

/**
 * Hands a list from the page the user tapped to the service. They are in one process, and what goes
 * through a media controller is limited to about 1 MB, which a list of a few thousand songs passes.
 * So the controller sends only a number ([Commands.PLAY_LIST]). The last one counts. Main thread only.
 */
object ListStarts {
    private var last: Pair<Int, ListStart>? = null
    private var count = 0

    fun put(start: ListStart): Int {
        last = ++count to start
        return count
    }

    /** Once, and only what was put last. */
    fun take(token: Int): ListStart? = last?.takeIf { it.first == token }?.second?.also { last = null }
}
