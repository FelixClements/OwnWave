package io.github.felixclements.ownwave.ui.downloads

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.container
import io.github.felixclements.ownwave.downloads.DownloadList
import io.github.felixclements.ownwave.downloads.DownloadStatus
import io.github.felixclements.ownwave.downloads.DownloadSwitches
import io.github.felixclements.ownwave.downloads.DownloadsState
import io.github.felixclements.ownwave.downloads.ListStatus
import io.github.felixclements.ownwave.downloads.Step
import io.github.felixclements.ownwave.downloads.Why
import io.github.felixclements.ownwave.downloads.songsHere
import io.github.felixclements.ownwave.downloads.songsOf
import io.github.felixclements.ownwave.downloads.statusOf
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.common.ConfirmDialog
import io.github.felixclements.ownwave.ui.common.Empty
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.OwDialog
import io.github.felixclements.ownwave.ui.common.SwitchRow
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.player.PlayerHandle
import io.github.felixclements.ownwave.ui.theme.Ow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

val LocalDownloadSwitches = staticCompositionLocalOf<DownloadSwitches> { error("No DownloadSwitches") }

/** What a page shows of one download. Without [list] there is none. */
private data class Shown(val list: ListStatus?, val status: DownloadStatus)

private fun DownloadsState.shown(key: String) = Shown(shelf.lists[key]?.let(shelf::statusOf), status)

/** Keeps a station or a list on the phone, with how far it is and what it waits for. The same on every page. */
@Composable
fun DownloadSwitch(source: Source, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val downloads = context.container.downloads
    val switches = LocalDownloadSwitches.current
    val key = DownloadList.keyOf(source)
    val states = remember(key) { downloads.state.map { it.shown(key) }.distinctUntilChanged().flowOn(Dispatchers.Default) }
    val shown by states.collectAsStateWithLifecycle(remember(key) { downloads.state.value.shown(key) })
    val steps by switches.steps.collectAsStateWithLifecycle()
    val step = steps[key]
    val list = shown.list
    var removing by remember(key) { mutableStateOf(false) }
    LaunchedEffect(key) { switches.forget(source) }

    val on = list != null || step == Step.Reading || step is Step.Asks
    Column(modifier.fillMaxWidth()) {
        SwitchRow(stringResource(R.string.download), on, hint = hint(source, step, list, shown.status)) {
            when {
                it -> switches.turnOn(source)
                // Nothing is lost before the first song is here.
                (list?.done ?: 0) == 0 -> switches.turnOff(source)
                else -> removing = true
            }
        }
        if (list != null && !list.isWhole) {
            // The text above says it.
            LinearProgressIndicator({ list.done / list.total.toFloat() }, Modifier.fillMaxWidth().height(3.dp).clearAndSetSemantics {}, color = Ow.Accent, trackColor = Ow.Line, drawStopIndicator = {})
        }
    }
    if (removing && list != null) RemoveDialog(source.name, list, onDismiss = { removing = false }) { switches.turnOff(source) }
}

@Composable
internal fun RemoveDialog(name: String, list: ListStatus, onDismiss: () -> Unit, onConfirm: () -> Unit) =
    ConfirmDialog(stringResource(R.string.download_remove_ask, name, songsAndSize(list.done, list.bytes)), stringResource(R.string.download_remove), onConfirm, onDismiss)

@Composable
private fun hint(source: Source, step: Step?, list: ListStatus?, status: DownloadStatus): String = when {
    step == Step.Reading || step is Step.Asks -> stringResource(R.string.download_reading)
    step is Step.Failed -> stringResource(
        when (step.why) {
            Why.NO_ANSWER -> R.string.download_no_answer
            Why.GONE -> R.string.download_gone
            Why.EMPTY -> R.string.download_empty
            Why.TOO_OLD -> R.string.downloads_too_old
        },
    )
    list != null -> listHint(list, status)
    source.isStation -> stringResource(R.string.download_station_hint, LocalContext.current.container.downloads.stationSize)
    else -> stringResource(R.string.download_hint)
}

/** How far a download is, and what the rest of it waits for. */
@Composable
internal fun listHint(list: ListStatus, status: DownloadStatus): String {
    val settings by LocalContext.current.container.settingsStore.downloads.collectAsStateWithLifecycle()
    val wifiOnly = settings?.wifiOnly != false
    val far = if (list.isWhole || list.done + list.failed == list.total) songsAndSize(list.done, list.bytes) else stringResource(R.string.download_progress, list.done, list.total)
    val rest = when {
        list.total == 0 -> stringResource(R.string.download_empty)
        list.isWhole -> stringResource(R.string.download_done)
        list.done + list.failed == list.total -> null
        else -> when (status) {
            DownloadStatus.RUNNING -> stringResource(R.string.download_running)
            DownloadStatus.PAUSED -> stringResource(R.string.downloads_paused)
            DownloadStatus.WAITS -> stringResource(
                when {
                    list.done == 0 && wifiOnly -> R.string.download_begins_wifi
                    wifiOnly -> R.string.downloads_waits_wifi
                    else -> R.string.downloads_waits
                },
            )
            DownloadStatus.FULL -> stringResource(R.string.downloads_full)
            DownloadStatus.AWAY -> stringResource(R.string.downloads_away)
            DownloadStatus.TOO_OLD -> stringResource(R.string.downloads_too_old)
            DownloadStatus.IDLE -> stringResource(R.string.download_later)
        }
    }
    val failed = if (list.failed == 0) null else LocalResources.current.getQuantityString(R.plurals.download_failed, list.failed, list.failed)
    return listOfNotNull(far.takeIf { list.total > 0 }, rest, failed).joinToString(" · ")
}

