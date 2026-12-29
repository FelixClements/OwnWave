package io.github.felixclements.ownwave.ui.stations

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.felixclements.ownwave.api.models.Artist
import io.github.felixclements.ownwave.api.models.ArtistPage
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.api.models.StationRequest
import io.github.felixclements.ownwave.data.apiBody
import io.github.felixclements.ownwave.ui.LocalNavigator
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.common.Art
import io.github.felixclements.ownwave.ui.common.ErrorText
import io.github.felixclements.ownwave.ui.common.Format
import io.github.felixclements.ownwave.ui.common.LocalAppData
import io.github.felixclements.ownwave.ui.common.MediaCard
import io.github.felixclements.ownwave.ui.common.OwButton
import io.github.felixclements.ownwave.ui.common.OwChip
import io.github.felixclements.ownwave.ui.common.OwDialog
import io.github.felixclements.ownwave.ui.common.OwTextField
import io.github.felixclements.ownwave.ui.common.PlayButton
import io.github.felixclements.ownwave.ui.common.SimilarIcon
import io.github.felixclements.ownwave.ui.common.Spinner
import io.github.felixclements.ownwave.ui.common.TabItem
import io.github.felixclements.ownwave.ui.common.Tabs
import io.github.felixclements.ownwave.ui.common.Variant
import io.github.felixclements.ownwave.ui.common.rememberArtist
import io.github.felixclements.ownwave.ui.common.rememberMutation
import io.github.felixclements.ownwave.ui.common.rememberPlaylists
import io.github.felixclements.ownwave.ui.common.rememberQuery
import io.github.felixclements.ownwave.ui.common.rememberStationGenreLabel
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.theme.Ow
import java.util.UUID
import kotlinx.coroutines.delay

/** Square station card; its play button shows while the station plays. */
@Composable
fun StationCard(station: Station, subtitle: String? = null) {
    val app = LocalAppData.current
    val nav = LocalNavigator.current
    val player = LocalPlayer.current
    val label = rememberStationGenreLabel()
    val active = player.isActive(station.id)
    val playing = player.isPlaying(station.id)
    MediaCard(
        art = app.stationCover(station.id),
        name = station.name,
        subtitle = subtitle ?: "${label(station)} · ${Format.plural(station.trackCount, "track")}",
        onClick = { nav.push(Route.Station(station.id)) },
        highlight = active,
        overlay = {
            if (playing) {
                PlayButton(
                    playing = true,
                    label = "Pause ${station.name}",
                    onClick = player::toggle,
                    size = 44.dp,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
                )
            }
        },
    )
}

/** Initial values for a new station. */
data class StationDraft(val name: String = "", val playlistIds: List<String> = emptyList())

