package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.api.models.Home
import io.github.felixclements.ownwave.api.models.HomeGenre
import io.github.felixclements.ownwave.api.models.HomeItem
import io.github.felixclements.ownwave.api.models.HomeSection
import io.github.felixclements.ownwave.api.models.MadeForYou
import io.github.felixclements.ownwave.api.models.Station
import java.time.LocalDate
import java.time.OffsetDateTime

/** What the server says of Home, for tests. */
internal object FakeHome {
    val TODAY: LocalDate = LocalDate.parse("2026-12-29")

    fun uuid(n: Int) = "11111111-1111-1111-1111-%012d".format(n)

    fun station(id: String, name: String = id, kind: Station.Kind = Station.Kind.CUSTOM, daily: String? = null, shared: Boolean = false, day: LocalDate = TODAY) = Station(
        id = id, name = name, shared = shared, kind = kind, allPlaylists = false, playlistIds = emptyList(), genres = emptyList(),
        mainGenres = emptyList(), enhance = false, trackCount = 40, updatedAt = OffsetDateTime.parse("2026-12-20T10:00:00Z"),
        madeForYou = daily?.let { MadeForYou(it, day) },
    )

    fun item(station: Station, genre: String? = null, artists: List<String>? = null) = HomeItem(
        type = "station", title = station.name, id = station.id, station = station,
        genre = genre?.let { HomeGenre(it.lowercase(), it) }, artists = artists?.map { CreditedArtist(it, it) },
    )

    fun mix(id: String, genre: String, artists: List<String>? = null) = item(station(id, "$genre daily mix", daily = "daily_mix"), genre, artists)
    fun rediscover(id: String) = item(station(id, "Rediscover", daily = "rediscover"))
    fun thing(type: String, id: String?, title: String = id.orEmpty(), songs: Int? = 12) = HomeItem(type = type, title = title, id = id, songCount = songs)

    fun section(type: String, vararg items: HomeItem) = HomeSection(type, type, items.toList())
    fun home(vararg sections: HomeSection, isNew: Boolean = false) = Home(isNew, sections.toList())
}
