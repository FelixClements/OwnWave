package io.github.felixclements.ownwave.data

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class YourMusicRequestsTest {
    private val server = MockWebServer()
    private lateinit var requests: YourMusicRequests
    private val id = "11111111-1111-1111-1111-111111111111"
    private val done = MockResponse.Builder().code(204).build()

    @Before fun setUp() {
        server.start()
        requests = ApiFactory(OkHttpClient()).forServer(server.url("/")).yourMusicRequests()
    }

    @After fun tearDown() = server.close()

    private fun enqueue(body: String, code: Int = 200, type: String = "application/json") {
        server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", type).build())
    }

    private fun sent() = server.takeRequest().let { "${it.method} ${it.target}" }

    @Test fun `each change is one request without a body`() = runBlocking {
        repeat(4) { server.enqueue(done) }
        requests.save(id, true).getOrThrow()
        requests.save(id, false).getOrThrow()
        requests.follow(id, true).getOrThrow()
        requests.follow(id, false).getOrThrow()
        assertEquals(
            listOf("PUT /api/releases/$id/saved", "DELETE /api/releases/$id/saved", "PUT /api/artists/$id/followed", "DELETE /api/artists/$id/followed"),
            List(4) { sent() },
        )
    }

    @Test fun `the lists come as the server has them`() = runBlocking {
        enqueue("""{"releases":[{"id":"r1","title":"One","album_artist":"Oxia","year":2004,"song_count":12,"saved_at":"2026-12-27T10:00:00.123456Z"},{"id":"r2","title":"Two","song_count":1,"saved_at":"2026-12-26T10:00:00Z"}]}""")
        assertEquals(listOf(listOf("r1", "Oxia", 2004), listOf("r2", null, null)), requests.releases().getOrThrow().map { listOf(it.id, it.albumArtist, it.year) })
        assertEquals("GET /api/saved-releases", sent())
        enqueue("""{"artists":[{"id":"a1","name":"Oxia","song_count":0,"followed_at":"2026-12-27T10:00:00Z"}]}""")
        assertEquals(0, requests.artists().getOrThrow().single().songCount)
        assertEquals("GET /api/followed-artists", sent())
    }

    @Test fun `a refusal has its status, and an id that is none is not sent`() = runBlocking {
        enqueue("release not found\n", 404, "text/plain")
        assertEquals(404, (requests.save(id, true).exceptionOrNull() as ApiException).code)
        assertNull((requests.save("no id", true).exceptionOrNull() as ApiException).code)
        assertEquals(1, server.requestCount)
    }

    /**
     * OkHttp sends a request again when its connection breaks. On and off can be sent twice, but an "on"
     * that comes again late, after an "off" from another device, saves what the user has just taken off.
     */
    @Test fun `a change whose connection breaks is not sent twice, on or off`() {
        val broken = MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
        for (on in listOf(true, false)) {
            for (change in listOf<suspend (Boolean) -> Result<Unit>>({ requests.save(id, it) }, { requests.follow(id, it) })) {
                runBlocking {
                    // A first answer, so that the next request takes the connection it came on.
                    server.enqueue(done)
                    change(on).getOrThrow()
                    val before = server.requestCount
                    server.enqueue(broken)
                    server.enqueue(done)
                    val e = change(on).exceptionOrNull() as? ApiException
                    assertEquals("on: $on", before + 1, server.requestCount)
                    assertNull(e!!.code)
                    change(on).getOrThrow() // takes the answer that is left
                }
            }
        }
    }
}
