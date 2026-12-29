package io.github.felixclements.ownwave.ui.playlists

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.felixclements.ownwave.api.models.PersonalPlaylist
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.data.ChangeError
import io.github.felixclements.ownwave.ui.common.Art
import io.github.felixclements.ownwave.ui.common.ErrorText
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.OwDialog
import io.github.felixclements.ownwave.ui.common.OwIconButton
import io.github.felixclements.ownwave.ui.common.OwTextField
import io.github.felixclements.ownwave.ui.common.SearchField
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.playlists.AddingToPlaylist.Step
import io.github.felixclements.ownwave.ui.stations.stationGoesToo
import io.github.felixclements.ownwave.ui.theme.Ow
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

val LocalPersonalPlaylists = staticCompositionLocalOf<PersonalPlaylists> { error("No PersonalPlaylists") }

/** With more playlists than this there is a field to find one. */
private const val MANY = 8

/** A message with a button stays this long, or longer when the user has set that in Android's settings. */
private const val SHOW_MS = 10_000L
private const val SHOW_BRIEFLY_MS = 4_000L

/** What came of something the user did with a playlist, on top of everything, with its Undo. */
@Composable
fun PlaylistMessages(modifier: Modifier = Modifier) {
    val playlists = LocalPersonalPlaylists.current
    val shown by playlists.message.collectAsStateWithLifecycle()
    val message = shown ?: return
    val action = message.action
    val base = if (action != null) SHOW_MS else SHOW_BRIEFLY_MS
    val time = LocalAccessibilityManager.current
        ?.calculateRecommendedTimeoutMillis(base, containsIcons = false, containsText = true, containsControls = action != null) ?: base
    LaunchedEffect(message) {
        delay(time)
        playlists.dismiss(message)
    }
    Row(
        modifier
            .padding(8.dp)
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .shadow(8.dp, RoundedCornerShape(8.dp))
            .clip(RoundedCornerShape(8.dp))
            .background(Ow.Ink)
            // Not the page below it.
            .pointerInput(Unit) {}
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            message.text,
            fontSize = 14.sp,
            color = Color.Black,
            modifier = Modifier.weight(1f).padding(start = 16.dp, top = 10.dp, bottom = 10.dp, end = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (action != null) {
            Box(
                Modifier.heightIn(min = 48.dp).clickable(role = Role.Button) { playlists.act(message) }.padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) { Text(action, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color.Black) }
        }
        OwIconButton(Icons.Default.Close, "Close this message", { playlists.dismiss(message) }, size = 48.dp, iconSize = 16.dp, tint = Color.Black)
    }
}

/** A name for a playlist, new or old. The server says what is wrong with one. */
@Composable
private fun NameForm(submit: String, initial: String, busy: Boolean, error: String?, onName: (String) -> Unit, other: @Composable () -> Unit) {
    // Typing replaces the old name.
    var name by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val send = { if (name.text.isNotBlank() && !busy) onName(name.text.trim()) }
    Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        OwTextField(name, { name = it }, "Name", Modifier.focusRequester(focus), onDone = send)
        if (error != null) ErrorText(error, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        Buttons {
            other()
            OwButton(submit, send, variant = Variant.Primary, loading = busy, enabled = name.text.isNotBlank())
        }
    }
}

/** Below each other when they do not fit, as with large text. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Buttons(content: @Composable () -> Unit) = FlowRow(
    Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
    verticalArrangement = Arrangement.spacedBy(8.dp),
) { content() }

/**
 * Asks for something and waits for the answer of the server: what goes wrong can be read here. When
 * the window is gone before that, a message says it, as [refused].
 */
private class Asked(private val playlists: PersonalPlaylists, private val refused: String) {
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)

    suspend fun <T> wait(change: Deferred<T>, onDone: (T) -> Unit) {
        busy = true
        error = null
        var answered = false
        try {
            val result = change.await()
            answered = true
            onDone(result)
        } catch (e: ChangeError) {
            answered = true
            error = e.message
        } finally {
            busy = false
            if (!answered) playlists.sayIfRefused(refused, change)
        }
    }
}

/** Asks for a name in a window of its own. It stays open until the name is taken. */
@Composable
private fun <T> NameDialog(title: String, submit: String, initial: String, refused: String, onName: (String) -> Deferred<T>, onDone: (T) -> Unit, onClose: () -> Unit) {
    val playlists = LocalPersonalPlaylists.current
    val asked = remember { Asked(playlists, refused) }
    val scope = rememberCoroutineScope()
    // The page shows the new name at once, but this is about the old one.
    val about = remember { title }
    val old = remember { initial }
    OwDialog(about, onClose) {
        NameForm(submit, old, asked.busy, asked.error, { name -> scope.launch { asked.wait(onName(name), onDone) } }) {
            OwButton("Cancel", onClose, variant = Variant.Ghost)
        }
    }
}

@Composable
fun NewPlaylistDialog(onMade: (PersonalPlaylist) -> Unit, onClose: () -> Unit) {
    val playlists = LocalPersonalPlaylists.current
    NameDialog("New playlist", "Make playlist", "", "Not made", playlists::create, onMade, onClose)
}

