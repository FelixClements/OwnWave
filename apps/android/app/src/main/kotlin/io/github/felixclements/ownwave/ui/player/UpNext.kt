package io.github.felixclements.ownwave.ui.player

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.playback.Repeat
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.common.Art
import io.github.felixclements.ownwave.ui.common.ArtistLinks
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.OwIconButton
import io.github.felixclements.ownwave.ui.common.SimilarIcon
import io.github.felixclements.ownwave.ui.common.SongMenu
import io.github.felixclements.ownwave.ui.common.SongMenuTarget
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.common.onHold
import io.github.felixclements.ownwave.ui.common.rememberSongMenu
import io.github.felixclements.ownwave.ui.offline.LocalWhy
import io.github.felixclements.ownwave.ui.theme.Ow

private const val QUEUED = "queued"
private const val FOLLOWING = 30

/** The page scrolls by itself while a song is dragged this close to its edge. */
private val Edge = 96.dp
private val ScrollStep = 6.dp

/** The panel of Up next is several items of the page, so each has its part of the background. */
private fun Modifier.panel() = padding(horizontal = 12.dp).fillMaxWidth().background(Color.Black.copy(alpha = 0.25f))

/**
 * What the user queued, which can be moved and taken out, what the station or list goes on with, and
 * the similar songs after a list.
 * [say] gets what a change did, for TalkBack.
 */
fun LazyListScope.upNext(
    state: PlayerUiState,
    list: LazyListState,
    playing: String,
    player: PlayerHandle,
    say: (String) -> Unit,
    onNavigate: () -> Unit,
) {
    item(key = "up-next") {
        Column(
            Modifier
                .padding(horizontal = 12.dp)
                .clip(RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp))
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.25f))
                .padding(16.dp),
        ) {
            Text("Up next", fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.semantics { heading() })
            if (state.queued.isEmpty()) noNextNow(state)?.let { Text(it, fontSize = 14.sp, color = Ow.Muted, modifier = Modifier.padding(top = 12.dp)) }
        }
    }
    if (state.queued.isNotEmpty() || state.queuedAway.isNotEmpty()) {
        item(key = "queued-head") {
            Row(Modifier.panel().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "You queued",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Ow.Muted,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                OwButton(
                    "Clear",
                    {
                        player.clearQueue()
                        say("Queue cleared")
                    },
                    Modifier.semantics { contentDescription = "Clear the songs you queued" },
                    variant = Variant.Ghost,
                    small = true,
                )
            }
        }
        item(key = QUEUED) { QueuedSongs(state.queued, list, player, say, onNavigate, Modifier.panel()) }
        items(state.queuedAway, key = { "away-${it.key}" }) { song ->
            val mark = stringResource(R.string.offline_song_mark)
            QueuedSong(
                song,
                Modifier.panel(),
                Modifier.semantics { stateDescription = mark },
                onRemove = {
                    song.key?.let(player::dequeue)
                    say("${song.title} removed from the queue")
                },
                onNavigate,
                isAway = true,
            )
        }
    }
    if (state.upNext.isNotEmpty()) {
        if (state.queued.isNotEmpty() || state.isQueued) {
            item(key = "then") {
                Text(
                    if (playing.isEmpty()) "Then" else "Then from $playing",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Ow.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.panel().padding(horizontal = 16.dp).padding(top = 12.dp, bottom = 4.dp).semantics { heading() },
                )
            }
        }
        itemsIndexed(state.upNext.take(FOLLOWING), key = { i, t -> "${t.mediaId}-$i" }) { _, track -> Following(track, onNavigate) }
    } else if (state.queued.isNotEmpty()) {
        if (noNext(state) != null) {
            item(key = "then-none") { Text(noNextNow(state).orEmpty(), fontSize = 14.sp, color = Ow.Muted, modifier = Modifier.panel().padding(16.dp)) }
        }
    }
    // Only a list ends. A station goes on, and songs that were only queued have nothing after them.
    if (state.playing?.isStation == false) {
        item(key = "after-list") { AfterList(state, Modifier.panel()) }
        val shown = state.similarNext.take(maxOf(0, FOLLOWING - state.upNext.size))
        itemsIndexed(shown, key = { i, t -> "${t.mediaId}-similar-$i" }) { _, track -> Following(track, onNavigate) }
    }
    item(key = "up-next-end") {
        Box(
            Modifier
                .padding(horizontal = 12.dp)
                .clip(RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp))
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.25f))
                .padding(bottom = 12.dp),
        )
    }
}

