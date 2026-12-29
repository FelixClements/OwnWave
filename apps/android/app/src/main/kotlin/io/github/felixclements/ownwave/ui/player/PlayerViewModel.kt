package io.github.felixclements.ownwave.ui.player

import android.app.Application
import android.content.ComponentName
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionToken
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.artwork.ArtworkUris
import io.github.felixclements.ownwave.data.QueueJson
import io.github.felixclements.ownwave.playback.Commands
import io.github.felixclements.ownwave.playback.ItemExtras
import io.github.felixclements.ownwave.playback.ListStart
import io.github.felixclements.ownwave.playback.ListStarts
import io.github.felixclements.ownwave.playback.MediaIds
import io.github.felixclements.ownwave.playback.PlaybackService
import io.github.felixclements.ownwave.playback.Queued
import io.github.felixclements.ownwave.playback.Repeat
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongStart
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
    val liked: Boolean = false,
    /** Tells queued songs apart, see [Song.key]. */
    val key: String? = null,
    /** What it plays from. */
    val from: Source? = null,
    /** The release it is on, if any. */
    val releaseId: String? = null,
) {
    fun toSong(): Song? = trackId?.let { Song(it, title, artist, album, durationMs, artists, liked, similar = similar, releaseId = releaseId) }
}

data class PlayerUiState(
    val current: TrackUi? = null,
    val isPlaying: Boolean = false,
    val buffering: Boolean = false,
    /** From the player, or from the queue while the server is still transcoding (no length known yet). */
    val durationMs: Long = 0,
    /** False while the stream has no known length: the first play in a new quality streams as it transcodes. */
    val seekable: Boolean = false,
    val liked: Boolean = false,
    /** The songs the user queued, then what the station or list goes on with, and then similar songs. */
    val queued: List<TrackUi> = emptyList(),
    /** Those that the user queued and that wait until the server can be asked. */
    val queuedAway: List<TrackUi> = emptyList(),
    val upNext: List<TrackUi> = emptyList(),
    val similarNext: List<TrackUi> = emptyList(),
    /** What the current song plays from, and its row when that is a list. For a queued song: what it was queued from. */
    val source: Source? = null,
    val row: String? = null,
    /** The user queued the current song. */
    val isQueued: Boolean = false,
    /** The station or list that plays, or the similar songs after it, also while a queued song does. */
    val playing: Source? = null,
    /** More of [playing] is to come than the player has. */
    val more: Boolean = false,
    /** What the similar songs after the list are called, and whether there are none. */
    val similarName: String? = null,
    val noneSimilar: Boolean = false,
    val shuffled: Boolean = false,
    val repeat: Repeat = Repeat.OFF,
    /** The list has ended and waits at its first song. */
    val over: Boolean = false,
) {
    /** The station playing (or loading). */
    val stationId: String? get() = playing?.takeIf { it.isStation }?.id

    /** The list is over, and similar songs play. */
    val beyond: Boolean get() = playing?.isSimilar == true
}

/** Repeat after a tap on its button. A station goes on by itself, so it only repeats one song. */
fun nextRepeat(repeat: Repeat, station: Boolean): Repeat = when {
    repeat == Repeat.ONE -> Repeat.OFF
    repeat == Repeat.OFF && !station -> Repeat.ALL
    else -> Repeat.ONE
}