@Composable
internal fun songsAndSize(songs: Int, bytes: Long): String = LocalContext.current.songsAndSize(songs, bytes)

internal fun Context.songsAndSize(songs: Int, bytes: Long): String =
    getString(R.string.downloads_songs_and_size, resources.getQuantityString(R.plurals.song_count, songs, songs), Formatter.formatShortFileSize(this, bytes))

// --- Questions ----------------------------------------------------------------------------------

/** What a download has to ask, over whatever page is open by then. */
@Composable
fun DownloadDialogs() {
    val switches = LocalDownloadSwitches.current
    val steps by switches.steps.collectAsStateWithLifecycle()
    val asks = steps.entries.firstNotNullOfOrNull { (key, step) -> (step as? Step.Asks)?.let { key to it } }
    if (asks != null) SizeDialog(asks.second) { switches.answer(asks.first, it) } else NotificationDialog(switches)
}

@Composable
private fun SizeDialog(asks: Step.Asks, answer: (Boolean) -> Unit) {
    val context = LocalContext.current
    val estimate = asks.estimate
    OwDialog(
        stringResource(R.string.download_ask, asks.listing.source.name),
        onDismiss = { answer(false) },
        footer = {
            OwButton(stringResource(R.string.cancel), { answer(false) }, variant = Variant.Ghost)
            OwButton(stringResource(R.string.download), { answer(true) }, variant = Variant.Primary)
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val songs = LocalResources.current.getQuantityString(R.plurals.song_count, estimate.songs, estimate.songs)
            Text(stringResource(R.string.download_ask_size, songs, Formatter.formatShortFileSize(context, estimate.bytes)), fontSize = 15.sp)
            if (estimate.isRough) Text(stringResource(R.string.download_ask_rough), fontSize = 14.sp, color = Ow.Muted)
            if (estimate.bytes > asks.room) Text(stringResource(R.string.download_ask_room, Formatter.formatShortFileSize(context, asks.room)), fontSize = 14.sp, color = Ow.Danger)
        }
    }
}

/** Once, after the first download was begun, which goes on whatever the answer is. */
@Composable
private fun NotificationDialog(switches: DownloadSwitches) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val context = LocalContext.current
    val app = context.container
    val started by switches.started.collectAsStateWithLifecycle()
    var asks by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(started) {
        if (started == 0 || app.settingsStore.askedToNotify.filterNotNull().first()) return@LaunchedEffect
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) asks = true
    }
    if (!asks) return
    fun answered() {
        asks = false
        app.appScope.launch { app.settingsStore.setAskedToNotify() }
    }
    OwDialog(
        stringResource(R.string.download_notify),
        onDismiss = ::answered,
        footer = {
            OwButton(stringResource(R.string.not_now), ::answered, variant = Variant.Ghost)
            OwButton(stringResource(R.string.go_on), { answered(); launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }, variant = Variant.Primary)
        },
    ) { Text(stringResource(R.string.download_notify_why), fontSize = 15.sp) }
}

// --- Playing without the server -----------------------------------------------------------------

/** Plays what is here of a download, or pauses it. */
internal fun PlayerHandle.playOrToggle(list: DownloadList, downloads: DownloadsState) {
    val source = list.source
    val id = source.id
    if (source.isStation && id != null) return playOrToggle(id, source.name)
    // Also those that are not here: the player passes over them, until it can ask for them.
    playOrToggle(SongList.whole(source.played(), downloads.shelf.songsOf(list)))
}

/** What its songs count as played from: the server knows no lists that only this phone has. */
internal fun Source.played() = if (isStation || type in Source.LISTS) this else Source(Source.SEARCH, name = name)

/** In place of a page that could not be read. What is on the phone of it plays all the same. */
@Composable
fun PageNotLoaded(source: Source, title: String, error: String?, retry: () -> Unit) {
    val player = LocalPlayer.current
    val state by LocalContext.current.container.downloads.state.collectAsStateWithLifecycle()
    val list = state.shelf.lists[DownloadList.keyOf(source)]?.takeIf { state.shelf.songsHere(it).isNotEmpty() }
    Empty(title, icon = Icons.Default.CloudOff, body = listOfNotNull(error, if (list != null) stringResource(R.string.download_still_plays) else null).joinToString(" ")) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (list != null) OwButton(stringResource(R.string.download_play), { player.playOrToggle(list, state) }, variant = Variant.Primary, icon = Icons.Default.PlayArrow)
            OwButton(stringResource(R.string.try_again), retry)
        }
    }
}
