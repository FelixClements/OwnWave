package io.github.felixclements.ownwave.ui.playlists

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.felixclements.ownwave.data.Place
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.ui.theme.Ow
import kotlin.math.abs

/** The page scrolls by itself while a song is dragged this close to its edge, faster the closer it is. */
private val Edge = 96.dp
private val SlowStep = 3.dp
private val FastStep = 22.dp

/** A row on the screen: its number in the list, and where it is. */
data class Slot(val index: Int, val top: Int, val height: Int) {
    val bottom get() = top + height
}

/** The number of the row that a dragged one takes the place of, when its middle is at [middle]. */
fun List<Slot>.indexAt(middle: Float): Int? = (firstOrNull { middle < it.bottom } ?: lastOrNull())?.index

/** What to tell the server for a move from one row to another, as [Place] is about the order without that song. */
fun List<Song>.placeFor(from: Int, to: Int): Place =
    if (to == 0) Place(first = true) else Place(after = this[if (to < from) to - 1 else to].row)

/** How far to scroll in a frame while something is held at [y]: nothing between the edges. */
fun scrollStep(y: Float, top: Float, bottom: Float, edge: Float, slow: Float, fast: Float): Float {
    val into = when {
        y < top + edge -> y - (top + edge)
        y > bottom - edge -> y - (bottom - edge)
        else -> return 0f
    }
    val step = slow + (fast - slow) * (abs(into) / edge).coerceAtMost(1f)
    return if (into < 0) -step else step
}

/**
 * A row of a long list that is dragged by its handle. The gesture belongs to the page and names the
 * row by its key, so it goes on when the list scrolls that row off the screen, and ends when the row is
 * gone. Rows of the list have the content type [ROW], and the first of them is number 0 of the songs.
 */
class RowDrag(val list: LazyListState) {
    var key by mutableStateOf<String?>(null)
        private set

    /** Where the finger is on the page, and where in its row it took it. */
    internal var finger by mutableFloatStateOf(0f)
    private var grabbed by mutableFloatStateOf(0f)
    private var height by mutableFloatStateOf(0f)

    /** Where the dragged row is on the page. */
    val top: Float get() = finger - grabbed

    /** The space that the other rows make for it. */
    val space: Float get() = height

    internal val slots: List<Slot>
        get() {
            val info = list.layoutInfo.visibleItemsInfo
            return info.filter { it.contentType == ROW }.map { Slot(it.index - FIRST, it.offset, it.size) }
        }

    /** The place it would get now. */
    val to: Int? by derivedStateOf { if (key == null) null else slots.indexAt(top + height / 2) }

    internal fun grab(row: String) {
        key = row
    }

    internal fun start(y: Float) {
        val item = list.layoutInfo.visibleItemsInfo.find { it.key == key } ?: return end()
        finger = y
        grabbed = y - item.offset
        height = item.size.toFloat()
    }

    internal fun end() {
        key = null
    }

    companion object {
        const val ROW = "song"

        /** The hero is one item before the songs. */
        const val FIRST = 1
    }
}

/** On the box around the list, which is as large as the list. [onDrop] gets the dragged row, which is still [RowDrag.key]. */
@Composable
fun Modifier.followsDrag(drag: RowDrag, onDrop: () -> Unit): Modifier {
    val drop by rememberUpdatedState(onDrop)
    return pointerInput(drag) {
        awaitEachGesture {
            // Its handle has said by then that this is a drag.
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
            if (drag.key == null) return@awaitEachGesture
            try {
                drag.start(down.position.y)
                while (drag.key != null) {
                    // Before the list takes it for a scroll.
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.find { it.id == down.id } ?: break
                    if (!change.pressed) {
                        // Android took the gesture away, as for going back.
                        if (!change.isConsumed) drop()
                        change.consume()
                        break
                    }
                    drag.finger = change.position.y
                    event.changes.forEach { it.consume() }
                }
            } finally {
                drag.end()
            }
        }
    }
}

/** Scrolls while the row is held near an edge, as far as the songs go. [top] is covered by the top bar. */
@Composable
fun ScrollsAtEdges(drag: RowDrag, top: Dp, count: Int) {
    if (drag.key == null) return
    val density = LocalDensity.current
    val last by rememberUpdatedState(count - 1)
    LaunchedEffect(drag) {
        with(density) {
            while (true) {
                withFrameNanos {}
                val bottom = drag.list.layoutInfo.viewportEndOffset.toFloat()
                val by = scrollStep(drag.finger, top.toPx(), bottom, Edge.toPx(), SlowStep.toPx(), FastStep.toPx())
                val slots = drag.slots
                val end = when {
                    by < 0 -> slots.firstOrNull()?.let { it.index == 0 && it.top >= top.toPx() }
                    by > 0 -> slots.lastOrNull()?.let { it.index == last && it.bottom <= bottom }
                    else -> true
                }
                if (end == false) drag.list.scrollBy(by)
            }
        }
    }
}

/** What a row is dragged by. It is not at the edge of the screen, where Android's gesture to go back starts. */
@Composable
fun DragHandle(drag: RowDrag, row: String) {
    val haptic = LocalHapticFeedback.current
    Box(
        Modifier.size(48.dp).pointerInput(drag, row) {
            awaitEachGesture {
                val down = awaitFirstDown()
                if (drag.key != null) return@awaitEachGesture
                down.consume()
                drag.grab(row)
                haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
            }
        },
        contentAlignment = Alignment.Center,
    ) { Icon(Icons.Default.DragHandle, null, tint = Ow.Muted, modifier = Modifier.size(20.dp)) }
}

@Composable
fun rememberRowDrag(list: LazyListState) = remember(list) { RowDrag(list) }
