package io.github.felixclements.ownwave.ui.offline

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.container
import io.github.felixclements.ownwave.ui.common.ErrorText
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.OwDialog
import io.github.felixclements.ownwave.ui.common.OwTextField
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.login.LoginViewModel
import io.github.felixclements.ownwave.ui.theme.Ow

/**
 * Asks once to sign in again when the server has ended the session, over whatever is open. What plays
 * goes on. After "Later" the [OfflineLine] still has the button: it calls what this returns.
 */
@Composable
fun rememberSignInAgain(session: Session): () -> Unit {
    val isExpired by LocalContext.current.container.sessionStore.isExpired.collectAsStateWithLifecycle()
    var asks by rememberSaveable { mutableStateOf(false) }
    var asked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(isExpired) {
        asks = isExpired && (asks || !asked)
        asked = isExpired
    }
    if (asks && isExpired) SignInAgain(session) { asks = false }
    return { asks = true }
}

@Composable
private fun SignInAgain(session: Session, onLater: () -> Unit) {
    val app = LocalContext.current.container
    val vm: LoginViewModel = viewModel(
        key = "again ${session.server} ${session.userId}",
        factory = viewModelFactory { initializer { LoginViewModel(app.accountRepository, app.sessionStore, session.server.toString(), session.username) } },
    )
    val state by vm.state.collectAsStateWithLifecycle()
    val allowNetwork = rememberLocalNetworkAccess(state.needsNetwork, onAllowed = vm::submit)
    OwDialog(
        stringResource(R.string.sign_in_again),
        onDismiss = onLater,
        footer = {
            OwButton(stringResource(R.string.sign_in_later), onLater, variant = Variant.Ghost)
            OwButton(stringResource(R.string.login_submit), vm::submit, variant = Variant.Primary, enabled = state.canSubmit || state.busy, loading = state.busy)
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(R.string.sign_in_again_hint), fontSize = 15.sp)
            Text(session.server.toString().removeSuffix("/"), fontSize = 13.sp, color = Ow.Muted)
            OwTextField(state.username, vm::onUsername, label = stringResource(R.string.login_username), keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next)
            OwTextField(state.password, vm::onPassword, label = stringResource(R.string.login_password), password = true, imeAction = ImeAction.Go, onDone = vm::submit)
            ErrorText(state.error?.let { stringResource(it) })
            if (state.needsNetwork) OwButton(stringResource(R.string.local_network_allow), allowNetwork, small = true)
        }
    }
}
