package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.artwork.ArtworkUris
import io.github.felixclements.ownwave.data.Found
import io.github.felixclements.ownwave.data.TopResult
import io.github.felixclements.ownwave.data.topResult
import io.github.felixclements.ownwave.downloads.DownloadList
import io.github.felixclements.ownwave.downloads.Shelf
import io.github.felixclements.ownwave.downloads.dailyType
import io.github.felixclements.ownwave.downloads.shown
import io.github.felixclements.ownwave.downloads.songsHere
import io.github.felixclements.ownwave.ui.common.Format

/**
 * What Android Auto shows without the server: the downloads, in the tree it knows from [CarTree]
 * (ADR 0014). Only what can play is there, so nothing in it says that it cannot.
 *
 * ```
 * root          Stations, Made for you, Your music
 * your-music    Liked songs, Playlists, Releases, as far as there is something in them
 * ```
 *
 * A folder of the server that was open when the connection went has the stations. Plain Kotlin.
 */
class CarDownloads(private val texts: CarTexts) {
    /** [seesYourMusic]: see [ControllerAccess]. */
    fun children(shelf: Shelf, node: String, seesYourMusic: Boolean): List<BrowseEntry> = when (node) {
        MediaIds.ROOT -> listOfNotNull(folder(STATIONS, texts.stations), folder(CarTree.MADE_FOR_YOU, texts.madeForYou).takeIf { seesYourMusic && children(shelf, CarTree.MADE_FOR_YOU, true).isNotEmpty() }, folder(CarTree.YOUR_MUSIC, texts.yourMusic).takeIf { seesYourMusic && yourMusic(shelf).isNotEmpty() })
        CarTree.YOUR_MUSIC -> yourMusic(shelf)
        CarTree.MADE_FOR_YOU -> shelf.entries { it.dailyType != null }
        CarTree.PLAYLISTS -> shelf.entries { it.source.type == Source.PERSONAL_PLAYLIST || it.source.type == Source.PLAYLIST }
        CarTree.RELEASES -> shelf.entries { it.source.type == Source.RELEASE }
        else -> shelf.entries { it.source.isStation }
    }

    private fun yourMusic(shelf: Shelf) = shelf.entries { it.source.type == Source.LIKED }.map { it.copy(title = texts.liked) } +
        listOf(CarTree.PLAYLISTS to texts.playlists, CarTree.RELEASES to texts.releases)
            .filter { (node, _) -> children(shelf, node, seesYourMusic = true).isNotEmpty() }
            .map { (node, title) -> folder(node, title) }

    /** What a search [found] that can play: the stations, and then the lists. */
    fun found(shelf: Shelf, found: Found, seesYourMusic: Boolean): List<BrowseEntry> {
        val stations = found.stations.mapNotNull { hit -> hit.stationId?.let { shelf.lists[DownloadList.keyOf(Source.station(it))] } }
        val lists = if (seesYourMusic) found.playlists.mapNotNull { shelf.lists[it.id] } + found.releases.mapNotNull { shelf.lists[DownloadList.keyOf(Source.release(it.id, ""))] } else emptyList()
        return (stations + lists).mapNotNull { entry(shelf, it) }
    }

    /** The daily stations that can play. */
    fun daily(shelf: Shelf): List<DailyStation> = shelf.shown.mapNotNull { list ->
        list.dailyType?.takeIf { shelf.songsHere(list).isNotEmpty() }?.let { DailyStation(list.source.id.orEmpty(), list.source.name, it, genre = null) }
    }

    /** What the user called exactly as they say, and that can play. */
    fun named(shelf: Shelf, query: String, seesYourMusic: Boolean): PlayedFrom? = shelf.shown
        .find { (it.source.isStation || seesYourMusic) && it.dailyType == null && DailyRequest.isNameOf(query, it.source.name) && shelf.songsHere(it).isNotEmpty() }
        ?.let { PlayedFrom(it.source.type, it.source.id) }

    /** What to play for a voice request: the best match that can play, a station on a tie. */
    fun forVoice(shelf: Shelf, found: Found, seesYourMusic: Boolean): PlayedFrom? {
        fun plays(key: String) = shelf.lists[key]?.let { shelf.songsHere(it).isNotEmpty() } == true
        val best = topResult(
            Found(
                found.text,
                stations = found.stations.filter { plays(DownloadList.keyOf(Source.station(it.stationId.orEmpty()))) },
                playlists = if (seesYourMusic) found.playlists.filter { plays(it.id) } else emptyList(),
                releases = if (seesYourMusic) found.releases.filter { plays(DownloadList.keyOf(Source.release(it.id, ""))) } else emptyList(),
            ),
        )
        return when (best) {
            is TopResult.OfStation -> PlayedFrom(Source.STATION, best.hit.stationId)
            is TopResult.OfPlaylist -> shelf.lists.getValue(best.playlist.id).source.let { PlayedFrom(it.type, it.id) }
            is TopResult.OfRelease -> PlayedFrom(Source.RELEASE, best.release.id)
            else -> null
        }
    }

    private fun Shelf.entries(which: (DownloadList) -> Boolean) = shown.filter(which).mapNotNull { entry(this, it) }

    private fun entry(shelf: Shelf, list: DownloadList): BrowseEntry? {
        val songs = shelf.songsHere(list)
        val first = songs.firstOrNull() ?: return null
        val source = list.source
        return BrowseEntry(
            if (source.isStation) MediaIds.station(source.id.orEmpty()) else MediaIds.list(source.type, source.id),
            source.name.ifBlank { texts.unnamed },
            Format.plural(songs.size, "song"),
            browsable = false,
            playable = true,
            // The phone keeps the covers of releases and songs only.
            if (source.type == Source.RELEASE) ArtworkUris.release(source.id.orEmpty()) else ArtworkUris.track(first.id),
        )
    }

    private fun folder(id: String, title: String) = BrowseEntry(id, title, null, browsable = true, playable = false, artworkUri = null)

    private companion object {
        /** The node with all stations, see [BrowseTree]. */
        const val STATIONS = "stations"
    }
}
