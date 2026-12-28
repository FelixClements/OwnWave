package io.github.felixclements.ownwave.ui.search

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.felixclements.ownwave.api.models.Artist
import io.github.felixclements.ownwave.api.models.PersonalPlaylistHit
import io.github.felixclements.ownwave.api.models.ReleaseHit
import io.github.felixclements.ownwave.api.models.SearchHit
import io.github.felixclements.ownwave.data.TopResult
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.SongPage
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.Art
import io.github.felixclements.ownwave.ui.common.ArtistLinks
import io.github.felixclements.ownwave.ui.common.ErrorText
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.MediaCard
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.PagePad
import io.github.felixclements.ownwave.ui.common.PlayButton
import io.github.felixclements.ownwave.ui.common.Query
import io.github.felixclements.ownwave.ui.common.SongMenu
import io.github.felixclements.ownwave.ui.common.SongMenuTarget
import io.github.felixclements.ownwave.ui.common.SongRows
import io.github.felixclements.ownwave.ui.common.aspectSquare
import io.github.felixclements.ownwave.ui.common.rememberSongMenu
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.playlists.LocalPersonalPlaylists
import io.github.felixclements.ownwave.ui.theme.Ow

/** One of the two requests of a search. [what] it loads. */
internal class Part(query: Query<*>, val what: String) {
    val waits = query.data == null && (query.error == null || query.fetching)
    val failed = query.data == null && !waits
    val again = query.refresh
}

/** What shows once there is nothing to wait for and nothing was found: [none], or that it could not be loaded. */
@Composable
internal fun Instead(part: Part, none: @Composable () -> Unit) {
    if (!part.failed) return none()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = PagePad),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ErrorText("Could not load ${part.what}", Modifier.weight(1f, fill = false))
        OwButton("Try again", part.again, small = true)
    }
}

@Composable
internal fun NoMatch(what: String) =
    Text("No $what match.", fontSize = 14.sp, color = Ow.Muted, modifier = Modifier.padding(horizontal = PagePad))

/** [content] in the place that [size] takes, whatever the size of the text, so that nothing moves when results come. */
@Composable
private fun Place(size: @Composable () -> Unit, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    Box(modifier) {
        Box(Modifier.alpha(0f).clearAndSetSemantics {}) { size() }
        content()
    }
}

private val CARD = RoundedCornerShape(8.dp)

// --- What a result is, and how it plays -------------------------------------------------------------

private fun reason(hit: SearchHit) = when (hit.reason) {
    SearchHit.Reason.STATION -> "Station"
    SearchHit.Reason.GENRE -> "Genre match"
    SearchHit.Reason.PLAYLIST -> "From a matching playlist"
    SearchHit.Reason.ARTIST -> "Has this artist"
}

internal fun subtitle(release: ReleaseHit) =
    listOfNotNull(release.albumArtist?.ifBlank { null }, Format.plural(release.songCount, "song")).joinToString(" · ")

/** What a card needs of a station, a playlist, an artist or a release: its page, its cover, and playing it without opening it. */
private class Result(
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
    val onPlay: () -> Unit,
) {
    /** For a screen reader. */
    val description get() = listOfNotNull(name, kind.lowercase(), about).joinToString()
    val playLabel get() = "${if (playing) "Pause" else "Play"} $what"
}

@Composable
private fun station(hit: SearchHit): Result {
    val player = LocalPlayer.current
    val id = hit.stationId.orEmpty()
    return Result(
        hit.title, "Station", reason(hit).takeIf { hit.reason != SearchHit.Reason.STATION }, LocalAppData.current.stationCover(id), RoundedCornerShape(6.dp), Route.Station(id),
        player.isActive(id), player.isPlaying(id), hit.title,
    ) { player.playOrToggle(id, hit.title) }
}

/** The songs of a playlist, an artist or a release that no page has read yet: the player reads them when it starts. */
@Composable
private fun unread(source: Source, name: String, kind: String, about: String?, art: String, shape: Shape, route: Route, what: String): Result {
    val player = LocalPlayer.current
    val active = player.isActive(source)
    return Result(name, kind, about, art, shape, route, active, active && player.state.isPlaying, what) {
        player.playOrToggle(SongList(source, SongPage(emptyList(), at = 0, next = 0, more = true)))
    }
}

