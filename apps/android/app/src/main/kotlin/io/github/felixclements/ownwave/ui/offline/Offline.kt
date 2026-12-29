package io.github.felixclements.ownwave.ui.offline

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.container
import io.github.felixclements.ownwave.reach.Why
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.Empty
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.PagePad
import io.github.felixclements.ownwave.ui.common.Query
import io.github.felixclements.ownwave.ui.common.SwitchRow
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.player.Announcement
import io.github.felixclements.ownwave.ui.theme.Ow
import kotlinx.coroutines.launch

/** Why the server cannot be asked, or null. For everything on the screen. */
val LocalWhy = staticCompositionLocalOf<State<Why?>> { mutableStateOf(null) }

/**
 * Whether a page shows what is on the phone. It does from when the page opened, or lost the server before
 * it had anything to show, until its own content is there. So nothing changes under the finger of the
 * user, and coming back goes straight from one to the other. [failed]: the server answered, with an error.
 */
class ShowsDownloads {
    private var shows: Boolean? = null

    fun now(why: Why?, hasContent: Boolean, failed: Boolean = false): Boolean {
        val before = shows
        val now = when {
            why != null -> before == true || before == null || !hasContent
            hasContent || failed -> false
            else -> before == true
        }
        shows = now
        return now
    }
}

@Composable
fun showsDownloads(hasContent: Boolean, failed: Boolean = false): Boolean {
    val shows = remember { ShowsDownloads() }
    return shows.now(LocalWhy.current.value, hasContent, failed)
}

@Composable
fun showsDownloads(page: Query<*>): Boolean = showsDownloads(page.data != null, page.error != null)

/** That the app is offline, and why, above the player on every page. A screen reader says it once, when it changes. */
@Composable
fun OfflineLine(onSignIn: () -> Unit, onAllow: () -> Unit) {
    val app = LocalContext.current.container
    val why = LocalWhy.current.value
    // Always there: what comes together with its text is not said.
    Announcement(why?.let { stringResource(it.line) }.orEmpty())
    if (why == null) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            Modifier.weight(1f).padding(start = PagePad).heightIn(min = 36.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Default.CloudOff, contentDescription = null, tint = Ow.Muted, modifier = Modifier.size(16.dp))
            Text(stringResource(why.line), fontSize = 13.sp, color = Ow.Muted, modifier = Modifier.weight(1f))
        }
        val (text, action) = when (why) {
            Why.ONLY_DOWNLOADS -> R.string.offline_turn_off to { app.appScope.launch { app.settingsStore.setOnlyDownloads(false) }; Unit }
            Why.SIGNED_OUT -> R.string.login_submit to onSignIn
            Why.NOT_ALLOWED -> R.string.local_network_allow to onAllow
            else -> return@Row
        }
        OwButton(stringResource(text), action, Modifier.padding(end = PagePad), small = true)
    }
}

/** For saving data, in the settings and with the downloads. */
@Composable
fun OnlyDownloadsSwitch() {
    val app = LocalContext.current.container
    val on by app.settingsStore.onlyDownloads.collectAsStateWithLifecycle()
    SwitchRow(stringResource(R.string.offline_switch), on == true, hint = stringResource(R.string.offline_switch_hint)) {
        app.appScope.launch { app.settingsStore.setOnlyDownloads(it) }
    }
}

private val Why.line get() = when (this) {
    Why.NO_NETWORK -> R.string.offline_no_network
    Why.SERVER_AWAY -> R.string.offline_server_away
    Why.NOT_ALLOWED -> R.string.offline_not_allowed
    Why.ONLY_DOWNLOADS -> R.string.offline_only_downloads
    Why.SIGNED_OUT -> R.string.offline_signed_out
}

/** In place of something that only the server has. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NeedsServer(title: String = stringResource(R.string.offline_not_here), retry: (() -> Unit)? = null) {
    val app = LocalContext.current.container
    val nav = LocalNavigator.current
    val why = LocalWhy.current.value
    Empty(title, icon = Icons.Default.CloudOff, body = listOfNotNull(why?.text, stringResource(R.string.offline_not_here_hint)).joinToString(" ")) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OwButton(stringResource(R.string.downloads), { nav.push(Route.Downloads) }, variant = Variant.Primary)
            // Nothing else can be tried: Android says when there is a network, and the switch is the user's.
            if (why == null || why == Why.SERVER_AWAY) {
                OwButton(stringResource(R.string.try_again), {
                    app.reach.hurry()
                    retry?.invoke()
                })
            }
        }
    }
}
