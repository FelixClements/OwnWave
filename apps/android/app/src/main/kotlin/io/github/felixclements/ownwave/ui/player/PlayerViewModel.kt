package io.github.felixclements.ownwave.ui.player

import android.app.Application
import android.content.ComponentName
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.session.MediaController
import androidx.media3.session.SessionError
import androidx.media3.session.SessionToken
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.playback.Commands
import io.github.felixclements.ownwave.playback.ItemExtras
import io.github.felixclements.ownwave.playback.ListStart
import io.github.felixclements.ownwave.playback.ListStarts
import io.github.felixclements.ownwave.playback.MediaIds
import io.github.felixclements.ownwave.playback.PlaybackService
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch

data class TrackUi(
    val mediaId: String,
    val title: String,
    val artist: String?,
    val artworkUri: Uri?,
    val trackId: String? = null,
    val album: String? = null,
    val durationMs: Long? = null,
    /** The credited artists; empty when not known: then [artist] is shown. */
    val artists: List<CreditedArtist> = emptyList(),
    /** A similar song of an artist station. */
    val similar: Boolean = false,
)

data class PlayerUiState(
    val current: TrackUi? = null,
    val isPlaying: Boolean = false,
    val buffering: Boolean = false,
    /** From the player, or from the queue while the server is still transcoding (no length known yet). */
    val durationMs: Long = 0,
    /** False while the stream has no known length: the first play in a new quality streams as it transcodes. */
    val seekable: Boolean = false,
    val liked: Boolean = false,
    val upNext: List<TrackUi> = emptyList(),
    /** The station playing (or loading), from the current item's media id. */
    val stationId: String? = null,
    /** What the current song plays from, and its row when that is a list. */
    val source: Source? = null,
    val row: String? = null,
)

/**
 * The phone UI's view of [PlaybackService], through a MediaController. The UI never owns a player,
 * so the notification, Bluetooth and the app always agree.
 */
@OptIn(UnstableApi::class)
class PlayerViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    /** Apart from [state], so that only what shows the position is drawn again while a song plays. */
    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    /** Why something did not play, or stopped, to show once. */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    /** The list that is being read before it can play. */
    private val _loading = MutableStateFlow<ListStart?>(null)
    val loading: StateFlow<ListStart?> = _loading.asStateFlow()

    private var controller: MediaController? = null
    private val controllerFuture = MediaController.Builder(app, SessionToken(app, ComponentName(app, PlaybackService::class.java)))
        .setListener(
            object : MediaController.Listener {
                override fun onExtrasChanged(controller: MediaController, extras: Bundle) = publish()

                override fun onError(controller: MediaController, sessionError: SessionError) {
                    _messages.tryEmit(sessionError.message)
                }
            },
        )
        .buildAsync()

    init {
        viewModelScope.launch {
            val c = runCatching { controllerFuture.await() }.getOrNull() ?: return@launch
            controller = c
            c.addListener(
                object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) = publish()
                },
            )
            publish()
            // The position is not an event; poll it while something plays.
            while (true) {
                if (c.isPlaying) _positionMs.value = c.currentPosition
                delay(POSITION_POLL_MS)
            }
        }
    }

    fun play(stationId: String, name: String) {
        val c = controller ?: return
        c.setMediaItem(
            MediaItem.Builder()
                .setMediaId(MediaIds.station(stationId))
                .setMediaMetadata(MediaMetadata.Builder().setTitle(name).setStation(name).build())
                .build(),
        )
        c.prepare()
        c.play()
    }

    /** Plays a list. The songs themselves do not go through the controller, see [ListStarts]. */
    fun playList(start: ListStart) {
        val c = controller ?: return
        val args = Bundle().apply { putInt(Commands.ARG_TOKEN, ListStarts.put(start)) }
        _loading.value = start
        viewModelScope.launch {
            val result = runCatching { c.sendCustomCommand(Commands.PLAY_LIST, args).await() }.getOrNull()
            if (_loading.value === start) _loading.value = null
            // Not when something else was started meanwhile: that is no error.
            if (result == null || result.resultCode < 0) _messages.tryEmit(result?.sessionError?.message ?: "Could not play this list.")
        }
    }

    /** The user banned a song on a page or allowed it again: a list leaves it out, or has it again. */
    fun banChanged(trackId: String, banned: Boolean) {
        val args = Bundle().apply {
            putString(Commands.ARG_TRACK_ID, trackId)
            putBoolean(Commands.ARG_BANNED, banned)
        }
        controller?.sendCustomCommand(Commands.BAN_CHANGED, args)
    }

    fun togglePlay() {
        val c = controller ?: return
        Util.handlePlayPauseButtonAction(c)
    }

    fun next() {
        controller?.seekToNextMediaItem()
    }

    /** Back to the start of the track, or to the one before when near its start. */
    fun previous() {
        controller?.seekToPrevious()
    }

    fun seekTo(positionMs: Long) {
        controller?.seekTo(positionMs)
        _positionMs.value = positionMs
    }

    fun toggleLike() {
        controller?.sendCustomCommand(Commands.LIKE, Bundle.EMPTY)
    }

    fun ban() {
        controller?.sendCustomCommand(Commands.BAN, Bundle.EMPTY)
    }

    /** "Not in this station": the server stops queueing the current track here, and it skips. */
    fun hide() {
        controller?.sendCustomCommand(Commands.HIDE, Bundle.EMPTY)
    }

    private fun publish() {
        val c = controller ?: return
        val item = c.currentMediaItem
        val ref = item?.mediaId?.let(MediaIds::parseTrack)
        val trackId = ref?.trackId
        val extras = c.sessionExtras
        val index = c.currentMediaItemIndex
        _positionMs.value = c.currentPosition
        _state.value = PlayerUiState(
            current = item?.takeIf { trackId != null }?.toUi(),
            isPlaying = c.isPlaying,
            buffering = c.playbackState == Player.STATE_BUFFERING,
            durationMs = c.duration.takeIf { it != C.TIME_UNSET } ?: item?.mediaMetadata?.durationMs ?: 0,
            seekable = c.isCurrentMediaItemSeekable && c.duration != C.TIME_UNSET,
            liked = trackId != null && extras.getString(Commands.EXTRA_TRACK_ID) == trackId &&
                extras.getBoolean(Commands.EXTRA_LIKED),
            stationId = ref?.stationId ?: item?.mediaId?.let(MediaIds::parseStation),
            source = ref?.from?.let { from -> Commands.source(extras)?.takeIf { it.type == from.type && it.id == from.id } ?: Source(from.type, from.id) },
            row = ref?.row,
            upNext = (index + 1 until minOf(c.mediaItemCount, index + 1 + UP_NEXT_COUNT)).map { c.getMediaItemAt(it).toUi() },
        )
    }

    private fun MediaItem.toUi() = TrackUi(
        mediaId = mediaId,
        title = mediaMetadata.title?.toString().orEmpty(),
        artist = mediaMetadata.artist?.toString(),
        artworkUri = mediaMetadata.artworkUri,
        trackId = MediaIds.parseTrack(mediaId)?.trackId,
        album = mediaMetadata.albumTitle?.toString(),
        durationMs = mediaMetadata.durationMs,
        artists = ItemExtras.artists(mediaMetadata.extras),
        similar = ItemExtras.similar(mediaMetadata.extras),
    )

    override fun onCleared() {
        MediaController.releaseFuture(controllerFuture)
        controller = null
    }

    private companion object {
        const val POSITION_POLL_MS = 500L
        const val UP_NEXT_COUNT = 100
    }
}
