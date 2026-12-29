package io.github.felixclements.ownwave.ui.common

import io.github.felixclements.ownwave.api.models.ArtistPage
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.api.models.MadeForYou
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.api.models.StationPlaylist
import io.github.felixclements.ownwave.api.models.StationSong
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.data.ApiFactory
import io.github.felixclements.ownwave.data.FakeHome
import io.github.felixclements.ownwave.data.HomeFeed
import io.github.felixclements.ownwave.data.HomeItems
import io.github.felixclements.ownwave.data.HomeSections
import io.github.felixclements.ownwave.data.StationRepository
import io.github.felixclements.ownwave.data.sectionsOf
import io.github.felixclements.ownwave.downloads.DownloadList
import io.github.felixclements.ownwave.playback.Source
import io.github.felixclements.ownwave.ui.downloads.coverOf
import java.time.LocalDate
import java.time.OffsetDateTime
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A saved or deleted artist station shows at once on pages that still have the old answer cached. */
class AppDataTest {
    private val session = Session("http://localhost/".toHttpUrl(), token = "t", userId = "u", username = "me", isAdmin = false)
    private val apis = ApiFactory(OkHttpClient())
    private val app = AppData(session, apis.forServer(session.server), StationRepository(apis))

    private fun station(id: String, name: String, artist: CreditedArtist? = null) = Station(
        id = id, name = name, shared = false, kind = Station.Kind.CUSTOM, allPlaylists = false, playlistIds = emptyList(), genres = emptyList(),
        mainGenres = emptyList(), enhance = true, trackCount = 40, updatedAt = OffsetDateTime.parse("2026-12-20T10:00:00Z"), artist = artist,
    )

    private val vela = CreditedArtist("a1", "Vela North")
    private val other = station("s0", "Other")
    private val page = ArtistPage(id = "a1", name = "Vela North", songCount = 3, mainGenres = emptyList(), releases = emptyList())

    @Test fun `a new, renamed and deleted artist station reaches the cached pages`() {
        app.cache["stations"] = listOf(other)
        app.cache["artist:a1"] = page

        val made = station("s1", "Vela North", vela)
        app.stationSaved(made)
        assertEquals(listOf(other, made), app.cache["stations"])
        assertEquals(made, app.cache["station:s1"])
        assertEquals(made, (app.cache["artist:a1"] as ArtistPage).station)

        val renamed = made.copy(name = "Vela")
        app.stationSaved(renamed)
        assertEquals(listOf(other, renamed), app.cache["stations"])
        assertEquals("Vela", (app.cache["artist:a1"] as ArtistPage).station?.name)

        app.stationDeleted("s1")
        assertEquals(listOf(other), app.cache["stations"])
        assertNull(app.cache["station:s1"])
        assertEquals(page, app.cache["artist:a1"])
    }

    @Test fun `a station the player made from a song is in the lists at once`() {
        app.cache["stations"] = listOf(other)
        val made = station("s1", "Nude").copy(song = StationSong(id = "t1", title = "Nude", inLibrary = true))
        app.stationSaved(made)
        assertEquals(listOf(other, made), app.cache["stations"])
        // The one there is already comes once.
        app.stationSaved(made)
        assertEquals(listOf(other, made), app.cache["stations"])
    }

    @Test fun `with a playlist its station leaves the cached pages`() {
        fun of(id: String) = station("s-$id", id).copy(personalPlaylist = StationPlaylist(id, id))
        val (kept, gone) = of("p1") to of("p2")
        app.cache["stations"] = listOf(other, kept, gone)
        app.cache["station:s-p1"] = kept
        app.cache["station:s-p2"] = gone
        app.cache["queue:s-p2"] = emptyList<Any>()
        app.playlistsAre(setOf("p1"))
        assertEquals(listOf(other, kept), app.cache["stations"])
        assertEquals(setOf("stations", "station:s-p1"), app.cache.keys)
    }

    @Test fun `nothing is cached for pages that were never opened`() {
        app.stationSaved(station("s1", "Vela North", vela))
        app.stationDeleted("s1")
        assertEquals(emptySet<String>(), app.cache.keys)
    }

    @Test fun `the cover of a daily station has another address every day, and those of the others never`() {
        val today = station("m1", "Techno daily mix").copy(madeForYou = MadeForYou("daily_mix", LocalDate.parse("2026-12-29")))
        assertEquals("http://localhost/api/stations/m1/cover?day=2026-12-29", app.stationCover(today))
        assertEquals("http://localhost/api/stations/m1/cover?day=2026-12-30", app.stationCover(today.copy(madeForYou = today.madeForYou?.copy(date = LocalDate.parse("2026-12-30")))))
        assertEquals("http://localhost/api/stations/s0/cover", app.stationCover(other))
        assertEquals("http://localhost/api/stations/m1/cover", app.stationCover("m1"))
    }

    @Test fun `Home hears of stations and playlists that are saved or deleted`() = runTest {
        val mix = FakeHome.mix("m1", "Techno")
        val home = FakeHome.home(
            FakeHome.section(HomeSections.MADE_FOR_YOU, mix),
            FakeHome.section(HomeSections.YOUR_STATIONS, FakeHome.item(other)),
            FakeHome.section(HomeSections.JUMP_BACK_IN, FakeHome.thing(HomeItems.PERSONAL_PLAYLIST, "p1"), FakeHome.thing(HomeItems.PERSONAL_PLAYLIST, "p2")),
        )
        val feed = HomeFeed(backgroundScope, { true }, { Result.success(home) }, { error("not asked") })
        feed.pull().await()
        val app = AppData(session, apis.forServer(session.server), StationRepository(apis), home = feed)
        fun titles() = sectionsOf(feed.state.value.shown!!).flatMap { it.items }.map { it.title }

        // A page that knows only the id has the same address as the card.
        assertEquals(app.stationCover(mix.station!!), app.stationCover("m1"))
        app.stationSaved(other.copy(name = "Renamed"))
        assertEquals(listOf("Techno daily mix", "Renamed", "p1", "p2"), titles())
        app.stationDeleted("s0")
        app.playlistsAre(setOf("p2"))
        assertEquals(listOf("Techno daily mix", "p2"), titles())
    }

    @Test fun `a downloaded daily station has the cover of its first song, which is on the phone`() {
        val mix = DownloadList(Source.station("m1"), listOf("t1", "t2"), mark = "false;;[];false;null;null;null;daily:daily_mix|5|50")
        assertEquals("http://localhost/api/tracks/t1/cover", app.coverOf(mix))
        assertEquals("http://localhost/api/stations/m1/cover", app.coverOf(mix.copy(songs = emptyList())))
        assertEquals("http://localhost/api/stations/s0/cover", app.coverOf(DownloadList(Source.station("s0"), listOf("t1"))))
        assertEquals("http://localhost/api/releases/r1/cover", app.coverOf(DownloadList(Source.release("r1", "R"), listOf("t1"))))
    }
}
