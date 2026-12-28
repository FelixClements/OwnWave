package io.github.felixclements.ownwave.ui.releases

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.api.models.ReleasePage
import io.github.felixclements.ownwave.data.discsOf
import io.github.felixclements.ownwave.data.inOrder
import io.github.felixclements.ownwave.data.toSong
import io.github.felixclements.ownwave.playback.SongList
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.Art
import io.github.felixclements.ownwave.ui.common.Empty
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.HeroHeader
import io.github.felixclements.ownwave.ui.common.ListButtons
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.PagePad
import io.github.felixclements.ownwave.ui.common.SongRow
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.common.TopSpacer
import io.github.felixclements.ownwave.ui.common.aspectSquare
import io.github.felixclements.ownwave.ui.common.rememberArtColor
import io.github.felixclements.ownwave.ui.common.rememberRelease
import io.github.felixclements.ownwave.ui.common.rememberSongRows
import io.github.felixclements.ownwave.ui.playlists.LocalPersonalPlaylists
import io.github.felixclements.ownwave.ui.playlists.ToAdd
import io.github.felixclements.ownwave.ui.rememberPageListState
import io.github.felixclements.ownwave.ui.theme.Ow

/** A longer title is written smaller. */
private const val LONG_TITLE = 40

/** apps/web/src/pages/Release.tsx: a release's songs by disc, which play in that order from the one that is tapped. */
@Composable
fun ReleaseScreen(id: String) {
    val app = LocalAppData.current
    val playlists = LocalPersonalPlaylists.current
    val release = rememberRelease(id)
    val r = release.data
    // First: a release that a scan has removed can still be here from an earlier visit.
    val gone = release.errorCode == 400 || release.errorCode == 404
    val color = rememberArtColor(app.releaseCover(id), r?.title ?: id)
    if (gone || r == null) {
        Column(Modifier.fillMaxSize()) {
            TopSpacer()
            when {
                gone -> Empty(
                    "Release not found",
                    body = "It is not in the library any more, or a scan has filed its songs anew. Search for it to find it again.",
                )
                release.fetching -> Spinner()
                else -> Empty("Could not load this release", body = release.error, action = { OwButton("Try again", release.refresh) })
            }
        }
        return
    }
    val list = remember(r) { SongList.whole(Source.release(r.id, r.title), r.songs.inOrder()) }
    val discs = remember(r) { discsOf(r.songs) }
    val rows = rememberSongRows(list)

    LazyColumn(state = rememberPageListState(), modifier = Modifier.fillMaxSize()) {
        item(key = "hero") {
            HeroHeader(
                color = color,
                art = { Art(app.releaseCover(r.id), r.title, Modifier.fillMaxWidth().aspectSquare()) },
                kind = if (r.isCompilation) "Compilation" else "Release",
                title = r.title,
                titleSize = if (r.title.length > LONG_TITLE) 24.sp else 36.sp,
                meta = { ReleaseMeta(r) },
            )
        }
        if (list.songs.isEmpty()) {
            item(key = "empty") { Empty("No songs right now", body = "This release has no songs in the library right now.") }
        } else {
            item(key = "play") {
                FlowRow(
                    Modifier.padding(horizontal = PagePad, vertical = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ListButtons(list, r.title, primary = true)
                    OwButton(
                        "Add to playlist",
                        { playlists.addToPlaylist(ToAdd(r.title, list.songs)) },
                        Modifier.semantics { contentDescription = "Add ${r.title} to a playlist" },
                        icon = Icons.AutoMirrored.Filled.PlaylistAdd,
                    )
                }
            }
        }
        discs.forEach { disc ->
            if (discs.size > 1) {
                item(key = "disc-${disc.number}") {
                    Text(
                        "Disc ${disc.number}",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = PagePad, vertical = 8.dp).semantics { heading() },
                    )
                }
            }
            items(disc.songs, key = { it.track.id }) { (track, n) ->
                SongRow(track.toSong(), rows, index = n, withCover = false) {
                    Text(Format.duration(track.durationSeconds), fontSize = 13.sp, color = Ow.Muted)
                }
            }
            if (discs.size > 1) item(key = "end-${disc.number}") { Spacer(Modifier.height(24.dp)) }
        }
        item(key = "end") { Spacer(Modifier.height(32.dp)) }
    }
}

/**
 * The album artist's page. The API gives them as text: only someone that a song of the release
 * credits is known to have a page.
 */
fun ReleasePage.creditedAlbumArtist(): CreditedArtist? =
    albumArtist?.let { name -> songs.flatMap { it.artists.orEmpty() }.find { it.name.equals(name, ignoreCase = true) } }

/** "Oxia • 12 songs • 58:03", the album artist a link to their page. */
@Composable
private fun ReleaseMeta(r: ReleasePage) {
    val nav = LocalNavigator.current
    val by = r.albumArtist?.ifBlank { null } ?: "Various artists".takeIf { r.isCompilation }
    val artist = r.creditedAlbumArtist()
    val link = TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline))
    Text(
        buildAnnotatedString {
            if (by != null) {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                    if (artist == null) append(by) else withLink(LinkAnnotation.Clickable(artist.id, link) { nav.push(Route.Artist(artist.id)) }) { append(by) }
                }
                append("  •  ")
            }
            append(Format.plural(r.songCount, "song"))
            if (r.durationSeconds > 0) append("  •  ${Format.duration(r.durationSeconds)}")
        },
        fontSize = 14.sp,
        textAlign = TextAlign.Center,
    )
}
