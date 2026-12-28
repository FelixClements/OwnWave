package io.github.felixclements.ownwave.ui.player

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.felixclements.ownwave.playback.Repeat
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.common.Art
import io.github.felixclements.ownwave.ui.common.ArtistLinks
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.OwIconButton
import io.github.felixclements.ownwave.ui.common.SongMenu
import io.github.felixclements.ownwave.ui.common.SongMenuTarget
import io.github.felixclements.ownwave.ui.common.rememberArtColor
import io.github.felixclements.ownwave.ui.common.rememberStations
import io.github.felixclements.ownwave.ui.route
import io.github.felixclements.ownwave.ui.theme.Ow

/** The track's cover over HTTP when it has an id, else whatever the player has. */
@Composable
internal fun TrackUi.cover(): String? = trackId?.let { LocalAppData.current.trackCover(it) } ?: artworkUri?.toString()

/** Phone mini player above the bottom nav. Tapping it opens [NowPlaying]. */
@Composable
fun MiniPlayer(modifier: Modifier = Modifier) {
    val player = LocalPlayer.current
    val state = player.state
    val track = state.current ?: return
    Box(
        modifier
            .padding(horizontal = 4.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(Ow.Raised),
    ) {
        Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).heightIn(min = 56.dp)) {
                // The button lies under the text, so the artist links are not inside it.
                Box(Modifier.matchParentSize().clickable(role = Role.Button, onClick = player.expand).semantics { contentDescription = "Open now playing" })
                Row(Modifier.padding(start = 8.dp, top = 8.dp)) {
                    Art(track.cover(), track.album ?: track.title, Modifier.size(40.dp))
                    Column(Modifier.padding(start = 12.dp)) {
                        Text(track.title, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        // The names reach down to the edge of the bar, to be easier to hit.
                        ArtistLinks(track.artists, track.artist, fontSize = 12.sp, linkPadding = PaddingValues(bottom = 6.dp))
                    }
                }
            }
            LikeButton(state.liked, onClick = { track.trackId?.let { player.toggleLike(it) } }, small = true)
            OwIconButton(
                if (state.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                if (state.isPlaying) "Pause" else "Play",
                player::toggle,
                tint = Ow.Ink,
                iconSize = 24.dp,
            )
        }
        Progress(player, Modifier.align(Alignment.BottomStart).padding(horizontal = 8.dp))
    }
}

/** On its own, so the bar is all that is drawn again when the position changes. */
@Composable
private fun Progress(player: PlayerHandle, modifier: Modifier) {
    val duration = player.state.durationMs
    val progress = if (duration > 0) (player.positionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f
    Box(modifier.fillMaxWidth().height(2.dp).background(Color.White.copy(alpha = 0.2f))) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(progress).background(Ow.Ink))
    }
}

@Composable
private fun LikeButton(liked: Boolean, onClick: () -> Unit, small: Boolean = false) {
    OwIconButton(
        if (liked) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
        if (liked) "Unlike" else "Like",
        onClick,
        active = liked,
        size = if (small) 32.dp else 40.dp,
        iconSize = 18.dp,
    )
}

private fun playingFrom(source: Source?) = when (source?.type) {
    Source.ARTIST -> "PLAYING FROM ARTIST"
    Source.RELEASE -> "PLAYING FROM RELEASE"
    Source.PLAYLIST -> "PLAYING FROM PLAYLIST"
    Source.PERSONAL_PLAYLIST -> "PLAYING FROM YOUR PLAYLIST"
    Source.LIKED, Source.LIBRARY -> "PLAYING FROM YOUR LIBRARY"
    Source.SEARCH -> "PLAYING FROM SEARCH"
    Source.SIMILAR -> "PLAYING SIMILAR SONGS"
    else -> "PLAYING FROM STATION"
}

