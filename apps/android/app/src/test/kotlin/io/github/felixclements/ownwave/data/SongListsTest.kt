package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.playback.PlayedFrom
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SongListsTest {
    private val server = MockWebServer()
    private lateinit var apis: ApiFactory.Apis
    private val id = "11111111-1111-1111-1111-111111111111"

    @Before fun setUp() {
        server.start()
        apis = ApiFactory(OkHttpClient()).forServer(server.url("/"))
    }

    @After fun tearDown() = server.close()

    private fun enqueue(body: String, code: Int = 200) {
        server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build())
    }

    private suspend fun page(source: Source, offset: Int = 0, limit: Int = 200) = apis.songPage(source, offset, limit).getOrThrow()

    @Test fun `liked songs, in pages up to the total`() = runTest {
        val track = """{"id":"t1","title":"One","artist":"A","album":"B","duration_seconds":2.5,"liked":true,"banned":true,"artists":[{"id":"a","name":"A"}]}"""
        enqueue("""{"tracks":[$track],"total":202}""")
        enqueue("""{"tracks":[$track],"total":201}""")
        val page = page(Source.Liked, offset = 200)
        val url = server.takeRequest().url
        assertEquals("/api/feedback", url.encodedPath)
        assertEquals(listOf("like", "200", "200"), listOf("feedback", "limit", "offset").map(url::queryParameter))
        assertEquals(200, page.at)
        assertEquals(201, page.next)
        assertTrue(page.more)
        val song = page.songs.single()
        assertEquals("t1", song.row)
        assertEquals(2500L, song.durationMs)
        assertTrue(song.liked && song.banned)
        assertEquals("A", song.artists.single().name)
        assertFalse(page(Source.Liked, offset = 200).more)
    }

    @Test fun `a server that does not send a total is asked until a page is not full`() = runTest {
        enqueue("""{"tracks":[{"id":"t1","title":"One"},{"id":"t2","title":"Two"}]}""")
        enqueue("""{"tracks":[{"id":"t3","title":"Three"}]}""")
        assertTrue(page(Source.Liked, limit = 2).more)
        assertFalse(page(Source.Liked, offset = 2, limit = 2).more)
    }

    @Test fun `all tracks keep to the text that filters them`() = runTest {
        enqueue("""{"tracks":[{"id":"t1","title":"One"}]}""")
        enqueue("""{"tracks":[]}""")
        assertFalse(page(Source.allTracks("a b")).more)
        assertEquals("a b", server.takeRequest().url.queryParameter("q"))
        page(Source.allTracks())
        assertEquals(null, server.takeRequest().url.queryParameter("q"))
    }

    @Test fun `recently played has a row for each play`() = runTest {
        enqueue(
            """{"history":[{"track_id":"t1","title":"One","played_at":"2026-12-27T10:00:00Z","artist":null},
               {"track_id":"t1","title":"One","played_at":"2026-12-27T09:00:00.123456Z"}],"total":2}""",
        )
        val songs = page(Source.Recent).songs
        assertEquals(listOf("t1", "t1"), songs.map { it.id })
        assertEquals(2, songs.map { it.row }.toSet().size)
        assertEquals("/api/history", server.takeRequest().url.encodedPath)
    }

    @Test fun `an artist comes whole, release by release`() = runTest {
        enqueue(
            """{"id":"$id","name":"A","song_count":3,"main_genres":[],"releases":[
               {"id":"r1","title":"R1","songs":[{"id":"t1","title":"1"},{"id":"t2","title":"2"}]},{"songs":[{"id":"t3","title":"3"}]}]}""",
        )
        val page = page(Source.artist(id, "A"), offset = 150)
        assertEquals(listOf("t1", "t2", "t3"), page.songs.map { it.id })
        assertEquals(0, page.at)
        assertFalse(page.more)
    }

    @Test fun `a release comes whole, disc by disc, as its page shows it`() = runTest {
        fun song(n: Int, disc: Int?) = """{"id":"t$n","title":"$n","release_id":"$id"${if (disc == null) "" else ""","disc_number":$disc"""}}"""
        enqueue(
            """{"id":"$id","title":"R","is_compilation":false,"song_count":4,"duration_seconds":4,
               "songs":[${song(1, 1)},${song(2, 2)},${song(3, null)},${song(4, 2)}]}""",
        )
        val page = page(Source.release(id, "R"), offset = 150)
        assertEquals(listOf("t1", "t3", "t2", "t4"), page.songs.map { it.id })
        assertEquals(0, page.at)
        assertFalse(page.more)
        assertEquals("/api/releases/$id", server.takeRequest().url.encodedPath)
        enqueue("release not found", code = 404)
        assertEquals(404, (apis.songPage(Source.release(id, "R"), 0).exceptionOrNull() as ApiException).code)
    }

    @Test fun `every list says which release a song is on`() = runTest {
        val track = """{"id":"t1","title":"One","release_id":"r1"}"""
        enqueue("""{"tracks":[$track],"total":1}""")
        enqueue("""{"tracks":[$track]}""")
        enqueue("""{"history":[{"track_id":"t1","title":"One","played_at":"2026-12-27T10:00:00Z","artist":null,"release_id":"r1"}],"total":1}""")
        enqueue("""{"id":"$id","name":"A","song_count":1,"main_genres":[],"releases":[{"id":"r1","title":"R1","songs":[$track]}]}""")
        enqueue("""{"id":"$id","title":"R","is_compilation":false,"song_count":1,"duration_seconds":4,"songs":[$track]}""")
        enqueue(
            """{"playlist":{"id":"$id","spotify_id":"p","name":"P","track_count":1,"matched_count":1,"hidden_count":0,"pick_count":0,"has_cover":false},
               "items":[{"spotify_track_id":"s1","title":"S","artists":[],"first_seen_at":"2026-01-01T00:00:00Z","last_seen_at":"2026-01-01T00:00:00Z",
               "manual":false,"hidden":false,"track_id":"t1","release_id":"r1"}]}""",
        )
        for (source in listOf(Source.Liked, Source.allTracks(), Source.Recent, Source.artist(id, "A"), Source.release(id, "R"), Source.playlist(id, "P"))) {
            assertEquals(source.toString(), "r1", page(source).songs.single().releaseId)
        }
    }

    @Test fun `a playlist has its songs that are in the library, without the hidden ones`() = runTest {
        fun item(n: Int, more: String) =
            """{"spotify_track_id":"s$n","title":"Spotify $n","artists":["X","Y"],"first_seen_at":"2026-01-01T00:00:00Z","last_seen_at":"2026-01-01T00:00:00Z","manual":false$more}"""
        enqueue(
            """{"playlist":{"id":"$id","spotify_id":"p","name":"P","track_count":4,"matched_count":2,"hidden_count":1,"pick_count":0,"has_cover":false},
               "items":[${item(1, ""","hidden":false,"track_id":"t1","local_title":"Local","local_artist":"L","banned":true""")},
               ${item(2, ""","hidden":false""")},${item(3, ""","hidden":true,"track_id":"t3"""")},${item(4, ""","hidden":false,"track_id":"t1"""")}]}""",
        )
        val songs = page(Source.playlist(id, "P")).songs
        assertEquals(listOf("s1" to "t1", "s4" to "t1"), songs.map { it.row to it.id })
        assertEquals("Local" to "L", songs[0].title to songs[0].artist)
        assertEquals("Spotify 4" to "X, Y", songs[1].title to songs[1].artist)
        assertTrue(songs[0].banned)
    }

    @Test fun `a search result is all there is, and a failure is not an empty list`() = runTest {
        assertFalse(page(Source.search("x")).more)
        assertEquals(0, server.requestCount)
        enqueue("""{"error":"no"}""", code = 500)
        assertTrue(apis.songPage(Source.Liked, 0, 200).isFailure)
        assertTrue(apis.songPage(Source.artist("not-a-uuid", "A"), 0, 200).isFailure)
        assertEquals(1, server.requestCount)
    }

    @Test fun `a release that a scan made again is read where it is now, and says so`() = runTest {
        val now = "22222222-2222-2222-2222-222222222222"
        val release = Source.release(id, "R")
        val looked = mutableListOf<String>()
        suspend fun page(to: String?) = apis.songPage(release, 0, 200) { looked += it; to }
        enqueue("release not found", 404)
        enqueue("""{"id":"$now","title":"R","is_compilation":false,"song_count":1,"duration_seconds":2.5,"songs":[{"id":"t1","title":"One"}]}""")
        val page = page(now).getOrThrow()
        assertEquals(listOf("/api/releases/$id", "/api/releases/$now"), List(2) { server.takeRequest().url.encodedPath })
        assertEquals(release.copy(id = now), page.source)
        assertEquals("t1", page.songs.single().id)
        // It is gone, or this cannot be known now.
        enqueue("release not found", 404)
        assertEquals(404, (page(null).exceptionOrNull() as ApiException).code)
        assertEquals(2, looked.size)
        enqueue("no", 500)
        assertTrue(page(now).isFailure)
        assertEquals(2, looked.size)
    }

    @Test fun `a list that a car asks for gets its name from the server`() = runTest {
        enqueue("""{"id":"$id","title":"Double Harbour","is_compilation":false,"song_count":0,"duration_seconds":0,"songs":[]}""")
        assertEquals(Source.release(id, "Double Harbour"), apis.source(PlayedFrom("release", id)).getOrThrow())
        enqueue("""{"playlist":{"id":"$id","name":"Mix","song_count":0,"duration_seconds":0,"created_at":"2026-12-27T10:00:00Z","updated_at":"2026-12-27T10:00:00Z","last_used_at":"2026-12-27T10:00:00Z","version":"1"},"entries":[]}""")
        assertEquals(Source.personalPlaylist(id, "Mix"), apis.source(PlayedFrom("personal_playlist", id)).getOrThrow())
        assertEquals(Source.Liked, apis.source(PlayedFrom("liked")).getOrThrow())
        assertEquals(2, server.requestCount)
    }
}