/** As [noNext]. Without the server nothing loads. */
@Composable
private fun noNextNow(state: PlayerUiState): String? =
    noNext(state)?.let { if (state.more && LocalWhy.current.value != null) stringResource(R.string.offline_no_next) else it }

/** Where the similar songs after a list begin, and the switch for them. */
@Composable
private fun AfterList(state: PlayerUiState, modifier: Modifier) {
    Column(modifier.padding(horizontal = 16.dp).padding(top = 12.dp)) {
        HorizontalDivider(color = Color.White.copy(alpha = 0.1f))
        Row(
            Modifier.padding(top = 12.dp).semantics(mergeDescendants = true) { heading() },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(SimilarIcon, null, tint = Ow.Muted, modifier = Modifier.size(16.dp))
            Text(
                state.similarName ?: "Similar songs",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = Ow.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        PlayOnSwitch()
        val needsServer = LocalWhy.current.value != null && playOn() && state.similarNext.isEmpty() && state.repeat == Repeat.OFF
        (if (needsServer) stringResource(R.string.offline_no_similar) else afterList(state, playOn()))?.let { Text(it, fontSize = 13.sp, color = Ow.Muted, modifier = Modifier.padding(bottom = 4.dp)) }
    }
}

private fun TrackUi.menu() = SongMenuTarget(title, toSong(), from)

@Composable
private fun Following(track: TrackUi, onNavigate: () -> Unit) {
    val menu = rememberSongMenu()
    val target = track.menu()
    Row(Modifier.panel().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).onHold { menu.open = target }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Art(track.cover(), track.album ?: track.title, Modifier.size(40.dp))
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(track.title, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                ArtistLinks(track.artists, track.artist, fontSize = 12.sp, onNavigate = onNavigate)
            }
        }
        Text(Format.duration(track.durationMs?.let { it / 1000.0 }), fontSize = 12.sp, color = Ow.Muted)
        SongMenu(target, state = menu, size = 48.dp, onNavigate = onNavigate)
    }
}

/** The place among [count] rows of this [height] for one whose top is dragged to [top]. */
fun placeAt(top: Float, height: Int, count: Int): Int =
    if (height == 0 || count == 0) 0 else ((top + height / 2f) / height).toInt().coerceIn(0, count - 1)

/** The list with the item at [from] at [to] instead. */
fun <T> List<T>.moved(from: Int, to: Int): List<T> = toMutableList().apply { add(to, removeAt(from)) }

/**
 * The queued songs. One is dragged by its handle, and TalkBack has actions for the same. The drag
 * belongs to the whole list and names the song by its key, so it goes on when the player goes on to the
 * next song meanwhile, and ends when that is the song itself.
 */
