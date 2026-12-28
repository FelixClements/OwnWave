package io.github.felixclements.ownwave.ui.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchInputTest {
    private val typed = SearchInput().type("deep")

    @Test fun `a filter stays when the text changes, and goes when it is cleared`() {
        val songs = typed.show(Kind.Songs)
        assertEquals(Kind.Songs, songs.type("deep h").filter)
        assertNull(songs.type("").filter)
        assertNull(songs.type("  ").filter)
        assertNull(songs.type("").type("deep").filter)
    }

    @Test fun `the filter that is on goes off when it is pressed again`() {
        assertNull(typed.show(Kind.Songs).show(Kind.Songs).filter)
        assertNull(typed.show(Kind.Songs).show(null).filter)
        assertEquals(Kind.Artists, typed.show(Kind.Songs).show(Kind.Artists).filter)
    }

    @Test fun `back leaves the filter, then the text, then the page`() {
        val filtered = typed.show(Kind.Songs).show(Kind.Artists)
        assertTrue(filtered.canGoBack)
        assertEquals(typed, filtered.back())
        assertTrue(typed.canGoBack)
        assertEquals(SearchInput(), typed.back())
        assertFalse(SearchInput().canGoBack)
        // Only spaces show the same page as nothing.
        assertFalse(SearchInput().type("  ").canGoBack)
    }

    @Test fun `back leaves a page that was opened with a text, once its filter is off`() {
        val opened = SearchInput(opened = "deep", text = "deep")
        assertFalse(opened.canGoBack)
        assertFalse(opened.type("house").canGoBack)
        assertEquals(opened, opened.show(Kind.Songs).back())
    }

    @Test fun `it survives the process, as saved values`() {
        for (input in listOf(SearchInput(), typed, typed.show(Kind.Releases), typed.show(Kind.Playlists), SearchInput("a/b", "c").show(Kind.Stations))) {
            assertEquals(input, SearchInput.restore(input.save()))
        }
    }

    @Test fun `searches from two letters on, for the text without the spaces around it`() {
        assertEquals("", SearchInput().type(" d ").query)
        assertEquals("de", SearchInput().type(" de ").query)
        assertEquals("", SearchInput().type("   ").query)
    }

    @Test fun `says what was found`() {
        val counts = mapOf(Kind.Stations to 2, Kind.Songs to 9, Kind.Artists to 1, Kind.Releases to 0)
        assertEquals("2 stations, 9 songs, 1 artist for “deep”", summaryOf("deep", null, counts))
        assertEquals("9 songs for “deep”", summaryOf("deep", Kind.Songs, counts))
        assertEquals("No results for “deep”", summaryOf("deep", Kind.Releases, counts))
        assertEquals("9 songs, 1 playlist, 1 artist for “deep”", summaryOf("deep", null, counts + (Kind.Stations to 0) + (Kind.Playlists to 1)))
    }
}
