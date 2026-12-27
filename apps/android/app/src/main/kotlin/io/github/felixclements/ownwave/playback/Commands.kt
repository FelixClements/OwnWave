package io.github.felixclements.ownwave.playback

import android.os.Bundle
import androidx.media3.session.SessionCommand

/** Custom session commands for like, ban, hide and lists, shared by the service, the phone UI and (later) Auto. */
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

    val OWN_APP_ONLY = listOf(PLAY_LIST, BAN_CHANGED)

    const val ARG_TOKEN = "token"
    const val ARG_TRACK_ID = "track_id"
    const val ARG_BANNED = "banned"

    /** Session extras: the current track id and whether it is liked. */
    const val EXTRA_TRACK_ID = "track_id"
    const val EXTRA_LIKED = "liked"

    /** More session extras: what plays, for "Playing from" and to mark the row that plays. */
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
