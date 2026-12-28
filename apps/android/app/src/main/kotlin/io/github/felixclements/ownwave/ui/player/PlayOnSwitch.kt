package io.github.felixclements.ownwave.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.felixclements.ownwave.container
import io.github.felixclements.ownwave.ui.common.SwitchRow
import kotlinx.coroutines.launch

/** Whether similar songs follow a list. On until it was read, as it is by default. */
@Composable
fun playOn(): Boolean {
    val on by LocalContext.current.container.settingsStore.playOn.collectAsStateWithLifecycle()
    return on != false
}

/** The one switch for similar songs after a list. It is in the settings, and in Up next where they show. */
@Composable
fun PlayOnSwitch(modifier: Modifier = Modifier, hint: String? = null) {
    val app = LocalContext.current.container
    // In the app's scope: Now Playing can close at once.
    SwitchRow("Play similar songs after a list", playOn(), modifier, hint) { app.appScope.launch { app.settingsStore.setPlayOn(it) } }
}
