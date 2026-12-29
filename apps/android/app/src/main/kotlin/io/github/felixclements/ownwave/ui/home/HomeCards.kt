package io.github.felixclements.ownwave.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.api.models.HomeItem
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.data.Daily
import io.github.felixclements.ownwave.data.HomeItems
import io.github.felixclements.ownwave.data.aboutDaily
import io.github.felixclements.ownwave.data.aboutStation
import io.github.felixclements.ownwave.data.madeForYou
import io.github.felixclements.ownwave.downloads.DownloadList
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.Art
import io.github.felixclements.ownwave.ui.common.CardContent
import io.github.felixclements.ownwave.ui.common.Colors
import io.github.felixclements.ownwave.ui.common.Cover
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.LARGE_TEXT
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.PlayableCard
import io.github.felixclements.ownwave.ui.common.aspectSquare
import io.github.felixclements.ownwave.ui.common.toColor
import io.github.felixclements.ownwave.ui.common.unread
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.theme.Ow

private val SQUARE = RoundedCornerShape(6.dp)

/** How many cards are beside each other. A card is never so narrow that it does not say what it is. */
fun cardColumns(width: Dp): Int = (width / 180.dp).toInt().coerceIn(2, 6)

/** How many of the low rows of Jump back in are. With large text there is no room for two on a phone. */
fun tileColumns(width: Dp, fontScale: Float): Int = when {
    width >= 840.dp -> 3
    width < 320.dp || (fontScale >= LARGE_TEXT && width < 600.dp) -> 1
    else -> 2
}

/** What a card of Home needs, for each type of item. [here]: what can start without the server, or null while that can be asked. */
@Composable
internal fun homeCard(item: HomeItem, made: Station?, here: Set<String>?): CardContent {
    val app = LocalAppData.current
    val id = item.id.orEmpty()
    val station = item.station
    val songs = item.songCount?.let { Format.plural(it, "song") }
    val playable = item.songCount != 0
    fun about(what: String) = listOfNotNull(what, songs).joinToString(" · ")
    return when (item.type) {
        HomeItems.RELEASE -> unread(
            Source.release(id, item.title), item.title, "Release", listOfNotNull(item.albumArtist?.ifBlank { null }?.let(Format::isolated), songs).joinToString(" · ").ifEmpty { null },
            app.releaseCover(id), SQUARE, Route.Release(id), item.title, playable,
        ).orAway(Source.release(id, item.title), here)
        HomeItems.PLAYLIST -> unread(
            Source.playlist(id, item.title), item.title, "Spotify playlist", about("Spotify playlist"),
            app.playlistCover(id).takeIf { item.hasCover == true }, SQUARE, Route.Playlist(id), item.title, playable,
        ).orAway(Source.playlist(id, item.title), here)
        HomeItems.PERSONAL_PLAYLIST -> unread(
            Source.personalPlaylist(id, item.title), item.title, "Your playlist", about("Your playlist"),
            app.personalPlaylistCover(id, item.version), SQUARE, Route.PersonalPlaylist(id), item.title, playable,
        ).orAway(Source.personalPlaylist(id, item.title), here)
        HomeItems.ARTIST -> unread(
            Source.artist(id, item.title), item.title, "Artist", songs, app.artistCover(id), CircleShape, Route.Artist(id), "songs by ${item.title}", playable,
        ).orAway(Source.artist(id, item.title), here)
        HomeItems.TRY_ARTIST -> toTry(item, made, here)
        else -> {
            val s = station!!
            val isDaily = item.madeForYou != null
            val artwork: @Composable () -> Unit = { DailyArt(item, app.stationCover(s)) }
            stationCard(s, item.title, if (isDaily) aboutDaily(item) else aboutStation(item), artwork.takeIf { isDaily }).orAway(Source.station(s.id), here)
        }
    }
}

/** A list without a song on the phone cannot play now. */
@Composable
private fun CardContent.orAway(source: Source, here: Set<String>?) =
    if (here == null || DownloadList.keyOf(source) in here) this else away(stringResource(R.string.offline_not_here))

@Composable
private fun stationCard(s: Station, name: String, about: String, artwork: (@Composable () -> Unit)?): CardContent {
    val player = LocalPlayer.current
    return CardContent(
        name, "Station", about, LocalAppData.current.stationCover(s), SQUARE, Route.Station(s.id), player.isActive(s.id), player.isPlaying(s.id), name,
        onPlay = { player.playOrToggle(s.id, name) }, artwork = artwork,
    )
}

/**
 * An artist to start a station of. One press makes the station and plays it. The card stays then, and is
 * that of the station: the user may still be at it. The rest of the card leads to the artist, before and after.
 */