/** A search does not say which version of a playlist it found, which its cover needs. The list of playlists does. */
@Composable
private fun playlist(p: PersonalPlaylistHit): Result {
    val all by LocalPersonalPlaylists.current.all.collectAsStateWithLifecycle()
    return unread(
        Source.personalPlaylist(p.id, p.name), p.name, "Your playlist", Format.plural(p.songCount, "song"),
        LocalAppData.current.personalPlaylistCover(p.id, all?.find { it.id == p.id }?.version), RoundedCornerShape(6.dp), Route.PersonalPlaylist(p.id), p.name,
    )
}

@Composable
private fun artist(a: Artist) = unread(
    Source.artist(a.id, a.name), a.name, "Artist", a.songCount?.let { Format.plural(it, "song") },
    LocalAppData.current.artistCover(a.id), CircleShape, Route.Artist(a.id), "songs by ${a.name}",
)

@Composable
private fun release(r: ReleaseHit) = unread(
    Source.release(r.id, r.title), r.title, "Release", subtitle(r), LocalAppData.current.releaseCover(r.id), RoundedCornerShape(6.dp), Route.Release(r.id), r.title,
)

// --- Cards ------------------------------------------------------------------------------------------

@Composable
internal fun StationHitCard(hit: SearchHit, used: () -> Unit) = Card(station(hit), used)

@Composable
internal fun PlaylistCard(p: PersonalPlaylistHit, used: () -> Unit) = Card(playlist(p), used)

@Composable
internal fun ArtistCard(a: Artist, used: () -> Unit) = Card(artist(a), used)

@Composable
internal fun ReleaseCard(r: ReleaseHit, used: () -> Unit) = Card(release(r), used)

@Composable
private fun Card(result: Result, used: () -> Unit) {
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
        overlay = {
            PlayButton(
                playing = result.playing,
                label = result.playLabel,
                onClick = {
                    used()
                    result.onPlay()
                },
                size = 44.dp,
                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp),
            )
        },
    )
}

@Composable
internal fun CardPlace() = Box(Modifier.padding(12.dp).fillMaxWidth().aspectSquare().clip(CARD).background(Ow.Card))

