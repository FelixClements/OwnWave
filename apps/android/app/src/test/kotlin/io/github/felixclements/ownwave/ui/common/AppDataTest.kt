package io.github.felixclements.ownwave.ui.common

import io.github.felixclements.ownwave.api.models.ArtistPage
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.api.models.StationPlaylist
import io.github.felixclements.ownwave.api.models.StationSong
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.data.ApiFactory
import io.github.felixclements.ownwave.data.StationRepository
import java.time.OffsetDateTime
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
}
