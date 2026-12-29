package io.github.felixclements.ownwave.ui.artists

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.felixclements.ownwave.api.models.ArtistPage
import io.github.felixclements.ownwave.api.models.ArtistRelease
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.data.songs
import io.github.felixclements.ownwave.data.toSong
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LibraryTab
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.Art
import io.github.felixclements.ownwave.ui.common.Empty
import io.github.felixclements.ownwave.ui.common.ErrorText
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.HeroHeader
import io.github.felixclements.ownwave.ui.common.ListButtons
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.OwDialog
import io.github.felixclements.ownwave.ui.common.PagePad
import io.github.felixclements.ownwave.ui.common.SongRow
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.common.TopSpacer
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.common.aspectSquare
import io.github.felixclements.ownwave.ui.common.rememberArtColor
import io.github.felixclements.ownwave.ui.common.rememberArtist
import io.github.felixclements.ownwave.ui.common.rememberGenreNames
import io.github.felixclements.ownwave.ui.common.rememberMutation
import io.github.felixclements.ownwave.ui.common.rememberSongRows
import io.github.felixclements.ownwave.ui.library.FollowButton
import io.github.felixclements.ownwave.ui.library.LocalYourMusic
import io.github.felixclements.ownwave.ui.library.asFollowed
import io.github.felixclements.ownwave.ui.offline.DownloadedPage
import io.github.felixclements.ownwave.ui.offline.showsDownloads
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.rememberPageListState
import io.github.felixclements.ownwave.ui.theme.Ow

/** How many releases, and how many songs of each, show before the buttons for more. */
private const val RELEASES = 5
private const val SONGS = 3

/** apps/web/src/pages/Artist.tsx: an artist's songs by release, which play from the one that is tapped, and a station of them. */
@Composable
fun ArtistScreen(id: String) {
    val app = LocalAppData.current
    val artist = rememberArtist(id)
    var allReleases by rememberSaveable { mutableStateOf(false) }
    var openReleases by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val a = artist.data
    val color = rememberArtColor(app.artistCover(id), a?.name ?: id)
    // First: an artist who lost all songs can still be here from an earlier visit.
    val gone = artist.errorCode == 400 || artist.errorCode == 404
    val refresh by rememberUpdatedState(artist.refresh)
    val yourMusic = LocalYourMusic.current
    LaunchedEffect(yourMusic, id) { yourMusic.artists.outdated.collect { if (it == id) refresh() } }
    val listState = rememberPageListState()
    if (showsDownloads(artist)) return DownloadedPage(Source.artist(id, ""), listState, artist.refresh)
    if (gone || a == null) {
        Column(Modifier.fillMaxSize()) {
            TopSpacer()
            when {
                gone -> Empty("Artist not found", body = "No song in the library credits them any more.")
                artist.fetching -> Spinner()
                else -> Empty("Could not load this artist", body = artist.error, action = { OwButton("Try again", artist.refresh) })
            }
        }
        return
    }
    // All songs, also those that are not shown yet.
    val list = remember(a) { SongList.whole(Source.artist(a.id, a.name), a.songs()) }
    val rows = rememberSongRows(list)
    val releases = if (allReleases) a.releases else a.releases.take(RELEASES)

    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        item(key = "hero") {
            HeroHeader(
                color = color,
                art = { Art(app.artistCover(a.id), a.name, Modifier.fillMaxWidth().aspectSquare()) },
                kind = "Artist",
                title = a.name,
                meta = { ArtistMeta(a) },
            )
        }
        item(key = "station") { StationActions(a, list) }
        releases.forEach { r ->
            val key = r.id ?: "none"
            val songs = if (key in openReleases) r.songs else r.songs.take(SONGS)
            val more = r.songs.size - songs.size
            item(key = "r-$key") { ReleaseHeader(r) }
            itemsIndexed(songs, key = { i, t -> "$key-${t.id}-$i" }) { i, t ->
                SongRow(t.toSong(), rows, index = i + 1, withCover = false) { Text(Format.duration(t.durationSeconds), fontSize = 13.sp, color = Ow.Muted) }
            }
            item(key = "more-$key") {
                if (more > 0) {
                    OwButton(
                        "Show $more more",
                        { openReleases = openReleases + key },
                        Modifier.padding(start = 4.dp).semantics { contentDescription = "Show $more more of ${r.name}" },
                        variant = Variant.Ghost,
                        small = true,
                    )
                }
                Spacer(Modifier.height(24.dp))
            }
        }
        if (releases.size < a.releases.size) {
            item(key = "releases") {
                OwButton("Show ${Format.plural(a.releases.size - releases.size, "more release")}", { allReleases = true }, Modifier.padding(horizontal = PagePad))
            }
        }
        if (a.releases.isEmpty()) {
            item(key = "empty") { Empty("No songs right now", body = "${a.name} has no songs in the library right now.") }
        }
        item(key = "end") { Spacer(Modifier.height(32.dp)) }
    }
}

