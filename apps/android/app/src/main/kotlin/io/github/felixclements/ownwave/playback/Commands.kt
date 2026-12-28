package io.github.felixclements.ownwave.playback

import android.os.Bundle
import androidx.media3.session.SessionCommand

/** Custom session commands for like, ban, hide, lists and the queue, shared by the service, the phone UI and (later) Auto. */
object Commands {
    const val ACTION_LIKE = "io.github.felixclements.ownwave.LIKE"
    const val ACTION_BAN = "io.github.felixclements.ownwave.BAN"
    const val ACTION_HIDE = "io.github.felixclements.ownwave.HIDE"

    val LIKE = SessionCommand(ACTION_LIKE, Bundle.EMPTY)
    val BAN = SessionCommand(ACTION_BAN, Bundle.EMPTY)

    /** Takes the current track off the station it plays from (not other stations), and skips it. */
    val HIDE = SessionCommand(ACTION_HIDE, Bundle.EMPTY)

    /**
     * Only for this app itself, not for car hosts or the system (`ControllerAccess.isOwnApp`). Plays
     * the list that was put in [ListStarts] with the number [ARG_TOKEN]. Its result comes when the
     * list plays, or could not be loaded.
     */
    val PLAY_LIST = SessionCommand("io.github.felixclements.ownwave.PLAY_LIST", Bundle.EMPTY)

    /** Only for this app itself: the user banned [ARG_TRACK_ID] on a page ([ARG_BANNED]), or allowed it again. */
    val BAN_CHANGED = SessionCommand("io.github.felixclements.ownwave.BAN_CHANGED", Bundle.EMPTY)

    /** Only for this app itself: the user took [ARG_TRACK_ID] off the station [ARG_STATION_ID] on a page. */
    val HIDDEN = SessionCommand("io.github.felixclements.ownwave.HIDDEN", Bundle.EMPTY)

    /** Only for this app itself: the user liked [ARG_TRACK_ID] on a page ([ARG_ON]), or no longer does. */
    val LIKE_CHANGED = SessionCommand("io.github.felixclements.ownwave.LIKE_CHANGED", Bundle.EMPTY)

    /*
     * The queue, only for this app itself: other apps must not be able to change what the user hears
     * next. A queued song is named by its key ([ARG_KEY]), because its place can have changed since the
     * user saw it.
     */

    /** Queues [ARG_SONG] (a `QueueJson`) last, or as the next song ([ARG_ON]). */
    val ENQUEUE = SessionCommand("io.github.felixclements.ownwave.ENQUEUE", Bundle.EMPTY)
    val DEQUEUE = SessionCommand("io.github.felixclements.ownwave.DEQUEUE", Bundle.EMPTY)

    /** Puts a queued song before another one ([ARG_BEFORE]), or last without that. */
    val MOVE = SessionCommand("io.github.felixclements.ownwave.MOVE", Bundle.EMPTY)
    val CLEAR_QUEUE = SessionCommand("io.github.felixclements.ownwave.CLEAR_QUEUE", Bundle.EMPTY)

    /** On or off ([ARG_ON]). Not the player's own shuffle, which would mix only the part it holds. */
    val SHUFFLE = SessionCommand("io.github.felixclements.ownwave.SHUFFLE", Bundle.EMPTY)

    /** A [Repeat] by name ([ARG_REPEAT]). Not the player's own repeat, for the same reason. */
    val REPEAT = SessionCommand("io.github.felixclements.ownwave.REPEAT", Bundle.EMPTY)

    val OWN_APP_ONLY = listOf(PLAY_LIST, BAN_CHANGED, HIDDEN, LIKE_CHANGED, ENQUEUE, DEQUEUE, MOVE, CLEAR_QUEUE, SHUFFLE, REPEAT)

    const val ARG_TOKEN = "token"
    const val ARG_TRACK_ID = "track_id"
    const val ARG_BANNED = "banned"
    const val ARG_STATION_ID = "station_id"
    const val ARG_ON = "on"
    const val ARG_SONG = "song"
    const val ARG_KEY = "key"
    const val ARG_BEFORE = "before"
    const val ARG_REPEAT = "repeat"

    /** Session extras: the current track id and whether it is liked. */
    const val EXTRA_TRACK_ID = "track_id"
    const val EXTRA_LIKED = "liked"

    /** Session extras: shuffle, and repeat by name. */
    const val EXTRA_SHUFFLED = "shuffled"
    const val EXTRA_REPEAT = "repeat"

    /** Session extras: the list has ended and waits at its first song, see [PlaybackQueue.over]. */
    const val EXTRA_OVER = "over"

    /** More session extras: the station or list that plays, for "Playing from" and to mark the row that plays. */
    fun Bundle.putSource(source: Source) {
        putString("source_type", source.type)
        putString("source_id", source.id)
        putString("source_name", source.name)
        putString("source_query", source.query)
        putBoolean("source_recent", source.recent)
    }

    fun source(extras: Bundle): Source? = extras.getString("source_type")?.let {
        Source(it, extras.getString("source_id"), extras.getString("source_name").orEmpty(), extras.getString("source_query").orEmpty(), extras.getBoolean("source_recent"))
    }
}