/**
 * Create or edit a station (apps/web/src/components/StationEditor.tsx): a name, the playlists it
 * draws from (picked ones, or every playlist including later ones), optionally the genres it keeps,
 * and Enhance. A genre station keeps itself up to date, so only its name changes here.
 *
 * A new station can also be one artist's: the user has at most one of each, so picking an artist
 * they have opens that station. Afterwards only its name and similar songs change.
 *
 * A song station starts from the menu of a song. Only its name changes here. The station of one of the
 * user's own playlists starts from the page of the playlist; its name and similar songs change here.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StationEditor(onDismiss: () -> Unit, station: Station? = null, initial: StationDraft? = null, onSaved: (Station) -> Unit = {}) {
    val nav = LocalNavigator.current
    val playlists = rememberPlaylists().data.orEmpty()
    val save = rememberMutation()
    val genreStation = station?.kind == Station.Kind.GENRE
    var name by remember { mutableStateOf(station?.name ?: initial?.name.orEmpty()) }
    var allPlaylists by remember { mutableStateOf(station?.allPlaylists ?: false) }
    var playlistIds by remember { mutableStateOf(if (station?.allPlaylists == true) emptyList() else station?.playlistIds ?: initial?.playlistIds.orEmpty()) }
    var genres by remember { mutableStateOf(station?.genres.orEmpty()) }
    var enhance by remember { mutableStateOf(station?.enhance ?: false) }
    var ofArtist by remember { mutableStateOf(false) }
    var artist by remember { mutableStateOf<Artist?>(null) }
    var nameEdited by remember { mutableStateOf(false) }
    var similarSongs by remember { mutableStateOf(station?.similarSongs ?: true) }
    val newArtistStation = station == null && ofArtist
    val artistPage = rememberArtist(artist?.id.orEmpty(), enabled = newArtistStation && artist != null)
    val existing = if (newArtistStation) artistPage.data?.station else null
    val nameOnly = genreStation || station?.song != null
    /** Plays one thing, and similar songs if the user wants them. */
    val one = station?.artist?.name ?: station?.personalPlaylist?.name
    val ofPlaylists = !nameOnly && one == null && !newArtistStation
    val hasPool = allPlaylists || playlistIds.isNotEmpty()
    val poolKey = if (allPlaylists) "all" else playlistIds.sorted().joinToString(",")
    val pool = rememberQuery("pool:$poolKey", enabled = ofPlaylists && hasPool) {
        apiBody {
            if (allPlaylists) apis.stations.getPoolGenres(allPlaylists = true) else apis.stations.getPoolGenres(playlistIds = playlistIds.joinToString(","))
        }
    }
    val poolGenres = pool.data?.genres.orEmpty()
    val poolTracks = pool.data?.tracks ?: 0
    // A track in two picked genres counts twice here: an upper bound.
    val plays = if (genres.isNotEmpty()) minOf(poolTracks, poolGenres.filter { it.id in genres }.sumOf { it.tracks }) else poolTracks
    // A new artist station is called after the artist until the user types a name.
    val shownName = if (newArtistStation && !nameEdited) artist?.name.orEmpty() else name
    val canSave = if (newArtistStation) {
        existing != null || (artist != null && !artistPage.loading && shownName.isNotBlank())
    } else {
        name.isNotBlank() && (!ofPlaylists || hasPool)
    }
    fun toggle(list: List<String>, id: String) = if (id in list) list - id else list + id

    /** Another choice: a name left empty is filled in again. */
    fun refillName() {
        if (name.isBlank()) nameEdited = false
        save.reset()
    }

    fun done(s: Station) {
        onSaved(s)
        // The answer may be a station the user already had: show which one it is.
        if (newArtistStation) nav.push(Route.Station(s.id))
        onDismiss()
    }

    fun submit() {
        if (existing != null) return done(existing)
        val of = artist
        if (newArtistStation && of != null) {
            // Without a name the server takes the artist's, cut to the longest name it allows.
            save.run<Station>(onSuccess = ::done) {
                stations.createArtistStation(session, of.id, name.trim().takeIf { nameEdited }, similarSongs).onSuccess(::stationSaved)
            }
            return
        }
        val body = when {
            station?.artist != null -> StationRequest(name = name.trim(), similarSongs = similarSongs)
            station?.personalPlaylist != null -> playlistStationChange(station, name, similarSongs)
            nameOnly -> StationRequest(name = name.trim())
            allPlaylists -> StationRequest(name = name.trim(), allPlaylists = true, playlistIds = emptyList(), genres = genres, enhance = enhance)
            else -> StationRequest(name = name.trim(), allPlaylists = false, playlistIds = playlistIds, genres = genres, enhance = enhance)
        }
        save.run<Station>(onSuccess = ::done) {
            apiBody { if (station != null) apis.stations.updateStation(UUID.fromString(station.id), body) else apis.stations.createStation(body) }
                .onSuccess(::stationSaved)
        }
    }

    OwDialog(
        title = if (station != null) "Edit station" else "New station",
        onDismiss = onDismiss,
        footer = {
            OwButton("Cancel", onDismiss, variant = Variant.Ghost)
            OwButton(if (station != null) "Save" else if (existing != null) "Open station" else "Create station", ::submit, variant = Variant.Primary, enabled = canSave, loading = save.pending)
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
            if (station == null && initial == null) {
                Tabs(
                    listOf(TabItem(false, "Playlists"), TabItem(true, "Artist")),
                    ofArtist,
                    {
                        ofArtist = it
                        refillName()
                    },
                )
            }
            if (newArtistStation) {
                ArtistPicker(artist) {
                    artist = it
                    refillName()
                }
            }
            val of = artist
            val choosingArtist = newArtistStation && (of == null || existing != null || artistPage.loading)
            if (existing != null) {
                Text(
                    "You already have a station of ${of?.name}${if (existing.name != of?.name) ": “${existing.name}”" else ""}.",
                    fontSize = 14.sp,
                    color = Ow.Muted,
                )
            }
            if (!choosingArtist) {
                OwTextField(
                    shownName,
                    {
                        name = it.take(100)
                        nameEdited = true
                    },
                    label = "Name",
                    placeholder = "Late night techno",
                )
            }
            if (newArtistStation) {
                if (of != null && existing == null) {
                    if (artistPage.loading) {
                        Spinner()
                    } else {
                        SimilarSwitch(of.name, similarSongs) { similarSongs = it }
                        artistPage.data?.let { ArtistStationSize(it, similarSongs) }
                        ErrorText(artistPage.error)
                    }
                }
            } else if (one != null) {
                SimilarSwitch(one, similarSongs) { similarSongs = it }
                if (station?.personalPlaylist != null) {
                    Text(
                        "This station plays your playlist ${Format.quoted(one)} as it is now. It goes by the name of the playlist until you give it another.",
                        fontSize = 14.sp,
                        color = Ow.Muted,
                    )
                }
            } else if (station?.song != null) {
                Text(
                    "This station plays “${station.song!!.title}” and songs from your library that sound like it. Only its name changes. For another song, choose “Start station” in the menu of that song.",
                    fontSize = 14.sp,
                    color = Ow.Muted,
                )
            } else if (genreStation) {
                Text(
                    "A genre station plays every song in your library with this main genre and keeps itself up to date, so only its name changes. Admins can hide it or give it back its genre's name on the Admin page.",
                    fontSize = 14.sp,
                    color = Ow.Muted,
                )
            } else {
                Column {
                    Text("Playlists", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 8.dp))
                    if (playlists.isEmpty()) {
                        Text("No playlists yet. An admin adds Spotify playlists on the Playlists page.", fontSize = 14.sp, color = Ow.Muted)
                    } else {
                        CheckRow(allPlaylists, "All playlists", "Including ones added later") { allPlaylists = !allPlaylists }
                        if (!allPlaylists) {
                            playlists.forEach { p ->
                                CheckRow(p.id in playlistIds, p.name, "${p.matchedCount} of ${p.trackCount} in your library") {
                                    playlistIds = toggle(playlistIds, p.id)
                                }
                            }
                        }
                    }
                }
                if (hasPool) {
                    Column {
                        Row(Modifier.padding(bottom = 8.dp)) {
                            Text("Genres", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text(" · none picked plays every genre", fontSize = 13.sp, color = Ow.Muted)
                        }
                        if (pool.data != null && poolGenres.isEmpty()) {
                            Text("No genre-scored tracks in these playlists yet.", fontSize = 14.sp, color = Ow.Muted)
                        } else {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                poolGenres.forEach { g ->
                                    OwChip(g.id in genres, { genres = toggle(genres, g.id) }) {
                                        Text(g.name, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                        Text("${g.tracks}", fontSize = 13.sp, color = LocalContentColor.current.copy(alpha = 0.6f))
                                    }
                                }
                            }
                        }
                        Text(
                            "Plays ${if (genres.isNotEmpty()) "up to " else ""}${Format.plural(plays, "track")} of ${Format.plural(poolTracks, "track")}" +
                                (if (enhance) ", plus similar songs from your library" else "") + ".",
                            fontSize = 13.sp,
                            color = Ow.Muted,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                    CheckRow(enhance, "Enhance", "Mix in songs from your library that sound like these playlists", icon = true) { enhance = !enhance }
                }
            }
            ErrorText(save.error)
        }
    }
}

/** Picks one artist of the library: a search, then the artist with "Change". */
@Composable
private fun ArtistPicker(artist: Artist?, onChange: (Artist?) -> Unit) {
    if (artist != null) {
        Column {
            Text("Artist", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 6.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(Ow.Card).padding(start = 12.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ArtistCard(artist, Modifier.weight(1f))
                OwButton("Change", { onChange(null) }, Modifier.semantics { contentDescription = "Change artist" }, variant = Variant.Ghost, small = true)
            }
        }
        return
    }
    var q by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(q) {
        delay(250)
        query = q.trim()
    }
    val results = rememberQuery("search-library:$query", enabled = query.length > 1) { apiBody { apis.library.search(query) } }
    val found = results.data?.artists.orEmpty()
    Column {
        OwTextField(q, { q = it }, label = "Artist", placeholder = "Search artists in your library", imeAction = ImeAction.Search)
        if (query.length > 1) {
            Column(Modifier.padding(top = 8.dp)) {
                ErrorText(results.error)
                when {
                    results.loading -> Spinner()
                    found.isEmpty() -> if (results.error == null) Text("No artist matches “$query”.", fontSize = 14.sp, color = Ow.Muted)
                    else -> found.forEach { a ->
                        ArtistCard(
                            a,
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(role = Role.Button) { onChange(a) }
                                .padding(vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtistCard(artist: Artist, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Art(LocalAppData.current.artistCover(artist.id), artist.name, Modifier.size(44.dp))
        Column(Modifier.weight(1f)) {
            Text(artist.name, fontWeight = FontWeight.Medium, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            artist.songCount?.let { Text("${Format.plural(it, "song")} in your library", fontSize = 12.sp, color = Ow.Muted) }
        }
    }
}

@Composable
private fun SimilarSwitch(name: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(SimilarIcon, null, modifier = Modifier.size(16.dp))
                Text("Similar songs", fontWeight = FontWeight.Medium, fontSize = 15.sp)
            }
            Text("Mix in songs from your library that sound like $name", fontSize = 12.sp, color = Ow.Muted)
        }
        Switch(checked, onCheckedChange = null)
    }
}

/** An artist with fewer songs repeats quickly without similar songs. */
private const val FEW_SONGS = 10

/** How many tracks a station of the artist would play, and whether they repeat quickly. */
@Composable
private fun ArtistStationSize(artist: ArtistPage, similarSongs: Boolean) {
    val own = artist.songCount
    val similar = artist.similarCount ?: 0
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            if (similarSongs && similar > 0) {
                "Plays ${Format.plural(own + similar, "track")}: ${Format.number(own)} by ${artist.name} and ${Format.number(similar)} similar."
            } else {
                "Plays ${Format.plural(own, "track")} by ${artist.name}.${if (similarSongs) " No similar songs are known yet." else ""}"
            },
            fontSize = 13.sp,
            color = Ow.Muted,
        )
        if (!similarSongs && own < FEW_SONGS) {
            Text(
                "Only ${Format.plural(own, "song")}: this station will repeat quickly.${if (similar > 0) " Turn on similar songs for more variety." else ""}",
                fontSize = 13.sp,
                color = Ow.Warning,
            )
        }
    }
}

@Composable
private fun CheckRow(checked: Boolean, title: String, subtitle: String, icon: Boolean = false, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).clickable(onClick = onToggle).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = { onToggle() },
            colors = CheckboxDefaults.colors(checkedColor = Ow.Accent, checkmarkColor = androidx.compose.ui.graphics.Color.Black, uncheckedColor = Ow.Muted),
        )
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (icon) Icon(Icons.Default.AutoAwesome, null, modifier = Modifier.size(16.dp).padding(end = 2.dp))
                Text(title, fontWeight = FontWeight.Medium, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(subtitle, fontSize = 12.sp, color = Ow.Muted)
        }
    }
    Spacer(Modifier.height(0.dp))
}
