package io.github.felixclements.ownwave.ui.common

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import io.github.felixclements.ownwave.api.models.FollowedArtist
import io.github.felixclements.ownwave.api.models.PersonalPlaylist
import io.github.felixclements.ownwave.api.models.SavedRelease
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.SongPage
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.player.LocalPlayer

/** What a card needs of a station, a playlist, an artist or a release: its page, its cover, and playing it without opening it. */
internal class CardContent(
    val name: String,
    val kind: String,
    val about: String?,
    val art: String,
    val shape: Shape,
    val route: Route,
    val active: Boolean,
    val playing: Boolean,
    /** "songs by Oxia" for an artist. */
    val what: String,
    /** Null when there is nothing to play. */
    val onPlay: (() -> Unit)?,
) {
    /** For a screen reader. */
    val description get() = listOfNotNull(name, kind.lowercase(), about).joinToString()
    val playLabel get() = "${if (playing) "Pause" else "Play"} $what"
}

/** The songs of a playlist, an artist or a release that no page has read yet: the player reads them when it starts. */
@Composable
internal fun unread(source: Source, name: String, kind: String, about: String?, art: String, shape: Shape, route: Route, what: String, playable: Boolean = true): CardContent {
    val player = LocalPlayer.current
    val active = player.isActive(source)
    val play = { player.playOrToggle(SongList(source, SongPage(emptyList(), at = 0, next = 0, more = true))) }
    return CardContent(name, kind, about, art, shape, route, active, active && player.state.isPlaying, what, play.takeIf { playable })
}

@Composable
internal fun PlayableCard(result: CardContent, used: () -> Unit = {}) {
    val nav = LocalNavigator.current
    MediaCard(
        art = result.art,
        name = result.name,
        subtitle = result.about ?: result.kind,
        onClick = {
            used()
            nav.push(result.route)
        },
        highlight = result.active,
        shape = result.shape,
        description = result.description,
        overlay = result.onPlay?.let { play ->
            {
                PlayButton(
                    playing = result.playing,
                    label = result.playLabel,
                    onClick = {
                        used()
                        play()
                    },
                    size = 44.dp,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp),
                )
            }
        },
    )
}

@Composable
fun PersonalPlaylistCard(p: PersonalPlaylist) = PlayableCard(
    unread(
        Source.personalPlaylist(p.id, p.name), p.name, "Your playlist", Format.plural(p.songCount, "song"),
        LocalAppData.current.personalPlaylistCover(p.id, p.version), RoundedCornerShape(6.dp), Route.PersonalPlaylist(p.id), p.name, playable = p.songCount > 0,
    ),
)

@Composable
fun SavedReleaseCard(r: SavedRelease) = PlayableCard(
    unread(
        Source.release(r.id, r.title), r.title, "Release", listOfNotNull(r.albumArtist?.ifBlank { null }?.let(Format::isolated), r.year, Format.plural(r.songCount, "song")).joinToString(" · "),
        LocalAppData.current.releaseCover(r.id), RoundedCornerShape(6.dp), Route.Release(r.id), r.title, playable = r.songCount > 0,
    ),
)

/** The songs of an artist can all be gone while they are followed. */
@Composable
fun FollowedArtistCard(a: FollowedArtist) = PlayableCard(
    unread(
        Source.artist(a.id, a.name), a.name, "Artist", if (a.songCount > 0) Format.plural(a.songCount, "song") else "No songs right now",
        LocalAppData.current.artistCover(a.id), CircleShape, Route.Artist(a.id), "songs by ${a.name}", playable = a.songCount > 0,
    ),
)
