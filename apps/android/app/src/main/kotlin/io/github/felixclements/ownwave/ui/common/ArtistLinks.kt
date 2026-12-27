package io.github.felixclements.ownwave.ui.common

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.theme.Ow

/**
 * A song's artists on one line, each name a link to their page (the web's `ArtistLinks`). [text] is
 * the credit as written, shown while the song's artists are not known. [album] follows, as a
 * link to its page when [releaseId] says which release that is.
 *
 * Each name is a button of its own for TalkBack, and Compose takes touches up to 48 dp around it. That
 * margin gives way only to a sibling, so inside something clickable put the click target beside the
 * links, not around them (see MiniPlayer). [linkPadding] makes the names themselves larger targets.
 */
@Composable
fun ArtistLinks(
    artists: List<CreditedArtist>?,
    text: String?,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 13.sp,
    color: Color = Ow.Muted,
    fontWeight: FontWeight? = null,
    underline: Boolean = false,
    album: String? = null,
    releaseId: String? = null,
    linkPadding: PaddingValues = PaddingValues(),
    onNavigate: () -> Unit = {},
) {
    val nav = LocalNavigator.current

    @Composable
    fun Part(part: String, modifier: Modifier = Modifier, decoration: TextDecoration? = null) = Text(
        part,
        modifier,
        color = color,
        fontSize = fontSize,
        fontWeight = fontWeight,
        textDecoration = decoration,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
    Row(modifier) {
        if (artists.isNullOrEmpty()) Part(text?.takeIf { it.isNotBlank() } ?: "Unknown artist", Modifier.padding(linkPadding))
        artists.orEmpty().forEachIndexed { i, a ->
            if (i > 0) Part(", ")
            Part(
                a.name,
                Modifier
                    .clickable(role = Role.Button, onClickLabel = "open artist") {
                        onNavigate()
                        nav.push(Route.Artist(a.id))
                    }
                    .padding(linkPadding),
                TextDecoration.Underline.takeIf { underline },
            )
        }
        when {
            album.isNullOrBlank() -> Unit
            releaseId == null -> Part(" · $album")
            else -> {
                Part(" · ")
                Part(
                    album,
                    Modifier
                        .clickable(role = Role.Button, onClickLabel = "open release") {
                            onNavigate()
                            nav.push(Route.Release(releaseId))
                        }
                        .padding(linkPadding),
                    TextDecoration.Underline.takeIf { underline },
                )
            }
        }
    }
}
