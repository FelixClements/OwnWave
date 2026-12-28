package io.github.felixclements.ownwave.ui.library

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.felixclements.ownwave.api.models.ArtistPage
import io.github.felixclements.ownwave.api.models.FollowedArtist
import io.github.felixclements.ownwave.api.models.ReleasePage
import io.github.felixclements.ownwave.api.models.SavedRelease
import io.github.felixclements.ownwave.ui.common.SwitchButton
import java.time.OffsetDateTime

val LocalYourMusic = staticCompositionLocalOf<YourMusic> { error("No YourMusic") }

/** Whether an item is on, with the user's last change. [was]: what its page says. */
@Composable
fun <T> KeptList<T>.on(id: String, was: Boolean?): Boolean {
    val known by known.collectAsStateWithLifecycle()
    val waiting by waiting.collectAsStateWithLifecycle()
    return remember(this, id, was, known, waiting) { isOn(id, was) }
}

@Composable
fun SaveButton(r: ReleasePage, modifier: Modifier = Modifier) {
    val releases = LocalYourMusic.current.releases
    val item = SavedRelease(r.id, r.title, r.songCount, OffsetDateTime.now(), r.albumArtist)
    SwitchButton(releases.on(r.id, r.saved), "Save", "Saved", "Save ${r.title}", { releases.set(item, it) }, modifier)
}

/** [ask] first, before the user unfollows. */
@Composable
fun FollowButton(a: ArtistPage, modifier: Modifier = Modifier, ask: (() -> Unit)? = null) {
    val artists = LocalYourMusic.current.artists
    SwitchButton(artists.on(a.id, a.followed), "Follow", "Following", "Follow ${a.name}", { if (!it && ask != null) ask() else artists.set(a.asFollowed(), it) }, modifier)
}

fun ArtistPage.asFollowed() = FollowedArtist(id, name, songCount, OffsetDateTime.now())
