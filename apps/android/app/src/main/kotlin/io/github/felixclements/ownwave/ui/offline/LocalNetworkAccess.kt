package io.github.felixclements.ownwave.ui.offline

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.container
import io.github.felixclements.ownwave.reach.LocalNetwork
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.OwDialog
import io.github.felixclements.ownwave.ui.common.Variant
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private enum class Shows { REASON, SETTINGS }

/**
 * Asks for the permission for the home network, the first time that it [isNeeded], and says why before
 * Android does. After that it does not come by itself: what tells the user that the app is kept out has a
 * button, which calls what this returns. When Android does not ask any more, that leads to its settings.
 */
@Composable
fun rememberLocalNetworkAccess(isNeeded: Boolean, onAllowed: () -> Unit): () -> Unit {
    val permission = LocalNetwork.PERMISSION ?: return {}
    val activity = LocalActivity.current
    val app = LocalContext.current.container
    val allowed by rememberUpdatedState(onAllowed)
    var shows by rememberSaveable { mutableStateOf<Shows?>(null) }
    // Refused for good: Android says that no reason has to be shown, and answers without asking.
    var asksInVain by rememberSaveable { mutableStateOf(false) }
    fun isRefusedOnce() = activity != null && ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { isAllowed ->
        if (isAllowed) allowed() else if (asksInVain && !isRefusedOnce()) shows = Shows.SETTINGS
    }
    LaunchedEffect(isNeeded) {
        if (isNeeded && !app.settingsStore.askedForLocalNetwork.filterNotNull().first()) shows = Shows.REASON
        // It works again, or the phone has left the home network.
        if (!isNeeded) shows = null
    }
    fun reasonRead() {
        shows = null
        app.appScope.launch { app.settingsStore.setAskedForLocalNetwork() }
    }
    when (shows) {
        Shows.REASON -> Question(
            title = stringResource(R.string.local_network_ask),
            text = stringResource(R.string.local_network_why),
            submit = stringResource(R.string.go_on),
            onLater = ::reasonRead,
        ) {
            reasonRead()
            asksInVain = false
            launcher.launch(permission)
        }
        Shows.SETTINGS -> Question(
            title = stringResource(R.string.local_network_settings),
            text = stringResource(R.string.local_network_settings_how),
            submit = stringResource(R.string.local_network_open_settings),
            onLater = { shows = null },
        ) {
            shows = null
            // A task of its own: the icon of the app leads back to the app, and not to the settings.
            activity?.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        null -> Unit
    }
    return {
        asksInVain = !isRefusedOnce()
        launcher.launch(permission)
    }
}

@Composable
private fun Question(title: String, text: String, submit: String, onLater: () -> Unit, onSubmit: () -> Unit) = OwDialog(
    title,
    onDismiss = onLater,
    footer = {
        OwButton(stringResource(R.string.not_now), onLater, variant = Variant.Ghost)
        OwButton(submit, onSubmit, variant = Variant.Primary)
    },
) { Text(text, fontSize = 15.sp) }