@Composable
fun RenamePlaylistDialog(playlist: PersonalPlaylist, onClose: () -> Unit) {
    val playlists = LocalPersonalPlaylists.current
    NameDialog("Rename ${Format.quoted(playlist.name)}", "Save", playlist.name, "Not renamed", { playlists.rename(playlist.id, it) }, { onClose() }, onClose)
}

/** Asks first. Once it is deleted, its page closes by itself. */
@Composable
fun DeletePlaylistDialog(playlist: PersonalPlaylist, station: Station?, onClose: () -> Unit) {
    val playlists = LocalPersonalPlaylists.current
    val asked = remember { Asked(playlists, "Not deleted") }
    val scope = rememberCoroutineScope()
    OwDialog("Delete ${Format.quoted(playlist.name)}?", onClose) {
        Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            val songs = if (playlist.songCount > 0) "It has ${Format.plural(playlist.songCount, "song")}, which stay in the library. " else ""
            Text("$songs${stationGoesToo(station)}This cannot be undone.", fontSize = 15.sp)
            ErrorText(asked.error)
            Buttons {
                OwButton("Cancel", onClose, variant = Variant.Ghost)
                OwButton("Delete playlist", { scope.launch { asked.wait(playlists.delete(playlist.id)) {} } }, variant = Variant.Danger, loading = asked.busy)
            }
        }
    }
}

/** The one "Add to playlist" that can be open, over any page and the full player. */
@Composable
fun AddToPlaylistDialog() {
    val playlists = LocalPersonalPlaylists.current
    val adding by playlists.adding.collectAsStateWithLifecycle()
    val dialog = adding ?: return
    val all by playlists.all.collectAsStateWithLifecycle()
    val state by dialog.state.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf("") }
    val shown = remember(all, filter) { all.orEmpty().named(filter) }
    val step = state.step(all)
    val title = if (step == Step.ASK) "Add again?" else "Add ${Format.quoted(dialog.what.name)} to a playlist"
    OwDialog(title, dialog::close, scrolls = step != Step.CHOOSE) {
        when (step) {
            Step.ASK -> Column(Modifier.padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                Text(dialog.question, fontSize = 15.sp, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                Buttons {
                    OwButton("Do not add", dialog::close)
                    OwButton("Add again", dialog::addAgain, variant = Variant.Primary, loading = state.busy != null)
                }
            }
            Step.NAME -> NameForm("Make and add", if (shown.isEmpty()) filter.trim() else "", state.busy != null, state.error, dialog::make) {
                if (!all.isNullOrEmpty()) OwButton("Your playlists", { dialog.name(false) }, variant = Variant.Ghost, enabled = state.busy == null)
            }
            Step.CHOOSE -> Choose(dialog, state, all?.takeIf { state.ready }, shown, filter) { filter = it }
        }
    }
}

@Composable
private fun Choose(
    dialog: AddingToPlaylist,
    state: AddingToPlaylist.State,
    all: List<PersonalPlaylist>?,
    shown: List<PersonalPlaylist>,
    filter: String,
    onFilter: (String) -> Unit,
) {
    val app = LocalAppData.current
    if (state.error != null) {
        ErrorText(state.error, Modifier.padding(bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite })
    }
    if ((all?.size ?: 0) > MANY) {
        val shape = RoundedCornerShape(6.dp)
        SearchField(filter, onFilter, "Find a playlist", Icons.Default.Search, Modifier.padding(bottom = 8.dp).border(1.dp, Ow.Line, shape), shape = shape)
    }
    LazyColumn(Modifier.fillMaxWidth()) {
        item(key = "new") {
            Choice("New playlist", null, state, busy = false, { dialog.name(true) }) {
                Box(Modifier.size(48.dp).clip(RoundedCornerShape(6.dp)).background(Ow.Line), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Add, null, tint = Ow.Ink)
                }
            }
        }
        if (all == null) {
            if (!state.ready) item(key = "wait") { Spinner() }
            return@LazyColumn
        }
        items(shown, key = { it.id }) { p ->
            Choice(p.name, Format.plural(p.songCount, "song"), state, busy = state.busy == p.id, { dialog.choose(p) }) {
                Art(app.personalPlaylistCover(p.id, p.version), p.name, Modifier.size(48.dp))
            }
        }
        if (shown.isEmpty()) {
            item(key = "none") { Text("No playlist of yours has this name.", fontSize = 14.sp, color = Ow.Muted, modifier = Modifier.padding(vertical = 12.dp)) }
        }
    }
}

@Composable
private fun Choice(name: String, about: String?, state: AddingToPlaylist.State, busy: Boolean, onClick: () -> Unit, art: @Composable () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .clickable(enabled = state.busy == null, role = Role.Button, onClick = onClick)
            .alpha(if (state.busy == null || busy) 1f else 0.5f)
            .then(if (about == null) Modifier else Modifier.clearAndSetSemantics { contentDescription = "Add to $name, $about" })
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        art()
        Column(Modifier.weight(1f)) {
            Text(name, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            about?.let { Text(it, fontSize = 13.sp, color = Ow.Muted) }
        }
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Ow.Muted, strokeWidth = 2.dp)
    }
}
