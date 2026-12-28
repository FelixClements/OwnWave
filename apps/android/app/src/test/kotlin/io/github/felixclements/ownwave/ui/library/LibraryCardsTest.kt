package io.github.felixclements.ownwave.ui.library

import io.github.felixclements.ownwave.data.LibrarySort
import io.github.felixclements.ownwave.ui.LibraryTab
import io.github.felixclements.ownwave.ui.Route
import io.github.felixclements.ownwave.ui.openTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class LibraryCardsTest {
    private data class Release(val id: String, val title: String, val by: String? = null)

    private val kind = CardKind<Release>("release", "your saved releases", "Recently added", { it.id }, { it.title }, { it.by })
    private val newest = listOf(Release("1", "Vol. 10", "Oxia"), Release("2", "The Album", "Zoe"), Release("3", "Élan"), Release("4", "vol 2", "Oxia"), Release("5", "Album", "Abe"))

    private fun shown(sort: LibrarySort, filter: String = "") = Cards(newest, kind).shown(sort, filter).map { it.id }

    // Tabs

    @Test fun `the tabs are those of the web, in that order, and the first one opens`() {
        assertEquals(
            listOf("Liked songs", "Playlists", "Releases", "Artists", "All tracks", "Recently played", "Banned"),
            LibraryTab.entries.map { it.label },
        )
        assertEquals("Liked songs", openTab(Route.Library).label)
    }

    @Test fun `what an earlier version saved opens the same tab`() {
        // The names are in the back stack and in the state of the page.
        val saved = mapOf("Tracks" to "All tracks", "Liked" to "Liked songs", "History" to "Recently played", "Banned" to "Banned")
        for ((name, label) in saved) {
            assertEquals(label, openTab(Route.decode("library/$name/")).label)
            assertEquals(label, LibraryTab.of(name)!!.label)
        }
        assertNull(LibraryTab.of("Something"))
        assertEquals(Route.LibraryList(LibraryTab.Tracks, "a/b"), Route.decode("library/Tracks/a/b"))
        assertEquals(Route.Library, Route.decode("library/Something/"))
    }

    // Sort and filter

    @Test fun `newest first is the order of the server`() {
        assertEquals(listOf("1", "2", "3", "4", "5"), shown(LibrarySort.ADDED))
        assertSame(newest, Cards(newest, kind).shown(LibrarySort.ADDED, "  "))
    }

    @Test fun `by name, and then by who made it`() {
        assertEquals(listOf("5", "2", "3", "4", "1"), shown(LibrarySort.NAME))
    }

    @Test fun `the filter keeps the order, and looks in the title and the artist`() {
        assertEquals(listOf("1", "4"), shown(LibrarySort.ADDED, "OXIA vol"))
        assertEquals(listOf("4", "1"), shown(LibrarySort.NAME, "OXIA vol"))
        assertEquals(listOf("3"), shown(LibrarySort.ADDED, "elan"))
        assertEquals(emptyList<String>(), shown(LibrarySort.ADDED, "nothing"))
    }

    @Test fun `the number of results is said`() {
        assertEquals("2 releases for “ox”", kind.said(2, "ox"))
        assertEquals("1 release for “ox”", kind.said(1, "ox"))
        assertEquals("No releases for “ox”", kind.said(0, "ox"))
        assertEquals("", kind.said(5, ""))
    }

    // Place

    private val ids = List(20) { "c$it" }

    @Test fun `a page is found at the card it was left at`() {
        val place = CardPlace(ids.subList(6, 12), index = 6, offset = 40)
        assertEquals(6, place.indexIn(ids))
        // Something was saved, and something else taken off, on another device.
        assertEquals(7, place.indexIn(listOf("new") + ids))
        assertEquals(4, place.indexIn(ids.drop(2)))
        assertEquals(6, CardPlace.restore(place.save())!!.indexIn(ids))
        assertEquals(40, CardPlace.restore(place.save())!!.offset)
    }

    @Test fun `when that card is gone it is the next one that is still there`() {
        val place = CardPlace(ids.subList(6, 12), index = 6, offset = 0)
        assertEquals(6, place.indexIn(ids - "c6")) // c7 took its place
        assertEquals(4, place.indexIn(ids - listOf("c0", "c1", "c6", "c7"))) // c8
        // None of them is: about where it was, and never past the end.
        assertEquals(6, place.indexIn(List(20) { "other$it" }))
        assertEquals(2, place.indexIn(listOf("x", "y", "z")))
        assertEquals(0, place.indexIn(emptyList()))
    }

    @Test fun `a page that was at its top stays there, whatever came first`() {
        val top = CardPlace(emptyList(), index = -2, offset = 10)
        assertEquals(-2, top.indexIn(listOf("new") + ids))
        assertEquals(-2, CardPlace.restore(top.save())!!.indexIn(ids))
        assertNull(CardPlace.restore(listOf("x")))
    }
}