/** As high as a row of songs. */
@Composable
internal fun SongPlace() {
    Place(
        size = {
            Column(Modifier.padding(vertical = 12.dp)) {
                Text(" ", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text(" ", fontSize = 13.sp)
            }
        },
        modifier = Modifier.fillMaxWidth().padding(horizontal = PagePad),
    ) { Box(Modifier.matchParentSize().padding(vertical = 4.dp).clip(CARD).background(Ow.Card)) }
}

// --- Stations, in one row that scrolls ----------------------------------------------------------------

@Composable
private fun TileText(name: String, about: String, modifier: Modifier = Modifier, active: Boolean = false) {
    Column(modifier) {
        Text(name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = if (active) Ow.Accent else Ow.Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(about, fontSize = 13.sp, color = Ow.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** As high as a tile: the cover, or the text when that is large. */
@Composable
private fun TilePlace(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) = Place(
    size = {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.height(60.dp))
            TileText(" ", " ")
        }
    },
    modifier = modifier,
    content = content,
)

@Composable
internal fun StationTiles(stations: List<SearchHit>, used: () -> Unit) {
    val nav = LocalNavigator.current
    LazyRow(contentPadding = PaddingValues(horizontal = PagePad), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(stations, key = { it.stationId.orEmpty() }) { hit ->
            val result = station(hit)
            TilePlace(
                Modifier.fillParentMaxWidth(if (stations.size == 1) 1f else 0.85f).widthIn(max = 320.dp).clip(CARD).background(Ow.Card).clickable {
                    used()
                    nav.push(result.route)
                }.semantics { contentDescription = result.description },
            ) {
                Row(
                    Modifier.matchParentSize().padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Art(result.art, result.name, Modifier.size(60.dp))
                    TileText(result.name, reason(hit), Modifier.weight(1f), result.active)
                    PlayButton(
                        result.playing,
                        result.playLabel,
                        {
                            used()
                            result.onPlay()
                        },
                        size = 48.dp,
                    )
                }
            }
        }
    }
}

/** What shows without a station, as high as the tiles. */
@Composable
internal fun NoStationTiles(part: Part) {
    TilePlace(Modifier.fillMaxWidth()) {
        if (part.waits) {
            Box(Modifier.matchParentSize().padding(horizontal = PagePad).clip(CARD).background(Ow.Card))
        } else {
            Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterStart) { Instead(part) { NoMatch("stations") } }
        }
    }
}

// --- The top result --------------------------------------------------------------------------------------

private val TOP_TITLE = TextStyle(fontSize = 24.sp, lineHeight = 28.sp, fontWeight = FontWeight.Black)
private val TOP_ART = 96.dp

@Composable
private fun Pill(text: String) = Text(
    text,
    fontSize = 12.sp,
    fontWeight = FontWeight.Bold,
    maxLines = 1,
    modifier = Modifier.clip(CircleShape).background(Ow.Base).padding(horizontal = 10.dp, vertical = 4.dp),
)

/** A card for any result, or none: they are all as high as one with a title of two lines. */
@Composable
internal fun TopPlace(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit = {}) = Place(
    size = {
        Column(Modifier.padding(20.dp)) {
            Spacer(Modifier.height(TOP_ART + 20.dp))
            Text("\n", style = TOP_TITLE)
            Box(Modifier.padding(top = 8.dp)) { Pill(" ") }
        }
    },
    modifier = modifier.fillMaxWidth().clip(CARD).background(Ow.Card),
    content = content,
)

@Composable
internal fun TopCard(top: TopResult?, rows: SongRows, used: () -> Unit) {
    when (top) {
        null -> TopPlace {
            Text("No top result.", fontSize = 14.sp, color = Ow.Muted, modifier = Modifier.align(Alignment.CenterStart).padding(horizontal = 20.dp))
        }
        is TopResult.OfStation -> TopPage(station(top.hit), used)
        is TopResult.OfPlaylist -> TopPage(playlist(top.playlist), used)
        is TopResult.OfArtist -> TopPage(artist(top.artist), used)
        is TopResult.OfRelease -> TopPage(release(top.release), used)
        is TopResult.OfSong -> rows.list.songs.find { it.id == top.song.id }?.let { TopSong(it, rows, used) }
    }
}

@Composable
private fun BoxScope.TopContent(art: String, shape: Shape, name: String, active: Boolean, kind: String, about: @Composable () -> Unit) {
    Column(Modifier.matchParentSize().padding(20.dp), verticalArrangement = Arrangement.SpaceBetween) {
        Art(art, name, Modifier.size(TOP_ART).shadow(8.dp, shape), shape)
        // Not under the play button.
        Column(Modifier.padding(end = 60.dp)) {
            Text(name, style = TOP_TITLE, color = if (active) Ow.Accent else Ow.Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill(kind)
                about()
            }
        }
    }
}

/** The best match, when it is something with a page of its own. */
@Composable
private fun TopPage(result: Result, used: () -> Unit) {
    val nav = LocalNavigator.current
    TopPlace(
        Modifier.clickable {
            used()
            nav.push(result.route)
        }.semantics { contentDescription = result.description },
    ) {
        TopContent(result.art, result.shape, result.name, result.active, result.kind) {
            result.about?.let { Text(it, fontSize = 14.sp, color = Ow.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        PlayButton(
            result.playing,
            result.playLabel,
            {
                used()
                result.onPlay()
            },
            Modifier.align(Alignment.BottomEnd).padding(20.dp),
            size = 48.dp,
        )
    }
}

/** A song has no page: the card plays it, and links to its artists and its release. */
@Composable
private fun TopSong(song: Song, rows: SongRows, used: () -> Unit) {
    val current = rows.isCurrent(song.row)
    val menu = rememberSongMenu()
    val target = SongMenuTarget(song.title, song, rows.list.source)
    val play = {
        used()
        rows.press(song.row)
    }
    if (menu.open != null) LaunchedEffect(Unit) { used() }
    TopPlace {
        // Under the links, so that they stay on their own.
        Box(
            Modifier.matchParentSize().combinedClickable(
                role = Role.Button,
                onLongClickLabel = "open the menu",
                onLongClick = { menu.open = target },
                onClick = play,
            ).semantics { contentDescription = rows.label(song, "song") },
        )
        TopContent(LocalAppData.current.trackCover(song.id), RoundedCornerShape(6.dp), song.title, current, "Song") {
            ArtistLinks(song.artists, song.artist, fontSize = 14.sp, album = song.album, releaseId = song.releaseId, onNavigate = used)
        }
        SongMenu(target, Modifier.align(Alignment.TopEnd).padding(8.dp), menu, size = 48.dp)
        // The card says it already.
        PlayButton(current && rows.isPlaying, "", play, Modifier.align(Alignment.BottomEnd).padding(20.dp).clearAndSetSemantics {}, size = 48.dp)
    }
}