@Composable
private fun QueuedSongs(
    queued: List<TrackUi>,
    list: LazyListState,
    player: PlayerHandle,
    say: (String) -> Unit,
    onNavigate: () -> Unit,
    modifier: Modifier,
) {
    // As the user left it, until the player says the same.
    var order by remember(queued) { mutableStateOf(queued) }
    var height by remember { mutableIntStateOf(0) }
    var dragged by remember { mutableStateOf<String?>(null) }
    /** Where the finger is in this list, and where in its row it took the song. */
    var finger by remember { mutableFloatStateOf(0f) }
    var grabbed by remember { mutableFloatStateOf(0f) }
    val haptic = LocalHapticFeedback.current
    val handle = with(LocalDensity.current) { 48.dp.toPx() }

    val from = order.indexOfFirst { it.key == dragged }
    val to = if (from < 0) -1 else placeAt(finger - grabbed, height, order.size)

    fun move(from: Int, to: Int) {
        if (from == to || from !in order.indices || to !in order.indices) return
        val song = order[from]
        order = order.moved(from, to)
        player.move(song.key ?: return, before = order.getOrNull(to + 1)?.key)
        say("${song.title}: ${to + 1} of ${order.size}")
    }

    fun remove(song: TrackUi) {
        player.dequeue(song.key ?: return)
        say("${song.title} removed from the queue")
    }

    // The gesture outlives what it was started with.
    val drop by rememberUpdatedState { move(from, to) }
    val rows by rememberUpdatedState(order)
    Column(
        modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val at = if (height == 0) -1 else (down.position.y / height).toInt()
                if (down.position.x > handle || at !in rows.indices) return@awaitEachGesture
                // Before the page takes it for a scroll.
                down.consume()
                dragged = rows[at].key
                finger = down.position.y
                grabbed = down.position.y - at * height
                haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                try {
                    val dropped = drag(down.id) {
                        finger += it.position.y - it.previousPosition.y
                        it.consume()
                    }
                    if (dropped) drop()
                } finally {
                    dragged = null
                }
            }
        },
    ) {
        order.forEachIndexed { i, song ->
            key(song.key) {
                val shift by animateFloatAsState(
                    when {
                        from < 0 || i == from -> 0f
                        i in from + 1..to -> -height.toFloat()
                        i in to until from -> height.toFloat()
                        else -> 0f
                    },
                    label = "shift",
                )
                val held = i == from
                val actions = buildList {
                    if (i > 0) add(CustomAccessibilityAction("Move up") { move(i, i - 1); true })
                    if (i < order.lastIndex) add(CustomAccessibilityAction("Move down") { move(i, i + 1); true })
                    add(CustomAccessibilityAction("Remove") { remove(song); true })
                }
                QueuedSong(
                    song,
                    Modifier
                        .onSizeChanged { height = it.height }
                        .zIndex(if (held) 1f else 0f)
                        .graphicsLayer {
                            // Without a drag there is nothing to move back from: the row has its new place.
                            translationY = when {
                                from < 0 -> 0f
                                held -> (finger - grabbed - i * height).coerceIn(-i * height.toFloat(), (order.lastIndex - i) * height.toFloat())
                                else -> shift
                            }
                        }
                        .background(if (held) Ow.Raised else Color.Transparent),
                    // On the title, which TalkBack reads: the row has buttons and links of its own.
                    Modifier.semantics {
                        stateDescription = "${i + 1} of ${order.size}"
                        customActions = actions
                    },
                    onRemove = { remove(song) },
                    onNavigate,
                )
            }
        }
    }

    if (from >= 0) {
        val density = LocalDensity.current
        LaunchedEffect(Unit) {
            val edge = with(density) { Edge.toPx() }
            val step = with(density) { ScrollStep.toPx() }
            while (true) {
                withFrameNanos {}
                val item = list.layoutInfo.visibleItemsInfo.find { it.key == QUEUED } ?: continue
                val y = item.offset + finger
                val by = when {
                    y < list.layoutInfo.viewportStartOffset + edge -> -step
                    y > list.layoutInfo.viewportEndOffset - edge -> step
                    else -> continue
                }
                // Not further than the queue goes.
                val end = if (by < 0) finger > 0 else finger < item.size
                // The finger stays where it is on the screen, so it moves in the list.
                if (end) finger += list.scrollBy(by)
            }
        }
    }
}

@Composable
private fun QueuedSong(song: TrackUi, modifier: Modifier, title: Modifier, onRemove: () -> Unit, onNavigate: () -> Unit, isAway: Boolean = false) {
    val menu = rememberSongMenu()
    val target = song.menu()
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        // The list takes the drag, see above.
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Icon(if (isAway) Icons.Default.CloudOff else Icons.Default.DragHandle, null, tint = Ow.Muted, modifier = Modifier.size(20.dp))
        }
        Row(Modifier.weight(1f).onHold { menu.open = target }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Art(song.cover(), song.album ?: song.title, Modifier.size(40.dp))
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(song.title, title, color = if (isAway) Ow.Muted else Ow.Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                ArtistLinks(song.artists, song.artist, fontSize = 12.sp, onNavigate = onNavigate)
            }
        }
        OwIconButton(Icons.Default.Close, "Remove ${song.title} from the queue", onRemove, size = 48.dp, iconSize = 18.dp)
        SongMenu(target, state = menu, size = 48.dp, onNavigate = onNavigate)
    }
}

/** TalkBack says this when it changes, wherever its focus is. */
@Composable
fun Announcement(text: String) {
    Box(
        Modifier.size(1.dp).semantics {
            liveRegion = LiveRegionMode.Polite
            contentDescription = text
        },
    )
}

/** What the queue goes on with: the name of the station or list. */
fun Source?.shownName(stations: Map<String, String>): String =
    this?.let { source -> source.id?.takeIf { source.isStation }?.let(stations::get) ?: source.name }.orEmpty()