private val ArtistRelease.name get() = title ?: "Songs without a release"

/** "42 songs • 12 releases • House, Techno", each genre a link to its page. */
@Composable
private fun ArtistMeta(a: ArtistPage) {
    val nav = LocalNavigator.current
    val genreName = rememberGenreNames()
    // The songs without a release come as one more group.
    val released = a.releases.count { it.id != null }
    val link = TextLinkStyles(SpanStyle(fontWeight = FontWeight.SemiBold, textDecoration = TextDecoration.Underline))
    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(Format.plural(a.songCount, "song")) }
            if (released > 0) append("  •  ${Format.plural(released, "release")}")
            a.mainGenres.forEachIndexed { i, g ->
                append(if (i == 0) "  •  " else ", ")
                withLink(LinkAnnotation.Clickable(g, link) { nav.push(Route.Genre(g)) }) { append(genreName(g)) }
            }
        },
        fontSize = 14.sp,
        textAlign = TextAlign.Center,
    )
}

/** Starts the artist station, or plays the one the user already has and links to it. Next to it, follows the artist. Then the songs as a list. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StationActions(a: ArtistPage, list: SongList) {
    val player = LocalPlayer.current
    val nav = LocalNavigator.current
    val save = rememberMutation()
    val station = a.station
    val playing = station != null && player.isPlaying(station.id)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = PagePad, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Arrangement.spacedBy(8.dp)) {
            // Without songs a station plays nothing.
            if (a.songCount > 0) OwButton(
                if (playing) "Pause" else "Start station",
                {
                    if (station != null) {
                        player.playOrToggle(station.id, station.name)
                    } else {
                        save.run<Station>(onSuccess = { player.play(it.id, it.name) }) { stations.createArtistStation(session, a.id).onSuccess(::stationSaved) }
                    }
                },
                Modifier.weight(1f),
                variant = Variant.Primary,
                loading = save.pending,
                icon = if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
            )
            Follow(a)
        }
        Text(
            "Following is for new songs by them in this library. Nothing outside it is looked up.",
            fontSize = 13.sp,
            color = Ow.Muted,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp).widthIn(max = 420.dp),
        )
        if (station != null) {
            Text(
                "Go to your artist station",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 4.dp).clickable(role = Role.Button) { nav.push(Route.Station(station.id)) }.padding(12.dp),
            )
        }
        if (list.songs.isNotEmpty()) ListButtons(list, "songs by ${a.name}", Modifier.padding(top = 12.dp))
        ErrorText(save.error, Modifier.padding(top = 12.dp))
    }
}

/**
 * Follows the artist. One without songs is only there for who follows them or has their station:
 * without either their page is gone, and they cannot be followed again. So this asks first, and
 * leaves the page then.
 */
@Composable
private fun Follow(a: ArtistPage) {
    val nav = LocalNavigator.current
    val artists = LocalYourMusic.current.artists
    var asking by rememberSaveable { mutableStateOf(false) }
    FollowButton(a, ask = if (a.songCount == 0 && a.station == null) ({ asking = true }) else null)
    if (!asking) return
    val close = { asking = false }
    OwDialog(
        "Unfollow ${Format.quoted(a.name)}?",
        close,
        footer = {
            OwButton("Cancel", close, variant = Variant.Ghost)
            OwButton(
                "Unfollow",
                {
                    close()
                    artists.set(a.asFollowed(), false)
                    if (nav.previous.let { it is Route.Library || it is Route.LibraryList }) nav.back() else nav.replace(Route.LibraryList(LibraryTab.Artists))
                },
                variant = Variant.Danger,
            )
        },
    ) {
        Text("They have no songs in the library right now, so this page goes too. You can follow them again once they have songs here.", fontSize = 15.sp)
    }
}

@Composable
private fun ReleaseHeader(r: ArtistRelease) {
    val app = LocalAppData.current
    val nav = LocalNavigator.current
    val id = r.id
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .clip(RoundedCornerShape(6.dp))
            // The songs without a release have no page.
            .then(if (id != null) Modifier.clickable(role = Role.Button, onClickLabel = "open release") { nav.push(Route.Release(id)) } else Modifier)
            .padding(8.dp)
            .semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Art(r.songs.firstOrNull()?.let { app.trackCover(it.id) }, r.name, Modifier.size(48.dp))
        Column(Modifier.weight(1f)) {
            Text(r.name, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(Format.plural(r.songs.size, "song"), fontSize = 13.sp, color = Ow.Muted)
        }
    }
}
