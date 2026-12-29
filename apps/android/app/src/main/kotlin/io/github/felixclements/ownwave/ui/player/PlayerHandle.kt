package io.github.felixclements.ownwave.ui.player

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.felixclements.ownwave.outbox.Answered
import io.github.felixclements.ownwave.outbox.Choices
import io.github.felixclements.ownwave.outbox.Outbox
import io.github.felixclements.ownwave.outbox.Report
import io.github.felixclements.ownwave.outbox.Report.What
import io.github.felixclements.ownwave.outbox.owner
import io.github.felixclements.ownwave.playback.ListStart
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.common.AppData

/**
 * What pages need from the player (the web's `usePlayer()`): what plays, play a station or a list,
 * change the queue, and like, ban or hide any track, not only the current one.
 */
class PlayerHandle(
    private val vm: PlayerViewModel,
    private val stateRef: State<PlayerUiState>,
    private val positionRef: State<Long>,
    private val loadingRef: State<ListStart?>,
    private val startingRef: State<String?>,
    private val app: AppData,
    private val outbox: Outbox,
    val expand: () -> Unit,
) {
    val state: PlayerUiState get() = stateRef.value

    /** Changes twice a second: read it only where it is shown. */
    val positionMs: Long get() = positionRef.value

    /** Like state the user changed here, over what the server last said. */
    private val likes = mutableStateMapOf<String, Boolean>()
    private val bans = mutableStateMapOf<String, Boolean>()

    /** By station and song. */
    private val hides = mutableStateMapOf<Pair<String, String>, Boolean>()

    fun isActive(stationId: String) = state.stationId == stationId

    fun isPlaying(stationId: String) = isActive(stationId) && state.isPlaying

    /** Plays the station, or pauses and resumes it when it already plays. */
    fun playOrToggle(stationId: String, name: String) {
        if (isActive(stationId)) vm.togglePlay() else vm.play(stationId, name)
    }

    /** Plays the station; one that already plays keeps its queue. */
    fun play(stationId: String, name: String) {
        if (!isPlaying(stationId)) playOrToggle(stationId, name)
    }

    fun isActive(source: Source) = source.samePage(state.playing)

    /** The play button of a list, or of one of its rows: see [playsOn]. */
    fun playOrToggle(list: SongList) {
        if (playsOn(list.source, state)) toggle() else playList(list)
    }

    /** Plays a list from the row [from], or from its first song, or [shuffle]s all of it. */
    fun playList(list: SongList, from: String? = null, shuffle: Boolean = false) = vm.playList(ListStart(list, from, shuffle))

    /** Whether the whole of this list is being read, to shuffle it. */
    fun isShuffling(source: Source) = loadingRef.value.let { it != null && it.shuffle && source.samePage(it.list.source) }

    /** The song or artist whose station is on its way. */
    val starting: String? get() = startingRef.value

    /** Plays the station of a song: that song, then songs that sound like it. */
    fun startStation(songId: String) = vm.startStation(songId)

    /** Makes the station of an artist and plays it, also when the page is left meanwhile. */
    fun startArtistStation(artistId: String) = vm.startArtistStation(artistId)

    fun toggle() = vm.togglePlay()
    fun next() = vm.next()
    fun previous() = vm.previous()
    fun seekTo(ms: Long) = vm.seekTo(ms)

    /** Queues a song [from] this list or station, behind the others or as the next one. */
    fun enqueue(song: Song, from: Source, first: Boolean = false, waits: Boolean = false) =
        vm.enqueue(song.copy(liked = liked(song.id, song.liked), banned = banned(song.id, song.banned)), from, first, waits)

    fun dequeue(key: String) = vm.dequeue(key)
    fun move(key: String, before: String?) = vm.move(key, before)
    fun clearQueue() = vm.clearQueue()
    fun toggleShuffle() = vm.shuffle(!state.shuffled)
    fun nextRepeat() = vm.repeat(nextRepeat(state.repeat, station = state.stationId != null))

    /** Tells the user what went wrong, whatever page they are on. */
    fun say(text: String) = vm.say(text)

    private fun currentTrackId() = state.current?.trackId

    fun liked(trackId: String, fallback: Boolean = false): Boolean =
        if (trackId == currentTrackId()) state.liked else likes[trackId] ?: fallback

    fun toggleLike(trackId: String, fallback: Boolean = false) = like(trackId, !liked(trackId, fallback))

    /** Takes a like away, on a page that shows liked songs. */
    fun unlike(trackId: String) = like(trackId, false)

    private fun like(trackId: String, on: Boolean) {
        likes[trackId] = on
        if (trackId == currentTrackId() && state.liked != on) return vm.toggleLike()
        tell(What.LIKE, trackId, on)
        vm.likeChanged(trackId, on)
    }

    /** Whether lists leave the track out. */
    fun banned(trackId: String, fallback: Boolean): Boolean = bans[trackId] ?: fallback

    /** The track may play again. */
    fun allow(trackId: String) {
        bans[trackId] = false
        tell(What.BAN, trackId, false)
        vm.banChanged(trackId, false)
    }

    /** Never play the track again, on any station. Skips it when it plays. */
    fun ban(trackId: String) {
        bans[trackId] = true
        if (trackId == currentTrackId()) return vm.ban()
        tell(What.BAN, trackId, true)
        vm.banChanged(trackId, true)
    }

    /** Whether the station leaves the track out. */
    fun hidden(stationId: String, trackId: String, fallback: Boolean): Boolean = hides[stationId to trackId] ?: fallback

    /** "Not in this station". Skips the track when it plays from there, also when the user queued it. */
    fun hide(stationId: String, trackId: String) {
        hides[stationId to trackId] = true
        if (trackId == currentTrackId() && state.current?.from?.let { it.isStation && it.id == stationId } == true) return vm.hide()
        tell(What.HIDE, trackId, true, stationId)
        vm.hidden(stationId, trackId)
    }

    /** Back in the station. */
    fun bringBack(stationId: String, trackId: String) {
        hides[stationId to trackId] = false
        tell(What.HIDE, trackId, false, stationId)
    }

    private fun tell(what: What, trackId: String, on: Boolean, stationId: String? = null) =
        outbox.add(app.session, Report.Switch(what, trackId, on, stationId))

    /** What waits for the server, also from the notification, a headset or before the app was started. */
    fun chosen(choices: Choices) {
        likes += choices.likes
        bans += choices.bans
        hides += choices.hides
    }

    /** The pages show songs that the server has banned or hidden since. */
    private var isStale = false

    /** The server has the last word. The pages read again what it says about a ban, and after it refused something. */
    fun answered(answer: Answered) {
        val switch = answer.report as? Report.Switch ?: return
        if (answer.owner != app.session.owner) return
        val on = switch.on == answer.accepted
        when (switch.what) {
            What.LIKE -> likes[switch.trackId] = on
            What.BAN -> bans[switch.trackId] = on
            What.HIDE -> hides[switch.stationId.orEmpty() to switch.trackId] = on
        }
        // The user can have changed it again since.
        chosen(outbox.choices.value)
        if (!answer.accepted) vm.say("Your server did not take that. The song may be gone from the library.")
        if (!answer.accepted || switch.what != What.LIKE) isStale = true
        // Many can wait after a time without the server: the pages read again after the last one.
        val more = outbox.entries.value.any { it.owner == answer.owner && (it.report as? Report.Switch)?.what in setOf(What.BAN, What.HIDE) }
        if (isStale && !more) {
            isStale = false
            app.invalidate()
        }
    }
}

/**
 * Whether Play on the page of this list pauses what plays, or goes on with it, and does not start the
 * list. One that is over starts anew, with what the page shows now (ADR 0010).
 */
fun playsOn(source: Source, state: PlayerUiState): Boolean = source.samePage(state.playing) && !state.over

/**
 * The one row of a list to mark as playing: the row that plays when it is this list's, else the first
 * with the song.
 */
fun playingRow(list: SongList, state: PlayerUiState): String? {
    val same = list.songs.filter { it.id == state.current?.trackId }
    val own = if (list.source.samePage(state.source)) same.find { it.row == state.row } else null
    return (own ?: same.firstOrNull())?.row
}

val LocalPlayer = staticCompositionLocalOf<PlayerHandle> { error("No PlayerHandle") }
