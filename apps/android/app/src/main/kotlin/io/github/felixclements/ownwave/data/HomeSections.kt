package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.BrowseItem
import io.github.felixclements.ownwave.api.models.Home
import io.github.felixclements.ownwave.api.models.HomeItem
import io.github.felixclements.ownwave.api.models.HomeSection
import io.github.felixclements.ownwave.api.models.MadeForYou
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.ui.common.Format

// What of the server's Home shows, as in apps/web/src/lib/home.ts (ADR 0015). The server decides which
// sections there are and in what order, and a later one can add sections and items.

/** The types of the sections that this app knows. */
object HomeSections {
    const val JUMP_BACK_IN = "jump_back_in"
    const val MADE_FOR_YOU = "made_for_you"
    const val YOUR_STATIONS = "your_stations"
    const val STATIONS_TO_TRY = "stations_to_try"
    const val NEW_IN_LIBRARY = "new_in_library"
    const val GENRE_STATIONS = "genre_stations"

    val ALL = setOf(JUMP_BACK_IN, MADE_FOR_YOU, YOUR_STATIONS, STATIONS_TO_TRY, NEW_IN_LIBRARY, GENRE_STATIONS)
}

/** The types of the items that this app knows. */
object HomeItems {
    const val STATION = "station"
    const val RELEASE = "release"
    const val PLAYLIST = "playlist"
    const val PERSONAL_PLAYLIST = "personal_playlist"
    const val ARTIST = "artist"
    const val TRY_ARTIST = "try_artist_station"

    val ALL = setOf(STATION, RELEASE, PLAYLIST, PERSONAL_PLAYLIST, ARTIST, TRY_ARTIST)
}

/** The types of the daily stations that have a look or a name of their own. Another one is a daily station all the same. */
object Daily {
    const val MIX = "daily_mix"
    const val REDISCOVER = "rediscover"
}

private val HomeItem.canShow get() = type in HomeItems.ALL && !id.isNullOrEmpty() && (type != HomeItems.STATION || station != null)
private val HomeItem.same get() = type to id

/** What to show: without what this app does not know or cannot show, and without a section of which nothing is left. Nothing is in a section twice. */
fun sectionsOf(home: Home): List<HomeSection> = home.sections
    .filter { it.type in HomeSections.ALL }
    .distinctBy { it.type }
    .map { section -> section.copy(items = section.items.filter { it.canShow }.distinctBy { it.same }) }
    .filter { it.items.isNotEmpty() }

/** The Home that shows, with what a newer one says about its cards. Every card stays where it is, also one that is no longer there. */
fun inPlace(shown: Home, fresh: Home): Home = shown.copy(
    sections = shown.sections.map { section ->
        val now = fresh.sections.find { it.type == section.type }?.items.orEmpty().associateBy { it.same }
        section.copy(items = section.items.map { now[it.same] ?: it })
    },
)

/** Home without what was deleted, wherever it was. */
fun Home.without(gone: (HomeItem) -> Boolean): Home = copy(sections = sections.map { section -> section.copy(items = section.items.filterNot(gone)) })

/** What a new user can start with: a genre station, or else the first station there is. */
fun firstStation(sections: List<HomeSection>): HomeItem? {
    val stations = sections.flatMap { it.items }.filter { it.station != null }
    return stations.find { it.station?.kind == Station.Kind.GENRE } ?: stations.firstOrNull()
}

/** The daily stations, in the order of the server. */
fun dailyOf(home: Home): List<HomeItem> =
    sectionsOf(home).find { it.type == HomeSections.MADE_FOR_YOU }?.items.orEmpty().filter { it.madeForYou != null }

val HomeItem.madeForYou: MadeForYou? get() = station?.madeForYou

/** "Your station · 40 tracks", below the name of a station that has no other look than its cover. */
fun aboutStation(item: HomeItem): String {
    val s = item.station ?: return ""
    val genre = item.genre?.name
    val kind = startedFrom(s) ?: when {
        s.kind != Station.Kind.GENRE -> if (s.shared) "Station" else "Your station"
        // An admin gave the station another name.
        genre != null && genre != s.name -> genre
        !s.parentGenre.isNullOrEmpty() -> "Style station"
        else -> "Genre station"
    }
    return "$kind · ${Format.plural(s.trackCount, "track")}"
}

/** What a station was made from, or for whom. Null: from playlists, or of a genre. */
fun startedFrom(s: Station): String? = when {
    s.madeForYou != null -> "Made for you"
    s.artist != null -> "Artist station"
    s.song != null -> "Song station"
    s.personalPlaylist != null -> "Playlist station"
    else -> null
}

/** Below the name of a daily station. */
fun aboutDaily(item: HomeItem): String {
    val artists = item.artists.orEmpty().joinToString { it.name }
    return when {
        item.madeForYou?.type == Daily.REDISCOVER -> "Songs you liked and have not heard for a while"
        artists.isNotEmpty() -> artists
        else -> "${Format.plural(item.station?.trackCount ?: 0, "track")}, new every day"
    }
}

/** So many of the stations that were played last. */
private const val MOST_RECENT = 8

/** A Home of [stations] and of what was played last, for a server from before it had one. It does not know who is new. */
fun homeOf(stations: List<Station>, recent: List<BrowseItem>): Home {
    val byId = stations.associateBy { it.id }
    val (daily, others) = stations.partition { it.madeForYou != null }
    val (genre, custom) = others.partition { it.kind == Station.Kind.GENRE }
    fun section(type: String, title: String, of: List<Station>) = HomeSection(type, title, of.map { HomeItem(HomeItems.STATION, it.name, id = it.id, station = it) })
    return Home(
        newUser = false,
        sections = listOf(
            section(HomeSections.JUMP_BACK_IN, "Jump back in", recent.mapNotNull { byId[it.stationId] }.distinctBy { it.id }.take(MOST_RECENT)),
            section(HomeSections.MADE_FOR_YOU, "Made for you", daily),
            section(HomeSections.YOUR_STATIONS, "Your stations", custom.sortedBy { it.shared }),
            section(HomeSections.GENRE_STATIONS, "Genre stations", genre.filter { it.parentGenre.isNullOrEmpty() }),
        ).filter { it.items.isNotEmpty() },
    )
}
