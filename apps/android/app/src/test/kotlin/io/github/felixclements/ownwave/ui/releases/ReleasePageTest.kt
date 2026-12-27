package io.github.felixclements.ownwave.ui.releases

import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.api.models.ReleaseHit
import io.github.felixclements.ownwave.api.models.ReleasePage
import io.github.felixclements.ownwave.api.models.Track
import io.github.felixclements.ownwave.ui.search.subtitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReleasePageTest {
    private fun page(albumArtist: String?, vararg credited: String) = ReleasePage(
        id = "r", title = "R", albumArtist = albumArtist, isCompilation = false, songCount = 1, durationSeconds = 60.0,
        songs = listOf(Track(id = "t", title = "T", artists = credited.map { CreditedArtist(id = it.lowercase(), name = it) })),
    )

    @Test fun `the album artist is a link when a song credits them`() {
        assertEquals("oxia", page("OXIA", "Miss Kittin", "Oxia").creditedAlbumArtist()?.id)
        assertNull(page("Various Artists", "Oxia").creditedAlbumArtist())
        assertNull(page(null, "Oxia").creditedAlbumArtist())
        assertNull(page("Oxia").creditedAlbumArtist())
    }

    @Test fun `a release without an album artist only says how long it is`() {
        fun hit(artist: String?, songs: Int) = ReleaseHit(id = "r", title = "R", albumArtist = artist, songCount = songs, matchRank = 0)
        assertEquals("Oxia · 12 songs", subtitle(hit("Oxia", 12)))
        assertEquals("1 song", subtitle(hit(null, 1)))
        assertEquals("2 songs", subtitle(hit(" ", 2)))
    }
}
