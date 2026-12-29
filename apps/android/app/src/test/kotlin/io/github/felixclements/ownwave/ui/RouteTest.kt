package io.github.felixclements.ownwave.ui

import io.github.felixclements.ownwave.playback.Source
import org.junit.Assert.assertEquals
import org.junit.Test

class RouteTest {
    @Test fun `what plays opens its page, also after the app was restored`() {
        val pages = mapOf(
            Source.station("s") to Route.Station("s"),
            Source.artist("a", "A") to Route.Artist("a"),
            Source.release("r", "R") to Route.Release("r"),
            Source.playlist("p", "P") to Route.Playlist("p"),
            Source.personalPlaylist("m", "M") to Route.PersonalPlaylist("m"),
            Source.Liked to Route.LibraryList(LibraryTab.Liked),
            Source.Recent to Route.LibraryList(LibraryTab.History),
            Source.allTracks() to Route.LibraryList(LibraryTab.Tracks),
            Source.allTracks("a/b & c") to Route.LibraryList(LibraryTab.Tracks, "a/b & c"),
            Source.search("a/b") to Route.SearchFor("a/b"),
        )
        for ((source, route) in pages) {
            assertEquals(route, source.route())
            assertEquals(route, Route.decode(route.encode()))
        }
        assertEquals(Route.Library, Route.decode("library"))
        assertEquals(Route.Downloads, Route.decode(Route.Downloads.encode()))
        assertEquals(Route.GenreStations, Route.decode(Route.GenreStations.encode()))
        assertEquals(Route.Stations, Route.decode(Route.Stations.encode()))
        assertEquals(Route.Search, Route.decode("search"))
    }

    @Test fun `similar songs open the page of the list they follow`() {
        assertEquals(Route.Release("r"), Source.similar(Source.release("r", "R"), "R").route())
        assertEquals(Route.SearchFor("nude"), Source.similar(Source.search("nude"), "Nude").route())
    }

    @Test fun `each tab of the library has its page`() {
        for (tab in LibraryTab.entries) assertEquals(Route.LibraryList(tab), Route.decode(Route.LibraryList(tab).encode()))
    }
}
