package io.github.felixclements.ownwave.ui.player

import io.github.felixclements.ownwave.playback.MediaIds
import io.github.felixclements.ownwave.playback.Repeat
import io.github.felixclements.ownwave.playback.SongStart
import io.github.felixclements.ownwave.playback.Source

/** What the current song is from, what the page says it plays from, and what plays around it. */
data class Origin(val from: Source?, val source: Source?, val playing: Source?)

/**
 * What a song in the player is from: its [own] source when it has one, as queued and similar songs do,
 * else what its media id says, with the name that what is [shown] has for it.
 */
fun origin(ref: MediaIds.TrackRef?, own: Source?, shown: Source?): Source? = own ?: ref?.from?.let { from ->
    listOfNotNull(shown, shown?.after).find { it.type == from.type && it.id == from.id } ?: Source(from.type, from.id)
}

/**
 * [shown] is what the service says that plays. It can come a moment after the song, and then still be
 * about the one before: only when it is [fresh] does a song play on in another station.
 */
fun origins(ref: MediaIds.TrackRef?, own: Source?, shown: Source?, fresh: Boolean): Origin {
    val from = origin(ref, own, shown)
    if (ref?.key != null) return Origin(from, from, shown)
    val source = shown?.takeIf { it.isStation && fresh && ref != null } ?: from
    return Origin(from, source, source)
}

/** What the page says about the similar songs after a list, or null when it shows them. */
fun afterList(state: PlayerUiState, playOn: Boolean): String? = when {
    !playOn -> if (state.beyond) "Playback stops after this song." else "Playback stops when the list ends."
    state.repeat == Repeat.ALL || (state.repeat == Repeat.ONE && !state.beyond) -> "Not while repeat is on."
    state.similarNext.isNotEmpty() -> null
    state.noneSimilar -> if (state.beyond) "No more similar songs were found." else "No similar songs were found."
    state.beyond -> "More load as you listen."
    state.more -> "They follow when the list ends."
    else -> "They load while the last song plays."
}

/** Why the station or list has no next song to show, or null when that needs no word. */
fun noNext(state: PlayerUiState): String? = when {
    state.upNext.isNotEmpty() || state.beyond || (state.queued.isNotEmpty() && !state.more) -> null
    state.more -> "More tracks load as you listen."
    state.playing?.isStation == false -> "This is the last song of the list."
    else -> "This is the last song."
}

/** What to tell the user after [how] the station [name] of a song started. */
fun started(how: SongStart, name: String): String = when (how) {
    SongStart.STARTED -> "Started the station “$name”"
    SongStart.PLAYS_ON -> "Started the station “$name”. This song plays on."
    SongStart.PLAYING -> "The station “$name” plays already"
    SongStart.EMPTY -> "The station “$name” has nothing to play: you banned or hid all of its songs"
}
