package io.github.felixclements.ownwave.ui.settings

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.container
import io.github.felixclements.ownwave.downloads.DownloadSettings
import io.github.felixclements.ownwave.downloads.DownloadStatus
import io.github.felixclements.ownwave.downloads.DownloadsState
import io.github.felixclements.ownwave.downloads.shown
import io.github.felixclements.ownwave.playback.QualityPolicy
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.ConfirmDialog
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.SwitchRow
import io.github.felixclements.ownwave.ui.common.TabItem
import io.github.felixclements.ownwave.ui.common.Tabs
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.offline.OnlyDownloadsSwitch
import io.github.felixclements.ownwave.ui.theme.Ow
import kotlinx.coroutines.launch

/** When and how songs are downloaded, and what they take. */
@Composable
internal fun DownloadSettingsSection() {
    val context = LocalContext.current
    val app = context.container
    val settings by app.settingsStore.downloads.collectAsStateWithLifecycle()
    val downloads by app.downloads.state.collectAsStateWithLifecycle()
    val chosen = settings ?: DownloadSettings()
    var asks by remember { mutableStateOf(false) }
    val nav = LocalNavigator.current

    // All in the app's scope: the page can close at once.
    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        OnlyDownloadsSwitch()
        SwitchRow(stringResource(R.string.downloads_wifi_only), chosen.wifiOnly, hint = stringResource(R.string.downloads_wifi_only_hint)) {
            app.appScope.launch { app.settingsStore.setDownloadWifiOnly(it) }
        }
        Column {
            QualitySelect(Icons.Default.Download, stringResource(R.string.downloads_quality), QualityPolicy.wifiOptions, chosen.quality) {
                app.appScope.launch { app.settingsStore.setDownloadQuality(it) }
            }
            Text(stringResource(R.string.downloads_quality_hint), fontSize = 12.sp, color = Ow.Muted)
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.downloads_station_size), fontSize = 13.sp, color = Ow.Muted)
            Tabs(STATION_SIZES.map { TabItem(it, "$it") }, downloads.shelf.stationSize, { app.appScope.launch { app.downloads.setStationSize(it) } })
            Text(stringResource(R.string.downloads_station_size_hint), fontSize = 12.sp, color = Ow.Muted)
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.downloads_used), fontSize = 13.sp, color = Ow.Muted)
            Text(if (downloads.shelf.shown.isEmpty()) stringResource(R.string.downloads_none) else context.songsAndSize(downloads), fontSize = 15.sp)
            DownloadsStatus(downloads.status)
        }
        OwButton(stringResource(R.string.downloads_open), { nav.push(Route.Downloads) })
        if (downloads.shelf.lists.isNotEmpty()) OwButton(stringResource(R.string.downloads_remove_all), { asks = true }, variant = Variant.Danger)
        if (downloads.others > 0) OtherDownloads(downloads.others)
    }
    if (asks) {
        ConfirmDialog(
            stringResource(R.string.downloads_remove_all_ask, context.songsAndSize(downloads)),
            stringResource(R.string.downloads_remove_all),
            onConfirm = { app.appScope.launch { app.downloads.removeAll() } },
            onDismiss = { asks = false },
        )
    }
}

/** What the downloads of other users take. */
@Composable
internal fun OtherDownloads(bytes: Long) {
    val context = LocalContext.current
    var asks by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.downloads_others, Formatter.formatShortFileSize(context, bytes)), fontSize = 12.sp, color = Ow.Muted)
        OwButton(stringResource(R.string.downloads_remove_others), { asks = true }, small = true)
    }
    if (asks) {
        ConfirmDialog(
            stringResource(R.string.downloads_remove_others_ask),
            stringResource(R.string.downloads_remove_others),
            onConfirm = { context.container.run { appScope.launch { downloads.removeOthers() } } },
            onDismiss = { asks = false },
        )
    }
}

/** Why the rest is not here yet, and a way to stop and go on for who does not see the notification. */
@Composable
internal fun DownloadsStatus(status: DownloadStatus) {
    val app = LocalContext.current.container
    val downloads = app.downloads
    val settings by app.settingsStore.downloads.collectAsStateWithLifecycle()
    val wifiOnly = settings?.wifiOnly != false
    val progress by downloads.progress.collectAsStateWithLifecycle()
    val text = when (status) {
        DownloadStatus.IDLE -> return
        DownloadStatus.RUNNING -> stringResource(R.string.downloads_progress, progress.done, progress.total)
        DownloadStatus.PAUSED -> stringResource(R.string.downloads_paused)
        DownloadStatus.WAITS -> stringResource(if (wifiOnly) R.string.downloads_waits_wifi else R.string.downloads_waits)
        DownloadStatus.FULL -> stringResource(R.string.downloads_full)
        DownloadStatus.AWAY -> stringResource(R.string.downloads_away)
        DownloadStatus.TOO_OLD -> stringResource(R.string.downloads_too_old)
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(text, Modifier.weight(1f), fontSize = 12.sp, color = Ow.Muted)
        when (status) {
            DownloadStatus.PAUSED -> OwButton(stringResource(R.string.downloads_resume), downloads::resume, small = true)
            DownloadStatus.RUNNING -> OwButton(stringResource(R.string.downloads_pause), downloads::pause, small = true)
            else -> Unit
        }
    }
}

private val STATION_SIZES = listOf(50, 100, 200)

internal fun Context.songsAndSize(downloads: DownloadsState): String {
    val songs = downloads.shelf.songs.values.count { it.file != null }
    return getString(R.string.downloads_songs_and_size, resources.getQuantityString(R.plurals.song_count, songs, songs), Formatter.formatShortFileSize(this, downloads.used))
}

/** Signs out, and asks first when that removes downloads. */
@Composable
fun rememberSignOut(session: Session): () -> Unit {
    val context = LocalContext.current
    val app = context.container
    var asks by remember { mutableStateOf<String?>(null) }
    asks?.let {
        ConfirmDialog(
            stringResource(R.string.downloads_sign_out_ask, it),
            stringResource(R.string.sign_out),
            onConfirm = { app.signOut(session) },
            onDismiss = { asks = null },
        )
    }
    return {
        val downloads = app.downloads.state.value
        if (downloads.shelf.lists.isEmpty()) app.signOut(session) else asks = context.songsAndSize(downloads)
    }
}
