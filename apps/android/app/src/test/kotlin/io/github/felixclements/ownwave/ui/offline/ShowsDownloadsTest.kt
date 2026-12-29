package io.github.felixclements.ownwave.ui.offline

import io.github.felixclements.ownwave.reach.Why
import org.junit.Assert.assertEquals
import org.junit.Test

class ShowsDownloadsTest {
    private val away = Why.SERVER_AWAY

    @Test fun `a page that opens without the server shows the downloads until its own content is there`() {
        val page = ShowsDownloads()
        assertEquals(true, page.now(away, hasContent = false))
        // Back: they stay while the page is read, so nothing jumps to a spinner and back.
        assertEquals(true, page.now(null, hasContent = false))
        assertEquals(false, page.now(null, hasContent = true))
        // It was read today already, but it opens now: what cannot be played should not be all there is.
        assertEquals(true, ShowsDownloads().now(away, hasContent = true))
    }

    @Test fun `a page that is open keeps what it shows when the server goes`() {
        val page = ShowsDownloads()
        assertEquals(false, page.now(null, hasContent = false))
        assertEquals(false, page.now(null, hasContent = true))
        assertEquals(false, page.now(away, hasContent = true))
        assertEquals(false, page.now(null, hasContent = true))
        val empty = ShowsDownloads()
        assertEquals(false, empty.now(null, hasContent = false))
        assertEquals(true, empty.now(away, hasContent = false))
    }

    @Test fun `an answer that it is gone is shown`() {
        val page = ShowsDownloads()
        assertEquals(true, page.now(away, hasContent = false, failed = true))
        assertEquals(true, page.now(null, hasContent = false))
        assertEquals(false, page.now(null, hasContent = false, failed = true))
    }
}
