package io.github.felixclements.ownwave.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.felixclements.ownwave.container
import io.github.felixclements.ownwave.ui.theme.Ow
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
    Row(
        modifier
            .fillMaxWidth()
            // In the app's scope: Now Playing can close at once.
            .toggleable(playOn(), role = Role.Switch) { app.appScope.launch { app.settingsStore.setPlayOn(it) } }
            .heightIn(min = 48.dp)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text("Play similar songs after a list", fontWeight = FontWeight.Medium, fontSize = 14.sp)
            if (hint != null) Text(hint, fontSize = 12.sp, color = Ow.Muted)
        }
        Switch(playOn(), onCheckedChange = null)
    }
}
