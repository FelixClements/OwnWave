package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.BrowseItem
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.api.models.Home
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.data.FakeHome.home
import io.github.felixclements.ownwave.data.FakeHome.item
import io.github.felixclements.ownwave.data.FakeHome.mix
import io.github.felixclements.ownwave.data.FakeHome.rediscover
import io.github.felixclements.ownwave.data.FakeHome.section
import io.github.felixclements.ownwave.data.FakeHome.station
import io.github.felixclements.ownwave.data.FakeHome.thing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What of the server's Home shows (ADR 0015). */
class HomeSectionsTest {
    private fun Home.shape() = sections.map { s -> s.type to s.items.map { it.id } }
    private fun Home.shown() = copy(sections = sectionsOf(this)).shape()

    @Test fun `sections come in the order of the server, with its titles`() {
        val home = home(section("genre_stations", item(station("g"))), section("made_for_you", mix("m", "Techno")), section("jump_back_in", item(station("s"))))
        assertEquals(listOf("genre_stations", "made_for_you", "jump_back_in"), sectionsOf(home).map { it.type })
        assertEquals(listOf("genre_stations", "made_for_you", "jump_back_in"), sectionsOf(home).map { it.title })
    }

    @Test fun `what this app does not know is skipped, and a section without anything left too`() {
        val home = home(
            section("podcasts", item(station("s"))),
            section("jump_back_in", thing("audiobook", "b"), thing("release", "r"), thing("release", null), thing("release", ""), item(station("s")), item(station("s")).copy(station = null)),
            section("new_in_library", thing("audiobook", "b")),
            section("your_stations"),
        )
        assertEquals(listOf("jump_back_in" to listOf("r", "s")), home.shown())
    }

    @Test fun `every item that the server has today can show`() {
        val all = listOf("release", "playlist", "personal_playlist", "artist", "try_artist_station").map { thing(it, "id", songs = null) }
        assertEquals(all, sectionsOf(home(section("jump_back_in", *all.toTypedArray()))).single().items)
    }

    /** The list of a page cannot have the same card twice. */
    @Test fun `something that is there twice shows once, but in two sections it may be`() {
        val home = home(
            section("jump_back_in", thing("release", "r"), thing("artist", "r"), thing("release", "r")),
            section("new_in_library", thing("release", "r")),
            section("jump_back_in", thing("release", "x")),
        )
        assertEquals(listOf("jump_back_in" to listOf("r", "r"), "new_in_library" to listOf("r")), home.shown())
        assertEquals(listOf("release", "artist"), sectionsOf(home)[0].items.map { it.type })
    }

    @Test fun `a newer answer changes what the cards say, and moves none of them`() {
        val shown = home(section("jump_back_in", thing("release", "a"), item(station("s", "Old"))), section("made_for_you", mix("m", "Techno")))
        val fresh = home(section("made_for_you", mix("n", "House")), section("jump_back_in", thing("release", "b"), item(station("s", "New")), thing("release", "a", songs = 13)))
        val both = inPlace(shown, fresh)
        assertEquals(shown.shape(), both.shape())
        assertEquals(listOf("a", "New"), both.sections[0].items.map { it.title })
        assertEquals(13, both.sections[0].items[0].songCount)
        assertEquals("one that is gone stays", shown.sections[1], both.sections[1])
    }

    @Test fun `what was deleted goes, and only that`() {
        val home = home(section("jump_back_in", item(station("x")), thing("release", "x")), section("your_stations", item(station("x")), item(station("y"))))
        assertEquals(listOf("jump_back_in" to listOf("x"), "your_stations" to listOf("y")), home.without { it.type == "station" && it.id == "x" }.shape())
    }

    @Test fun `the first thing to play for a new user is a genre station`() {
        val genre = item(station("g", kind = Station.Kind.GENRE))
        val own = item(station("s"))
        assertEquals(genre, firstStation(sectionsOf(home(section("your_stations", own), section("genre_stations", genre)))))
        assertEquals(own, firstStation(sectionsOf(home(section("new_in_library", thing("release", "r")), section("your_stations", own)))))
        assertEquals(null, firstStation(sectionsOf(home(section("new_in_library", thing("release", "r"))))))
    }

    @Test fun `the daily stations are those of their section, in its order`() {
        val home = home(section("jump_back_in", mix("m", "Techno")), section("made_for_you", rediscover("r"), mix("h", "House"), mix("m", "Techno"), item(station("not"))))
        assertEquals(listOf("r", "h", "m"), dailyOf(home).map { it.id })
        assertEquals(emptyList<String>(), dailyOf(home()).map { it.id })
    }

    @Test fun `the cards of stations say what they are`() {
        val genre = Station.Kind.GENRE
        fun about(s: Station, genreName: String? = null) = aboutStation(item(s, genreName))
        assertEquals("Your station · 40 tracks", about(station("s")))
        assertEquals("Station · 40 tracks", about(station("s", shared = true)))
        assertEquals("Artist station · 40 tracks", about(station("s").copy(artist = CreditedArtist("a", "A"))))
        assertEquals("Genre station · 40 tracks", about(station("s", "Techno", genre), "Techno"))
        assertEquals("an admin renamed it", "Techno · 40 tracks", about(station("s", "Night", genre), "Techno"))
        assertEquals("Genre station · 40 tracks", about(station("s", "Techno", genre)))
        assertEquals("Style station · 40 tracks", about(station("s", "Acid", genre).copy(parentGenre = "techno"), "Acid"))
        assertEquals("Made for you · 40 tracks", about(station("s", daily = "daily_mix"), "Techno"))
    }

    @Test fun `the cards of daily stations say who is on them`() {
        assertEquals("Oxia, Vela", aboutDaily(mix("m", "Techno", listOf("Oxia", "Vela"))))
        assertEquals("40 tracks, new every day", aboutDaily(mix("m", "Techno")))
        assertEquals("Songs you liked and have not heard for a while", aboutDaily(rediscover("r")))
        // One that a later server adds.
        assertEquals("40 tracks, new every day", aboutDaily(item(station("l", "Late", daily = "late_night"))))
    }

    // --- A server from before Home -----------------------------------------------------------------

    private fun recent(id: String?) = BrowseItem(id = "station:$id", title = "x", browsable = false, playable = true, stationId = id)

    @Test fun `with an older server Home is made of its stations`() {
        val stations = listOf(
            station("m", daily = "daily_mix"),
            station("shared", shared = true),
            station("g", kind = Station.Kind.GENRE, shared = true),
            station("style", kind = Station.Kind.GENRE, shared = true).copy(parentGenre = "g"),
            station("own"),
        )
        val home = homeOf(stations, listOf(recent("style"), recent(null), recent("gone"), recent("own"), recent("style")))
        assertEquals(
            listOf("jump_back_in" to listOf("style", "own"), "made_for_you" to listOf("m"), "your_stations" to listOf("own", "shared"), "genre_stations" to listOf("g")),
            home.shown(),
        )
        assertEquals(listOf("Jump back in", "Made for you", "Your stations", "Genre stations"), home.sections.map { it.title })
        assertFalse("it does not say who is new", home.newUser)
        assertTrue(homeOf(emptyList(), emptyList()).sections.isEmpty())
    }
}
