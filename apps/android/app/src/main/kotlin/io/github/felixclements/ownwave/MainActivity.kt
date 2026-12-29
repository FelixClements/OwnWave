package io.github.felixclements.ownwave

import android.app.SearchManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import io.github.felixclements.ownwave.auth.SessionState
import io.github.felixclements.ownwave.playback.PlaybackService
import io.github.felixclements.ownwave.ui.SignedInApp
import io.github.felixclements.ownwave.ui.login.LoginScreen
import io.github.felixclements.ownwave.ui.theme.Ow
import io.github.felixclements.ownwave.ui.theme.OwnWaveTheme

class MainActivity : ComponentActivity() {
    /** A controller for a voice request, kept until the activity ends so the play command is not dropped. */
    private var voiceController: ListenableFuture<MediaController>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The app is always dark: without these the icons of the bars go by the theme of the phone. "Auto" for
        // the lower one keeps the shade behind the three buttons, which lie over the songs of Now Playing.
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.auto(BUTTON_SHADE, BUTTON_SHADE) { true })
        if (savedInstanceState == null) handleVoiceSearch(intent)
        val app = container
        setContent {
            OwnWaveTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    val state by app.sessionStore.state.collectAsStateWithLifecycle()
                    val signingOut by app.signingOut.collectAsStateWithLifecycle()
                    when (val s = state) {
                        SessionState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                        SessionState.SignedOut -> LoginScreen()
                        is SessionState.SignedIn -> if (signingOut) {
                            SigningOut()
                        } else {
                            key(s.session.userId) {
                                // The pages and the text one user left open are not for the next one.
                                SignedInApp(session = s.session)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        container.reach.watch(this, true)
        container.reach.hurry()
        container.outbox.hurry()
        container.downloads.hurry()
    }

    override fun onStop() {
        container.reach.watch(this, false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleVoiceSearch(intent)
    }

    override fun onDestroy() {
        voiceController?.let(MediaController::releaseFuture)
        super.onDestroy()
    }

    /** For the few seconds that the last likes and plays get. */
    @Composable
    private fun SigningOut() {
        Column(
            Modifier.fillMaxSize().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            Alignment.CenterHorizontally,
        ) {
            CircularProgressIndicator()
            Text(stringResource(R.string.signing_out), fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.signing_out_detail), color = Ow.Muted, fontSize = 14.sp)
        }
    }

    /**
     * "Play techno on OwnWave" from the Assistant on the phone. The service picks the station
     * (see PlaybackService.onSetMediaItems); an empty query resumes the last one.
     */
    private fun handleVoiceSearch(intent: Intent?) {
        if (intent?.action != MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH) return
        val query = intent.getStringExtra(SearchManager.QUERY).orEmpty()
        voiceController?.let(MediaController::releaseFuture)
        val future = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java)))
            .buildAsync()
        voiceController = future
        future.addListener(
            {
                val controller = runCatching { future.get() }.getOrNull() ?: return@addListener
                controller.setMediaItem(
                    MediaItem.Builder()
                        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery(query).build())
                        .build(),
                )
                controller.prepare()
                controller.play()
            },
            ContextCompat.getMainExecutor(this),
        )
    }

    private companion object {
        /** Behind the three buttons before Android 10. Later ones draw their own. */
        val BUTTON_SHADE = Color.argb(0x80, 0x1b, 0x1b, 0x1b)
    }
}