@Composable
private fun toTry(item: HomeItem, made: Station?, here: Set<String>?): CardContent {
    val player = LocalPlayer.current
    val nav = LocalNavigator.current
    val id = item.id.orEmpty()
    val cover = LocalAppData.current.artistCover(id)
    val isStarting = player.starting == id
    val of = item.songCount?.let { Format.plural(it, "song") } ?: "their songs"
    return CardContent(
        name = item.title,
        kind = if (made != null) "Artist" else "Artist to start a station of",
        about = if (isStarting) "Starting…" else if (made != null) "Go to your artist station" else "New station · $of and similar ones",
        art = cover,
        shape = SQUARE,
        route = Route.Artist(id),
        active = made != null && player.isActive(made.id),
        playing = made != null && player.isPlaying(made.id),
        what = made?.name ?: item.title,
        onPlay = { if (made != null) player.playOrToggle(made.id, made.name) else player.startArtistStation(id) },
        onAbout = made?.takeIf { !isStarting }?.let { { nav.push(Route.Station(it.id)) } },
        startLabel = if (made == null) "Start a station of ${item.title}" else null,
    ).let {
        if (here == null || (made != null && DownloadList.keyOf(Source.station(made.id)) in here)) it else it.away(stringResource(if (made != null) R.string.offline_not_here else R.string.offline_to_try))
    }
}

@Composable
internal fun HomeCard(item: HomeItem, made: Station?, here: Set<String>?) = PlayableCard(homeCard(item, made, here), minLines = 2)

/** The artwork of a daily station: its genre in large letters on the colour of the genre, which runs into the cover (as on the web). */
@Composable
private fun DailyArt(item: HomeItem, cover: String) {
    val type = item.madeForYou?.type
    val text = item.genre?.name?.ifBlank { null } ?: item.title.removeSuffix(" daily mix")
    val isRediscover = type == Daily.REDISCOVER
    val color = (if (isRediscover) Colors.FALLBACK else Colors.nameColor(text)).toColor()
    val ink = if (isRediscover) Color.Black else Color.White
    BoxWithConstraints(Modifier.fillMaxWidth().aspectSquare().shadow(8.dp, SQUARE).clip(SQUARE).background(color).clearAndSetSemantics {}) {
        // A part of the picture: as large as the card, whatever the size of the text on the page.
        fun part(of: Float) = maxWidth * of
        val density = LocalDensity.current
        val large = with(density) { part(0.14f).toSp() }
        val small = with(density) { maxOf(10.dp, part(0.07f)).toSp() }
        Cover(cover)
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.45f to color, 1f to color.copy(alpha = 0.15f))))
        Column(Modifier.padding(part(0.08f))) {
            Text(if (type == Daily.MIX) "Daily mix" else "New every day", color = ink.copy(alpha = 0.8f), fontSize = small, lineHeight = 1.25.em, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(
                text,
                color = ink,
                fontSize = large,
                lineHeight = 1.05.em,
                letterSpacing = (-0.025).em,
                fontWeight = FontWeight.Black,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = part(0.02f)),
            )
        }
    }
}

/** The same as a low row, for Jump back in: its cover is the play button, and it has two lines for its name. */
@Composable
internal fun HomeTile(item: HomeItem, made: Station?, here: Set<String>?, modifier: Modifier = Modifier) {
    val nav = LocalNavigator.current
    val card = homeCard(item, made, here)
    Row(
        modifier.clip(SQUARE).background(Color.White.copy(alpha = 0.07f)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(TILE), contentAlignment = Alignment.Center) {
            Art(card.art, card.name, Modifier.fillMaxSize().alpha(if (card.isAway) 0.35f else 1f), RectangleShape)
            card.onPlay?.let { play ->
                Box(Modifier.fillMaxSize().clickable(role = Role.Button, onClick = play).semantics { contentDescription = card.playLabel }, contentAlignment = Alignment.Center) {
                    Box(Modifier.size(32.dp).shadow(4.dp, CircleShape).background(Ow.Accent, CircleShape), contentAlignment = Alignment.Center) {
                        Icon(if (card.playing) Icons.Default.Pause else Icons.Default.PlayArrow, contentDescription = null, tint = Color.Black, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
        Column(
            Modifier
                .weight(1f)
                .heightIn(min = TILE)
                .clickable { nav.push(card.route) }
                .semantics { contentDescription = card.description }
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                card.name,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                lineHeight = 16.sp,
                color = if (card.active) Ow.Accent else if (card.isAway) Ow.Muted else Ow.Ink,
                maxLines = if (card.isAway) 1 else 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (card.isAway) Text(card.about.orEmpty(), fontSize = 12.sp, lineHeight = 16.sp, color = Ow.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private val TILE = 56.dp
