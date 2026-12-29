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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import io.github.felixclements.ownwave.container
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
import io.github.felixclements.ownwave.ui.common.Query
import io.github.felixclements.ownwave.ui.common.SongRow
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.common.TopSpacer
import io.github.felixclements.ownwave.ui.common.aspectSquare
import io.github.felixclements.ownwave.ui.common.rememberArtColor
import io.github.felixclements.ownwave.ui.common.rememberQuery
import io.github.felixclements.ownwave.ui.common.rememberRelease
import io.github.felixclements.ownwave.ui.common.rememberSongRows
import io.github.felixclements.ownwave.ui.downloads.DownloadSwitch
import io.github.felixclements.ownwave.ui.downloads.PageNotLoaded
import io.github.felixclements.ownwave.ui.library.LocalYourMusic
import io.github.felixclements.ownwave.ui.library.ReleaseTrace
import io.github.felixclements.ownwave.ui.library.SaveButton
import io.github.felixclements.ownwave.ui.offline.DownloadedPage
import io.github.felixclements.ownwave.ui.offline.showsDownloads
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
    val moving = moved(id, r, gone)
    val refresh by rememberUpdatedState(release.refresh)
    val yourMusic = LocalYourMusic.current
    LaunchedEffect(yourMusic, id) { yourMusic.releases.outdated.collect { if (it == id) refresh() } }
    val color = rememberArtColor(app.releaseCover(id), r?.title ?: id)
    val listState = rememberPageListState()
    if (showsDownloads(release)) return DownloadedPage(Source.release(id, ""), listState, release.refresh)
    if (gone || r == null) {
        Column(Modifier.fillMaxSize()) {
            TopSpacer()
            when {
                gone && moving.data != Moving.NOWHERE -> if (moving.error == null) Spinner() else NotLoaded(id, moving.error, moving.refresh)
                gone -> Empty(
                    "Release not found",
                    body = "It is not in the library any more, or a scan has filed its songs anew. Search for it to find it again.",
                )
                release.fetching -> Spinner()
                else -> NotLoaded(id, release.error, release.refresh)
            }
        }
        return
    }
    val list = remember(r) { SongList.whole(Source.release(r.id, r.title), r.songs.inOrder()) }
    val discs = remember(r) { discsOf(r.songs) }
    val rows = rememberSongRows(list)
    val downloads = LocalContext.current.container.downloads
    LaunchedEffect(r) { downloads.saw(app.session, list.source, list.songs, mark = "") }

    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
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
        item(key = "play") {
            FlowRow(
                Modifier.padding(horizontal = PagePad).padding(top = 24.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (list.songs.isNotEmpty()) ListButtons(list, r.title, primary = true)
                SaveButton(r)
                if (list.songs.isNotEmpty()) {
                    OwButton(
                        "Add to playlist",
                        { playlists.addToPlaylist(ToAdd(r.title, list.songs)) },
                        Modifier.semantics { contentDescription = "Add ${r.title} to a playlist" },
                        icon = Icons.AutoMirrored.Filled.PlaylistAdd,
                    )
                }
            }
        }
        if (list.songs.isNotEmpty()) item(key = "download") { DownloadSwitch(list.source, Modifier.padding(horizontal = PagePad).padding(bottom = 16.dp)) }
        if (list.songs.isEmpty()) {
            item(key = "empty") { Empty("No songs right now", body = "This release has no songs in the library right now.") }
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

@Composable
private fun NotLoaded(id: String, error: String?, again: () -> Unit) = PageNotLoaded(Source.release(id, ""), "Could not load this release", error, again)

/** What came of the search for a release that is gone. */
private enum class Moving { NOWHERE, FOUND }

/**
 * Looks for the release when a scan has made it again with another id, and opens its page in place of
 * this one. [r]: what its page had, which tells where it is now, also after Android ended the app.
 */
@Composable
private fun moved(id: String, r: ReleasePage?, gone: Boolean): Query<Moving> {
    val nav = LocalNavigator.current
    val yourMusic = LocalYourMusic.current
    var trace by rememberSaveable(stateSaver = TraceSaver) { mutableStateOf(null) }
    LaunchedEffect(r) { if (r != null) trace = ReleaseTrace.of(r) }
    return rememberQuery("moved:$id", enabled = gone) {
        yourMusic.movedRelease(id, trace).map { now ->
            if (now != null) nav.replace(Route.Release(now))
            if (now != null) Moving.FOUND else Moving.NOWHERE
        }
    }
}

/** A few songs are enough to know a release by. */
private val TraceSaver = listSaver<ReleaseTrace?, String>(
    save = { if (it == null) emptyList() else listOf(it.artistId.orEmpty()) + it.songIds.take(20) },
    restore = { saved -> saved.firstOrNull()?.let { ReleaseTrace(it.ifEmpty { null }, saved.drop(1)) } },
)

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
                    if (artist == null) append(Format.isolated(by)) else withLink(LinkAnnotation.Clickable(artist.id, link) { nav.push(Route.Artist(artist.id)) }) { append(Format.isolated(by)) }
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
