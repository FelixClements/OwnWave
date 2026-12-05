package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.QueueTrack
import java.util.concurrent.ConcurrentHashMap

/**
 * The queue a station page is showing, so Play starts that list instead of fetching a fresh one.
 * The server reshuffles on every queue request, so a second fetch would play different songs.
 * The page puts its list while it is open and removes it when it closes; the player takes it once.
 */
object StationPreviews {
    private val shown = ConcurrentHashMap<String, List<QueueTrack>>()

    fun put(server: Any, stationId: String, tracks: List<QueueTrack>) {
        shown[key(server, stationId)] = tracks
    }

    fun remove(server: Any, stationId: String) {
        shown.remove(key(server, stationId))
    }

    /** The shown list, at most once: later refills fetch fresh tracks. */
    fun take(server: Any, stationId: String): List<QueueTrack>? =
        shown.remove(key(server, stationId))?.takeIf { it.isNotEmpty() }

    private fun key(server: Any, stationId: String) = "$server|$stationId"
}
