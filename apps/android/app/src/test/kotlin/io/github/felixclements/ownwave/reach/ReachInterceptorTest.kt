package io.github.felixclements.ownwave.reach

import io.github.felixclements.ownwave.auth.AuthInterceptor
import io.github.felixclements.ownwave.auth.SentBy
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.data.Pauses
import io.github.felixclements.ownwave.outbox.session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** Every request goes by [Reach], and tells it what came of it. */
class ReachInterceptorTest {
    @get:Rule val folder = TemporaryFolder()

    private val server = MockWebServer()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val network = MutableStateFlow<Long?>(1)
    private val onlyDownloads = MutableStateFlow<Boolean?>(false)
    private val expired = MutableStateFlow(false)
    private lateinit var anna: Session
    private lateinit var reach: Reach
    private lateinit var client: OkHttpClient
    private var later = 0L
    private var answer: (RecordedRequest) -> MockResponse = { ok() }

    private fun ok(type: String = "application/json") = MockResponse.Builder().code(200).body("{}").addHeader("Content-Type", type).build()
    private fun code(code: Int, vararg headers: Pair<String, String>) =
        MockResponse.Builder().code(code).body("no").apply { headers.forEach { (name, value) -> addHeader(name, value) } }.build()
    private val dropped = MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = answer(request)
        }
        server.start()
        anna = session("anna", server = server.url("/").toString())
        reach = Reach(scope, network, onlyDownloads, expired, Pauses(60_000, 60_000), { System.nanoTime() / 1_000_000 + later }, probe = Probe { anna.server })
        client = OkHttpClient.Builder()
            .followRedirects(false)
            .cache(Cache(folder.root, 1_000_000))
            .addInterceptor(ReachInterceptor(reach) { anna.server })
            .addInterceptor(AuthInterceptor({ anna }, { expired.value }) { expired.value = true })
            .build()
        reach.watch("test", true)
    }

    @After fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun get(path: String, sentBy: Session? = null, body: String? = null): Int {
        val request = Request.Builder().url(server.url(path))
        if (sentBy != null) request.tag(SentBy::class.java, SentBy(sentBy))
        if (body != null) request.post(body.toRequestBody())
        return client.newCall(request.build()).execute().use {
            it.body.bytes()
            it.code
        }
    }

    private fun paths() = generateSequence { server.takeRequest(50, java.util.concurrent.TimeUnit.MILLISECONDS) }.map { it.url.encodedPath }.toList()

    private fun away(): Why? {
        val e = assertThrows(IOException::class.java) { get("/api/stations") }
        return (e as? NotAsked)?.why
    }

    @Test fun `a request that nobody may send does not leave the phone`() {
        for ((set, why) in listOf<Pair<() -> Unit, Why>>({ onlyDownloads.value = true } to Why.ONLY_DOWNLOADS, { expired.value = true } to Why.SIGNED_OUT)) {
            set()
            assertEquals(why, away())
        }
        assertEquals(emptyList<String>(), paths())
    }

    @Test fun `what the user did, downloads and signing in and out go out with only downloads on`() {
        onlyDownloads.value = true
        get("/api/listens", sentBy = anna, body = "{}")
        get("/api/tracks/x/download", sentBy = anna)
        get("/api/auth/device", body = "{}")
        get("/api/logout", body = "")
        assertEquals(listOf("/api/listens", "/api/tracks/x/download", "/api/auth/device", "/api/logout"), paths())
    }

    @Test fun `a server that breaks every connection is away, and the next request does not wait`() {
        answer = { dropped }
        assertEquals(Why.SERVER_AWAY, away())
        paths()
        val since = System.nanoTime()
        assertEquals(Why.SERVER_AWAY, away())
        assertTrue((System.nanoTime() - since) / 1_000_000 < 500)
        assertEquals(emptyList<String>(), paths())
    }

    @Test fun `an edge proxy without the server behind it, a login page and a redirect are no answer`() {
        for (no in listOf(code(502), code(503), code(504), code(302, "Location" to "https://login.example/"), ok("text/html"))) {
            answer = { no }
            assertEquals("$no", Why.SERVER_AWAY, away())
            comesBack()
        }
    }

    /** And stays for a while: else its next return takes longer. */
    private fun comesBack() {
        answer = { ok() }
        reach.hurry()
        val end = System.currentTimeMillis() + 5_000
        while (reach.current != null && System.currentTimeMillis() < end) Thread.sleep(10)
        assertNull(reach.current)
        later += 60_000
    }

    @Test fun `a refusal, a wait and an error of the server itself are answers`() {
        for (no in listOf(code(400), code(404), code(429), code(500), code(503, "Retry-After" to "5"))) {
            answer = { no }
            assertEquals(no.code, get("/api/stations"))
            assertNull(reach.current)
        }
        assertEquals(5, paths().size)
    }

    @Test fun `one that fails while the server answers fails by itself`() {
        answer = { if (it.url.encodedPath == "/api/stations") dropped else ok() }
        assertNull(away())
        assertNull(reach.current)
        // OkHttp itself tries a second time on a new connection. Nothing repeats it after that.
        assertEquals(1, paths().count { it == PROBE_PATH })
    }

    @Test fun `an answer to a like brings the app back`() {
        answer = { dropped }
        away()
        answer = { ok() }
        get("/api/listens", sentBy = anna, body = "{}")
        val end = System.currentTimeMillis() + 5_000
        while (reach.current != null && System.currentTimeMillis() < end) Thread.sleep(10)
        assertNull(reach.current)
    }

    @Test fun `a cover that was shown before is shown again, and another one is not asked for`() {
        answer = { MockResponse.Builder().code(200).body("image").addHeader("Content-Type", "image/jpeg").addHeader("Cache-Control", "private, max-age=0").build() }
        get("/api/stations/a/cover")
        paths()
        onlyDownloads.value = true
        assertEquals(200, get("/api/stations/a/cover"))
        assertThrows(NotAsked::class.java) { get("/api/stations/b/cover") }
        assertEquals(emptyList<String>(), paths())
    }

    @Test fun `an answer from the cache says nothing about the server`() {
        answer = { MockResponse.Builder().code(200).body("{}").addHeader("Content-Type", "application/json").addHeader("Cache-Control", "max-age=3600").build() }
        get("/api/stations/genres")
        answer = { dropped }
        away()
        assertEquals(200, get("/api/stations/genres", sentBy = anna))
        assertEquals(Why.SERVER_AWAY, reach.current)
    }

    @Test fun `a server that hangs lets go of the request`() {
        val stuck = java.util.concurrent.CountDownLatch(1)
        answer = {
            stuck.await()
            ok()
        }
        val since = System.nanoTime()
        assertEquals(Why.SERVER_AWAY, away())
        assertTrue((System.nanoTime() - since) / 1_000_000 in 4_000..7_000)
        stuck.countDown()
    }

    @Test fun `no request goes over a connection of the network before`() {
        scope.launch(Dispatchers.Unconfined) { client.connectionPool.keepTo(network) }
        get("/one")
        get("/two")
        assertEquals(1, client.connectionPool.connectionCount())

        network.value = 2

        assertEquals(0, client.connectionPool.connectionCount())
        assertEquals(200, get("/three"))
    }

    @Test fun `the question goes out without the token, and a page or a redirect does not answer it`() = runBlocking {
        val probe = Probe { anna.server }
        assertTrue(probe())
        val asked = server.takeRequest()
        assertEquals(PROBE_PATH, asked.url.encodedPath)
        assertNull(asked.headers["Authorization"])
        for ((no, isThere) in listOf(code(404) to true, code(500) to false, code(502) to false, code(302) to false, ok("text/html; charset=utf-8") to false, dropped to false)) {
            answer = { no }
            assertEquals("$no", isThere, probe())
        }
        assertTrue("Nobody is signed in", Probe { null }())
    }
}