/** What to tell the user once. A [brief] one confirms what they did. */
data class Message(val text: String, val brief: Boolean = false)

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
    private val _messages = MutableSharedFlow<Message>(extraBufferCapacity = 4)
    val messages: SharedFlow<Message> = _messages.asSharedFlow()

    /** The list that is being read before it can play. */
    private val _loading = MutableStateFlow<ListStart?>(null)
    val loading: StateFlow<ListStart?> = _loading.asStateFlow()

    /** The song or artist whose station is on its way. */
    private val _starting = MutableStateFlow<String?>(null)
    val starting: StateFlow<String?> = _starting.asStateFlow()
    private var start: Any? = null

    private var controller: MediaController? = null
    private val controllerFuture = MediaController.Builder(app, SessionToken(app, ComponentName(app, PlaybackService::class.java)))
        .setListener(
            object : MediaController.Listener {
                override fun onExtrasChanged(controller: MediaController, extras: Bundle) = publish()

                override fun onError(controller: MediaController, sessionError: SessionError) {
                    say(sessionError.message)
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
            if (result == null || result.resultCode < 0) say(result?.sessionError?.message ?: "Could not play this list.")
        }
    }

    /**
     * Makes the station of a song, or takes the one there is, and plays it. What plays goes on until
     * then. Asks once, also when it is pressed twice.
     */
    fun startStation(songId: String) = startStation(songId, Commands.ARG_TRACK_ID)

    /** The same for the station of an artist. Its card says that it starts, and plays. */
    fun startArtistStation(artistId: String) = startStation(artistId, Commands.ARG_ARTIST_ID)

    private fun startStation(of: String, argument: String) {
        val c = controller ?: return
        if (_starting.value == of) return
        val mine = Any()
        start = mine
        _starting.value = of
        val isQuiet = argument == Commands.ARG_ARTIST_ID
        viewModelScope.launch {
            val slow = launch {
                delay(SLOW_MS)
                if (!isQuiet) say("Starting the station…", brief = true)
            }
            val args = Bundle().apply { putString(argument, of) }
            val result = runCatching { c.sendCustomCommand(Commands.START_STATION, args).await() }.getOrNull()
            slow.cancel()
            // Another station was started meanwhile: only that one has something to say.
            if (start !== mine) return@launch
            _starting.value = null
            val how = SongStart.entries.find { it.name == result?.extras?.getString(Commands.ARG_STARTED) }
            when {
                how != null -> if (!isQuiet || how == SongStart.EMPTY) say(started(how, result?.extras?.getString(Commands.ARG_NAME).orEmpty()))
                // Not when something else was started: that is no error.
                result == null || result.resultCode < 0 -> say(result?.sessionError?.message ?: "Could not start the station. Try again.")
            }
        }
    }

    fun say(text: String, brief: Boolean = false) {
        _messages.tryEmit(Message(text, brief))
    }

    private fun send(command: SessionCommand, args: Bundle.() -> Unit = {}) {
        controller?.sendCustomCommand(command, Bundle().apply(args))
    }

    /** Queues a song behind the ones queued before, or as the next one. */
    /** [waits]: it is not on the phone, and the server cannot be asked for it now. */
    fun enqueue(song: Song, from: Source, first: Boolean, waits: Boolean = false) {
        if (controller == null) return
        send(Commands.ENQUEUE) {
            putString(Commands.ARG_SONG, QueueJson.encode(Queued(song, from)))
            putBoolean(Commands.ARG_ON, first)
        }
        if (waits) return say(getApplication<Application>().getString(R.string.offline_queued))
        say(if (first) "Plays next" else "Added to queue", brief = true)
    }

    fun dequeue(key: String) = send(Commands.DEQUEUE) { putString(Commands.ARG_KEY, key) }

    /** Puts a queued song before another one, or last. */
    fun move(key: String, before: String?) = send(Commands.MOVE) {
        putString(Commands.ARG_KEY, key)
        putString(Commands.ARG_BEFORE, before)
    }

    fun clearQueue() = send(Commands.CLEAR_QUEUE)
    fun shuffle(on: Boolean) = send(Commands.SHUFFLE) { putBoolean(Commands.ARG_ON, on) }
    fun repeat(repeat: Repeat) = send(Commands.REPEAT) { putString(Commands.ARG_REPEAT, repeat.name) }

    /** The user liked a song on a page, or no longer does: it may be queued. */
    fun likeChanged(trackId: String, liked: Boolean) = send(Commands.LIKE_CHANGED) {
        putString(Commands.ARG_TRACK_ID, trackId)
        putBoolean(Commands.ARG_ON, liked)
    }

    /** The user took a song off a station on a page: the player leaves it out too. */
    fun hidden(stationId: String, trackId: String) = send(Commands.HIDDEN) {
        putString(Commands.ARG_STATION_ID, stationId)
        putString(Commands.ARG_TRACK_ID, trackId)
    }

    /** The user banned a song on a page or allowed it again: a list leaves it out, or has it again. */
    fun banChanged(trackId: String, banned: Boolean) = send(Commands.BAN_CHANGED) {
        putString(Commands.ARG_TRACK_ID, trackId)
        putBoolean(Commands.ARG_BANNED, banned)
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
        val shown = Commands.source(extras)
        // A station that loads is the current item until its songs are here.
        val loading = item?.mediaId?.let(MediaIds::parseStation)?.let(Source::station)
        val fresh = extras.getString(Commands.EXTRA_TRACK_ID) == trackId
        val (from, source, playing) = origins(ref, item?.mediaMetadata?.extras?.let(ItemExtras::from), shown, fresh)
        val next = c.currentMediaItemIndex + 1
        val following = (next until c.mediaItemCount).firstOrNull { MediaIds.parseTrack(c.getMediaItemAt(it).mediaId)?.key == null } ?: c.mediaItemCount
        val (similar, upNext) = (following until minOf(c.mediaItemCount, following + UP_NEXT_COUNT)).map { c.getMediaItemAt(it) }
            .partition { MediaIds.parseTrack(it.mediaId)?.isSimilar == true }
        _positionMs.value = c.currentPosition
        _state.value = PlayerUiState(
            current = item?.takeIf { trackId != null }?.toUi(from),
            isPlaying = c.isPlaying,
            buffering = c.playbackState == Player.STATE_BUFFERING,
            durationMs = c.duration.takeIf { it != C.TIME_UNSET } ?: item?.mediaMetadata?.durationMs ?: 0,
            seekable = c.isCurrentMediaItemSeekable && c.duration != C.TIME_UNSET,
            liked = trackId != null && fresh && extras.getBoolean(Commands.EXTRA_LIKED),
            source = source,
            row = ref?.row,
            isQueued = ref?.key != null,
            playing = loading ?: playing,
            more = extras.getBoolean(Commands.EXTRA_MORE),
            similarName = extras.getString(Commands.EXTRA_SIMILAR),
            noneSimilar = extras.getBoolean(Commands.EXTRA_NONE_SIMILAR),
            shuffled = extras.getBoolean(Commands.EXTRA_SHUFFLED),
            repeat = Repeat.entries.find { it.name == extras.getString(Commands.EXTRA_REPEAT) } ?: Repeat.OFF,
            over = extras.getBoolean(Commands.EXTRA_OVER),
            queued = (next until following).map { c.getMediaItemAt(it).toUi() },
            queuedAway = extras.getString(Commands.EXTRA_AWAY)?.let(QueueJson::decodeList).orEmpty().map { it.toUi() },
            upNext = upNext.map { it.toUi(origin(MediaIds.parseTrack(it.mediaId), null, shown)) },
            similarNext = similar.map { it.toUi() },
        )
    }

    private fun Queued.toUi() = TrackUi(
        MediaIds.track(song, from), song.title, song.artist, ArtworkUris.track(song.id)?.toUri(), song.id, song.album, song.durationMs, song.artists, song.similar, song.liked, song.key, from, song.releaseId,
    )

    private fun MediaItem.toUi(from: Source? = null) = TrackUi(
        mediaId = mediaId,
        title = mediaMetadata.title?.toString().orEmpty(),
        artist = mediaMetadata.artist?.toString(),
        artworkUri = mediaMetadata.artworkUri,
        trackId = MediaIds.parseTrack(mediaId)?.trackId,
        album = mediaMetadata.albumTitle?.toString(),
        durationMs = mediaMetadata.durationMs,
        artists = ItemExtras.artists(mediaMetadata.extras),
        similar = ItemExtras.similar(mediaMetadata.extras),
        liked = ItemExtras.liked(mediaMetadata.extras),
        key = MediaIds.parseTrack(mediaId)?.key,
        from = ItemExtras.from(mediaMetadata.extras) ?: from,
        releaseId = ItemExtras.releaseId(mediaMetadata.extras),
    )

    override fun onCleared() {
        MediaController.releaseFuture(controllerFuture)
        controller = null
    }

    private companion object {
        const val POSITION_POLL_MS = 500L
        const val UP_NEXT_COUNT = 100

        /** An answer that takes longer needs a word. */
        const val SLOW_MS = 700L
    }
}
