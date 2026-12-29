package io.github.felixclements.ownwave.artwork

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkUrisTest {
    private val id = "11111111-1111-1111-1111-111111111111"
    private val base = "content://${ArtworkUris.AUTHORITY}"

    @Test fun `server artwork paths become content uris`() {
        assertEquals("$base/stations/$id", ArtworkUris.fromServerPath("/api/stations/$id/cover"))
        assertEquals("$base/playlists/$id", ArtworkUris.fromServerPath("/api/playlists/$id/cover"))
        assertEquals("$base/tracks/$id", ArtworkUris.track(id))
        assertEquals("$base/stations/$id", ArtworkUris.station(id))
    }

    @Test fun `content uri segments map back to the server path`() {
        assertEquals("api/stations/$id/cover", ArtworkUris.serverPath(listOf("stations", id)))
        assertEquals("api/tracks/$id/cover", ArtworkUris.serverPath(listOf("tracks", id)))
    }

    @Test fun `the cover of a daily station follows the day`() {
        assertEquals("$base/stations/$id?v=2026-12-29", ArtworkUris.station(id, LocalDate.parse("2026-12-29")))
        assertEquals("$base/stations/$id", ArtworkUris.station(id))
        assertEquals("the provider passes it on", "2026-12-29", ArtworkUris.version("2026-12-29"))
    }

    @Test fun `anything else is refused`() {
        assertNull(ArtworkUris.fromServerPath(null))
        assertNull(ArtworkUris.fromServerPath("/api/users/$id/cover"))
        assertNull(ArtworkUris.fromServerPath("https://evil.example/api/stations/$id/cover"))
        assertNull(ArtworkUris.serverPath(listOf("stations")))
        assertNull(ArtworkUris.serverPath(listOf("stations", id, "x")))
        assertNull(ArtworkUris.serverPath(listOf("me", "devices")))
        assertNull(ArtworkUris.serverPath(listOf("stations", "..")))
        assertNull(ArtworkUris.serverPath(listOf("stations", "a%2F..")))
        assertNull(ArtworkUris.track("../../admin"))
    }

    @Test fun `releases and personal playlists have covers, the playlist's follows its version`() {
        assertEquals("$base/releases/$id", ArtworkUris.release(id))
        assertEquals("api/releases/$id/cover", ArtworkUris.serverPath(listOf("releases", id)))
        assertEquals("$base/personal-playlists/$id?v=12-3", ArtworkUris.personalPlaylist(id, "12-3"))
        assertEquals("$base/personal-playlists/$id", ArtworkUris.personalPlaylist(id, null))
        assertEquals("api/personal-playlists/$id/cover", ArtworkUris.serverPath(listOf("personal-playlists", id)))
        assertEquals("12-3", ArtworkUris.version("12-3"))
        for (bad in listOf(null, "", "1&x=2", "../1", "1 2", "1".repeat(65))) assertNull(bad, ArtworkUris.version(bad))
        assertNull(ArtworkUris.release("../../admin"))
        assertNull(ArtworkUris.personalPlaylist("a/b", "1"))
    }

    @Test fun `only the app and the car see the cover of a personal playlist`() {
        val own = "io.github.felixclements.ownwave"
        val playlist = listOf("personal-playlists", id)
        assertTrue(ArtworkUris.mayRead(playlist, own, own))
        assertTrue(ArtworkUris.mayRead(playlist, "com.google.android.projection.gearhead", own))
        for (other in listOf("com.example.other", "com.android.systemui", null)) {
            assertFalse(other, ArtworkUris.mayRead(playlist, other, own))
            // As before: the notification and others need these.
            for (kind in listOf("stations", "playlists", "tracks", "releases")) assertTrue(kind, ArtworkUris.mayRead(listOf(kind, id), other, own))
        }
    }
}
