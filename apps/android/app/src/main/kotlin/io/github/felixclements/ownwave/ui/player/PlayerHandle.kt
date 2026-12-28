package io.github.felixclements.ownwave.ui.player

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.felixclements.ownwave.api.models.FeedbackRequest
import io.github.felixclements.ownwave.data.apiCall
import io.github.felixclements.ownwave.playback.ListStart
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.common.AppData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.UUID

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
    private val scope: CoroutineScope,
    val expand: () -> Unit,
) {
    val state: PlayerUiState get() = stateRef.value

    /** Changes twice a second: read it only where it is shown. */
    val positionMs: Long get() = positionRef.value

    /** Like state the user changed here, over what the server last said. */
    private val likes = mutableStateMapOf<String, Boolean>()
    private val bans = mutableStateMapOf<String, Boolean>()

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

    /** The song whose station is on its way. */
    val starting: String? get() = startingRef.value

    /** Plays the station of a song: that song, then songs that sound like it. */
    fun startStation(songId: String) = vm.startStation(songId)

    fun toggle() = vm.togglePlay()
    fun next() = vm.next()
    fun previous() = vm.previous()
    fun seekTo(ms: Long) = vm.seekTo(ms)

    /** Queues a song [from] this list or station, behind the others or as the next one. */
    fun enqueue(song: Song, from: Source, first: Boolean = false) =
        vm.enqueue(song.copy(liked = liked(song.id, song.liked), banned = banned(song.id, song.banned)), from, first)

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

    fun toggleLike(trackId: String, fallback: Boolean = false) {
        if (trackId == currentTrackId()) {
            likes[trackId] = !state.liked
            vm.toggleLike()
            return
        }
        val now = !liked(trackId, fallback)
        likes[trackId] = now
        scope.launch {
            val body = FeedbackRequest(FeedbackRequest.Feedback.LIKE)
            val id = UUID.fromString(trackId)
            apiCall { if (now) app.apis.playback.recordFeedback(id, body) else app.apis.feedback.deleteFeedback(id, body) }
                .onSuccess { vm.likeChanged(trackId, now) }
                .onFailure { likes[trackId] = !now }
        }
    }

    /** Takes a like away, on a page that shows liked songs. */
    suspend fun unlike(trackId: String): Result<Unit?> {
        if (trackId == currentTrackId() && state.liked) {
            vm.toggleLike()
            return Result.success(Unit)
        }
        return apiCall { app.apis.feedback.deleteFeedback(UUID.fromString(trackId), FeedbackRequest(FeedbackRequest.Feedback.LIKE)) }
            .onSuccess {
                likes[trackId] = false
                vm.likeChanged(trackId, false)
            }
    }

    /** Whether lists leave the track out. */
    fun banned(trackId: String, fallback: Boolean): Boolean = bans[trackId] ?: fallback

    /** The track may play again. */
    suspend fun allow(trackId: String): Result<Unit?> =
        apiCall { app.apis.feedback.deleteFeedback(UUID.fromString(trackId), FeedbackRequest(FeedbackRequest.Feedback.BAN)) }.onSuccess {
            bans[trackId] = false
            vm.banChanged(trackId, false)
        }

    /** [allow], from a menu. */
    fun allowAgain(trackId: String) {
        scope.launch {
            allow(trackId).onFailure { say(it.message ?: "Could not allow the song again.") }
            app.invalidate()
        }
    }

    /** Never play the track again, on any station. Skips it when it plays. */
    fun ban(trackId: String, onDone: () -> Unit = {}) {
        if (trackId == currentTrackId()) {
            bans[trackId] = true
            vm.ban()
            onDone()
            return
        }
        scope.launch {
            apiCall { app.apis.playback.recordFeedback(UUID.fromString(trackId), FeedbackRequest(FeedbackRequest.Feedback.BAN)) }
                .onSuccess {
                    bans[trackId] = true
                    vm.banChanged(trackId, true)
                }
            app.invalidate()
            onDone()
        }
    }

    /** "Not in this station". Skips the track when it plays from there, also when the user queued it. */
    fun hide(stationId: String, trackId: String) {
        if (trackId == currentTrackId() && state.current?.from?.let { it.isStation && it.id == stationId } == true) {
            vm.hide()
            return
        }
        scope.launch {
            apiCall {
                app.apis.stations.hideTrack(
                    UUID.fromString(stationId),
                    io.github.felixclements.ownwave.api.models.HideTrackRequest(trackId = trackId),
                )
            }.onSuccess { vm.hidden(stationId, trackId) }.onFailure { say(it.message ?: "Could not take the song off the station.") }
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
