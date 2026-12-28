package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PersonalPlaylistRequestsTest {
    private val server = MockWebServer()
    private lateinit var apis: ApiFactory.Apis
    private val id = "11111111-1111-1111-1111-111111111111"
    private val entry = "22222222-2222-2222-2222-222222222222"

    @Before fun setUp() {
        server.start()
        apis = ApiFactory(OkHttpClient()).forServer(server.url("/"))
    }

    @After fun tearDown() = server.close()

    private fun enqueue(body: String, code: Int = 200, type: String = "application/json") {
        server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", type).build())
    }

    private fun playlist(more: String = "") =
        """{"id":"$id","name":"Mix","song_count":2,"duration_seconds":642.5,"created_at":"2026-12-27T10:00:00Z","updated_at":"2026-12-27T10:00:00Z","last_used_at":"2026-12-27T10:00:00.123456Z","version":"3-2"$more}"""

    /** The request, and its body without what is not set. */
    private fun sent() = server.takeRequest().let { listOf("${it.method} ${it.target}", it.body?.utf8().orEmpty().replace(Regex("\"[a-z_]+\":null,?"), "").replace(",}", "}")) }

    private val requests get() = apis.personalPlaylistRequests().of(id)

    @Test fun `a page has the entries, and the entry tells two rows with one song apart`() = runBlocking {
        val track = """{"id":"t1","title":"One","artist":"A","duration_seconds":2.5,"banned":true}"""
        enqueue("""{"playlist":${playlist()},"entries":[{"id":"e1","added_at":"2026-12-27T10:00:00Z","track":$track},{"id":"e2","added_at":"2026-12-27T10:00:00Z","track":$track}]}""")
        val page = requests.read(200, 200).getOrThrow()
        assertEquals("GET /api/personal-playlists/$id?limit=200&offset=200", sent()[0])
        assertEquals("3-2", page.playlist.version)
        assertEquals(listOf("t1" to "e1", "t1" to "e2"), page.songs().map { it.id to it.row })
        assertTrue(page.songs().all { it.banned })
    }

    @Test fun `each change asks for what the API knows`() = runBlocking {
        enqueue("""{"playlist":${playlist(""","previous_version":"2-1"""")},"added":[{"id":"e3","track_id":"t1"}],"already_there":["t2"],"missing":[]}""")
        assertEquals("2-1", requests.add(listOf("t1", "t2"), Place(), allowDuplicates = false).getOrThrow().playlist.previousVersion)
        val add = sent()
        assertEquals("POST /api/personal-playlists/$id/entries", add[0])
        assertTrue(add[1], "\"track_ids\":[\"t1\",\"t2\"]" in add[1] && "after" !in add[1] && "first" !in add[1] && "true" !in add[1])

        enqueue("""{"playlist":${playlist()},"added":[],"already_there":[],"missing":[]}""")
        requests.add(listOf("t1"), Place(after = entry), allowDuplicates = true).getOrThrow()
        sent()[1].let { assertTrue(it, "\"after\":\"$entry\"" in it && "\"allow_duplicates\":true" in it && "first" !in it) }

        enqueue("""{"playlist":${playlist()},"removed":[{"track_ids":["t1"],"first":true}]}""")
        requests.remove(listOf(entry)).getOrThrow()
        assertEquals(listOf("POST /api/personal-playlists/$id/entries/remove", """{"entry_ids":["$entry"]}"""), sent())

        enqueue(playlist())
        requests.move(entry, Place(first = true)).getOrThrow()
        assertEquals(listOf("PUT /api/personal-playlists/$id/entries/$entry/position", """{"first":true}"""), sent())

        enqueue(playlist())
        requests.rename("ليل").getOrThrow()
        assertEquals(listOf("PUT /api/personal-playlists/$id", """{"name":"ليل"}"""), sent())

        server.enqueue(MockResponse.Builder().code(204).build())
        requests.delete().getOrThrow()
        assertEquals("DELETE /api/personal-playlists/$id", sent()[0])

        enqueue(playlist(), code = 201)
        assertEquals("Mix", apis.personalPlaylistRequests().create("Mix").getOrThrow().name)
        assertEquals(listOf("POST /api/personal-playlists", """{"name":"Mix"}"""), sent())
    }

    /** The server answers a refused change with plain text. */
    @Test fun `the words of the server show, but not those of something in front of it`() = runBlocking {
        suspend fun words(code: Int, body: String, type: String = "text/plain; charset=utf-8"): String? {
            enqueue(body, code, type)
            return requests.rename("x").exceptionOrNull()?.message.also { server.takeRequest() }
        }
        assertEquals("name must be 1 to 100 characters", words(400, "name must be 1 to 100 characters\n"))
        assertEquals("a playlist holds at most 10,000 songs", words(409, "a playlist holds at most 10,000 songs\n"))
        assertEquals("the library is being scanned; try again in a minute", words(503, "the library is being scanned; try again in a minute\n"))
        assertEquals("The server had a problem (HTTP 503).", words(503, "<html>upstream</html>", "text/html"))
        assertEquals("The server had a problem (HTTP 503).", words(503, "", "text/plain"))
        assertEquals("The server had a problem (HTTP 500).", words(500, "Internal server error\n"))
    }

    /**
     * OkHttp sends a request again when its connection breaks. Twice "add this song again" is a song
     * too many, and twice "make a playlist" a playlist too many.
     */
    @Test fun `a change whose connection breaks is not sent twice`() = runBlocking {
        // Only once the request was read: cut off earlier, the server may count it after the app has the error.
        val broken = MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
        val added = """{"playlist":${playlist()},"added":[],"already_there":[],"missing":[]}"""
        // A first answer, so that the next request takes the connection it came on.
        enqueue(added)
        requests.add(listOf("t1"), Place(), allowDuplicates = true).getOrThrow()
        server.enqueue(broken)
        enqueue(added)
        val e = requests.add(listOf("t1"), Place(), allowDuplicates = true).exceptionOrNull() as ApiException
        assertNull(e.code)
        assertEquals(2, server.requestCount)
    }

    @Test fun `it is a list the player can read on in, from any place`() = runBlocking {
        val track = """{"id":"t1","title":"One"}"""
        val source = Source.personalPlaylist(id, "Mix")
        enqueue("""{"playlist":${playlist().replace("\"song_count\":2", "\"song_count\":202")},"entries":[{"id":"e1","added_at":"2026-12-27T10:00:00Z","track":$track}]}""")
        val page = apis.songPage(source, 200, 200).getOrThrow()
        assertEquals("GET /api/personal-playlists/$id?limit=200&offset=200", sent()[0])
        assertEquals(listOf(200, 201), listOf(page.at, page.next))
        assertTrue(page.more)
        assertEquals("e1", page.songs.single().row)
        enqueue("""{"playlist":${playlist()},"entries":[{"id":"e1","added_at":"2026-12-27T10:00:00Z","track":$track},{"id":"e2","added_at":"2026-12-27T10:00:00Z","track":$track}]}""")
        assertEquals(false, apis.songPage(source, 0, 200).getOrThrow().more)
        // It was deleted: what was read of it plays to its end. Anything else is asked for again.
        enqueue("playlist not found\n", 404, "text/plain")
        apis.songPage(source, 200, 200).getOrThrow().let { assertTrue(it.songs.isEmpty() && !it.more) }
        enqueue("no", 500, "text/plain")
        assertTrue(apis.songPage(source, 200, 200).isFailure)
    }
}