/** What the song plays from, which opens its page. For a queued song that is what it was queued from. */
@Composable
private fun PlayingFrom(state: PlayerUiState, names: Map<String, String>, onClose: () -> Unit, modifier: Modifier) {
    val nav = LocalNavigator.current
    val source = state.source
    val page = source?.route()
    Column(
        modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(enabled = page != null, role = Role.Button, onClickLabel = "open") {
                onClose()
                page?.let(nav::push)
            }
            .heightIn(min = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            if (state.isQueued) "YOU QUEUED THIS FROM" else playingFrom(source),
            fontSize = 11.sp,
            letterSpacing = 1.6.sp,
            color = Ow.Ink.copy(alpha = 0.7f),
            textAlign = TextAlign.Center,
        )
        Text(
            source.shownName(names),
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Full-screen now playing with the up-next queue, coloured from the artwork. */
@Composable
fun NowPlaying(onClose: () -> Unit) {
    var said by remember { mutableStateOf("") }
    // What TalkBack says is not in the page, where it would go with the last queued song.
    Box(Modifier.fillMaxSize()) {
        NowPlayingPage({ said = it }, onClose)
        Announcement(said)
    }
}

@Composable
private fun NowPlayingPage(say: (String) -> Unit, onClose: () -> Unit) {
    val player = LocalPlayer.current
    val state = player.state
    val track = state.current ?: return
    val color = rememberArtColor(track.cover(), track.album ?: track.title)
    val names = rememberStations().data.orEmpty().associate { it.id to it.name }
    val list = rememberLazyListState()
    BackHandler(onBack = onClose)

    LazyColumn(
        state = list,
        modifier = Modifier
            .fillMaxSize()
            .background(Ow.Base)
            .background(Brush.verticalGradient(0f to color, 0.45f to color.copy(alpha = 0.4f), 0.9f to Ow.Base))
            .clickable(enabled = false) {},
    ) {
        item {
            Row(
                Modifier.statusBarsPadding().fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OwIconButton(Icons.Default.ExpandMore, "Close now playing", onClose, tint = Ow.Ink, iconSize = 28.dp)
                PlayingFrom(state, names, onClose, Modifier.weight(1f))
                // A song that plays on in its new station did not come from there.
                val hidden = track.from?.isStation != true
                SongMenu(SongMenuTarget(track.title, track.toSong(), state.source, hidden), tint = Ow.Ink, onNavigate = onClose)
            }
        }
        item {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.widthIn(max = 520.dp).fillMaxWidth().aspectRatio(1f).shadow(32.dp, RoundedCornerShape(8.dp))) {
                    Art(track.cover(), track.album ?: track.title, Modifier.fillMaxSize(), RoundedCornerShape(8.dp))
                }
                Row(Modifier.fillMaxWidth().padding(top = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(track.title, fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        ArtistLinks(
                            track.artists,
                            track.artist,
                            fontSize = 15.sp,
                            color = Ow.Ink.copy(alpha = 0.7f),
                            underline = true,
                            album = track.album,
                            releaseId = track.releaseId,
                            onNavigate = onClose,
                        )
                    }
                    val trackId = track.trackId
                    val stationId = track.from?.takeIf { it.isStation }?.id
                    if (trackId != null && stationId != null) {
                        OwIconButton(Icons.Default.VisibilityOff, "Not in this station: ${track.title}", { player.hide(stationId, trackId) })
                    }
                    if (trackId != null) {
                        OwIconButton(Icons.Default.Block, "Never play ${track.title}", { player.ban(trackId) })
                    }
                    LikeButton(state.liked, { trackId?.let { player.toggleLike(it) } })
                }
                SeekBar(player, Modifier.padding(top = 16.dp))
                Row(
                    Modifier.padding(top = 16.dp).widthIn(max = 400.dp).fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // A station has its own order. The place stays, so Play is in the middle.
                    if (state.playing?.isStation == false) {
                        OwIconButton(
                            Icons.Default.Shuffle,
                            "Shuffle",
                            player::toggleShuffle,
                            Modifier.semantics { stateDescription = if (state.shuffled) "On" else "Off" },
                            active = state.shuffled,
                            size = 48.dp,
                            iconSize = 24.dp,
                        )
                    } else {
                        Spacer(Modifier.size(48.dp))
                    }
                    OwIconButton(Icons.Default.SkipPrevious, "Previous", player::previous, tint = Ow.Ink, size = 48.dp, iconSize = 32.dp)
                    Box(
                        Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(Ow.Ink)
                            .clickable(onClick = player::toggle)
                            .semantics { contentDescription = if (state.isPlaying) "Pause" else "Play" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(if (state.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, null, tint = Color.Black, modifier = Modifier.size(32.dp))
                    }
                    OwIconButton(Icons.Default.SkipNext, "Next", player::next, tint = Ow.Ink, size = 48.dp, iconSize = 32.dp)
                    // "All" is for lists, so a station shows it as off.
                    val repeat = if (state.repeat == Repeat.ALL && state.stationId != null) Repeat.OFF else state.repeat
                    OwIconButton(
                        if (repeat == Repeat.ONE) Icons.Default.RepeatOne else Icons.Default.Repeat,
                        "Repeat",
                        player::nextRepeat,
                        Modifier.semantics {
                            stateDescription = when (repeat) {
                                Repeat.OFF -> "Off"
                                Repeat.ALL -> "All songs"
                                Repeat.ONE -> "This song"
                            }
                        },
                        active = repeat != Repeat.OFF,
                        size = 48.dp,
                        iconSize = 24.dp,
                    )
                }
                StationButton(player, track, Modifier.padding(top = 12.dp, bottom = 24.dp))
            }
        }
        upNext(state, list, state.playing.shownName(names), player, say, onClose)
        item { Spacer(Modifier.navigationBarsPadding().height(40.dp)) }
    }
}

/** Makes a station of the song that plays, which goes on meanwhile and after it. */
@Composable
private fun StationButton(player: PlayerHandle, track: TrackUi, modifier: Modifier) {
    val trackId = track.trackId ?: return
    val label = if (track.from?.isSimilar == true) "Make it a station" else "Start station"
    OwButton(
        label,
        { player.startStation(trackId) },
        modifier.heightIn(min = 48.dp).semantics { contentDescription = "$label: ${track.title}" },
        icon = Icons.Default.Radio,
        loading = player.starting == trackId,
    )
}

/** Thin bar that fills with the accent, with times on both sides (the web's `ow-slider`). */
@Composable
private fun SeekBar(player: PlayerHandle, modifier: Modifier = Modifier) {
    val state = player.state
    val positionMs = player.positionMs
    val onSeek = player::seekTo
    var dragging by remember { mutableStateOf<Float?>(null) }
    val duration = state.durationMs
    val enabled = state.seekable && duration > 0
    val fraction = dragging ?: if (duration > 0) (positionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val shown = dragging?.let { (it * duration).toLong() } ?: positionMs
        Text(Format.duration(shown / 1000.0), fontSize = 11.sp, color = Ow.Muted, modifier = Modifier.width(44.dp))
        BoxWithConstraints(
            Modifier
                .weight(1f)
                .height(24.dp)
                .semantics { contentDescription = "Seek" }
                .pointerInput(enabled, duration) {
                    if (!enabled) return@pointerInput
                    detectTapGestures { offset -> onSeek(((offset.x / size.width).coerceIn(0f, 1f) * duration).toLong()) }
                }
                .pointerInput(enabled, duration) {
                    if (!enabled) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragStart = { dragging = (it.x / size.width).coerceIn(0f, 1f) },
                        onDragEnd = {
                            dragging?.let { onSeek((it * duration).toLong()) }
                            dragging = null
                        },
                        onDragCancel = { dragging = null },
                    ) { change, _ -> dragging = (change.position.x / size.width).coerceIn(0f, 1f) }
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.25f))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(if (dragging != null) Ow.Accent else Ow.Ink))
            }
            Box(
                Modifier
                    .padding(start = (maxWidth - 12.dp) * fraction)
                    .size(12.dp)
                    .clip(CircleShape)
                    .background(Ow.Ink),
            )
        }
        Text(
            if (duration > 0) Format.duration(duration / 1000.0) else "–:––",
            fontSize = 11.sp,
            color = Ow.Muted,
            modifier = Modifier.width(44.dp).padding(start = 8.dp),
        )
    }
}
