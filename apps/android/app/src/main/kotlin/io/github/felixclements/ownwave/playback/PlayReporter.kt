package io.github.felixclements.ownwave.playback

import androidx.media3.common.Player
import io.github.felixclements.ownwave.api.models.Listen
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.math.min

/** What a song is played from: a `from_type` of the API, and its id if it has one. */
data class PlayedFrom(val type: String, val id: String? = null)

/**
 * What the server is told about playback. Pure Kotlin, so it is unit tested without a player.
 *
 * - When a play counts: after 30 s, or half the track if it is shorter (the web player's rule).
 *   Each item is reported once, until another item has been reported.
 * - Listens: one per time a song was played, with the seconds it really made sound. Those come from
 *   a clock and not from the position, so jumps in the song do not count. The web player does the
 *   same (apps/web/src/player/listens.ts).
 */
class PlayReporter(
    private val countsAfterMs: Long = 30_000,
    // Not the wall clock: that one jumps when the phone's time is set.
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var reported: String? = null

    private class Started(val id: UUID, val at: Instant)

    private var song: Pair<String, PlayedFrom>? = null
    private var listen: Started? = null
    private var heardMs = 0L

    /** When the sound came on, while it is on. */
    private var since: Long? = null

    /** Whether a song counts as played at [positionMs], however often it is asked. */
    fun counts(positionMs: Long, durationMs: Long): Boolean =
        positionMs >= if (durationMs > 0) min(countsAfterMs, durationMs / 2) else countsAfterMs

    /** True exactly once per [itemKey], when [positionMs] has passed the threshold. */
    fun shouldReport(itemKey: String, positionMs: Long, durationMs: Long): Boolean {
        if (itemKey == reported) return false
        if (!counts(positionMs, durationMs)) return false
        reported = itemKey
        return true
    }

    /** Lets the same item count again, e.g. when a station is started over. */
    fun reset() {
        reported = null
    }

    /** This song plays now (null: nothing does). Its listen starts with its first sound. */
    fun song(trackId: String?, from: PlayedFrom?) {
        forgetListen()
        song = if (trackId != null && from != null) trackId to from else null
    }

    /** The current song makes a sound from now on, or no longer does (paused, or waiting for data). */
    fun sound(on: Boolean) {
        if (!on) {
            stopClock()
        } else if (song != null && since == null) {
            if (listen == null) listen = Started(UUID.randomUUID(), Instant.ofEpochMilli(now()))
            since = clock()
        }
    }

    /**
     * The listen that ends here, or null when the song was not heard since its last end. If the song
     * goes on after all, that is a new listen.
     */
    fun end(reason: Listen.EndReason): Listen? {
        stopClock()
        val (trackId, from) = song ?: return null
        val started = listen
        val heard = heardMs
        forgetListen()
        if (started == null) return null
        return Listen(
            id = started.id.toString(),
            trackId = trackId,
            startedAt = started.at.atOffset(ZoneOffset.UTC),
            secondsHeard = heard / 1000.0,
            endReason = reason,
            fromType = from.type,
            fromId = from.id,
        )
    }

    private fun stopClock() {
        since?.let { heardMs += clock() - it }
        since = null
    }

    private fun forgetListen() {
        listen = null
        heardMs = 0
        since = null
    }
}

/**
 * How a song ended when the player went to another item, by Media3's reason for it. Next and previous
 * look the same here wherever they come from: the app, the notification, a headset or Android Auto.
 */
fun endReason(@Player.MediaItemTransitionReason transition: Int, wentBack: Boolean): Listen.EndReason = when (transition) {
    Player.MEDIA_ITEM_TRANSITION_REASON_AUTO, Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> Listen.EndReason.FINISHED
    Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> if (wentBack) Listen.EndReason.PREVIOUS else Listen.EndReason.NEXT
    else -> Listen.EndReason.REPLACED // the queue changed
}

/**
 * Tells one play in the queue from another, for [PlayReporter.shouldReport]. With the index, so a
 * small station's track counts again when it plays again. A list has its row for that and a queued
 * song its key. The index changes when songs before it come or go, so ask once for each song that starts.
 */
fun playKey(mediaId: String, index: Int): String =
    if (MediaIds.parseTrack(mediaId)?.let { it.row ?: it.key } != null) mediaId else "$mediaId#$index"
