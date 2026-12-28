package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.api.models.CheckedDownload
import io.github.felixclements.ownwave.auth.AuthInterceptor
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.auth.SessionState
import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.data.ApiFactory
import io.github.felixclements.ownwave.data.FileAnswer
import io.github.felixclements.ownwave.data.Net
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** The requests of the downloads, and the whole way from a server to a file. */
class DownloadRequestsTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private lateinit var session: Session
    private var current: Session? = null
    private lateinit var client: OkHttpClient
    private lateinit var requests: DownloadRequests

    private val track = "22222222-2222-2222-2222-222222222222"
    private val bytes = Random(1).nextBytes(300_000)

    @Before fun setUp() {
        server.start()
        session = Session(server.url("/"), token = "t", userId = "u", username = "me", isAdmin = false)
        current = session
        client = OkHttpClient.Builder().followRedirects(false).addInterceptor(AuthInterceptor({ current }) { current = null }).build()
        requests = DownloadRequests(client, ApiFactory(client))
    }

    @After fun tearDown() = server.close()

    private fun file(code: Int = 200, body: ByteArray = bytes, etag: String = "\"e\"") =
        MockResponse.Builder().code(code).body(Buffer().write(body)).addHeader("ETag", etag).addHeader("X-Download-Version", "v").addHeader("Content-Type", "audio/ogg")

    private fun next(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS)!!

    private suspend fun DownloadServer.Incoming.all(): ByteArray {
        val all = Buffer()
        val buffer = ByteArray(64 * 1024)
        while (true) all.write(buffer, 0, read(buffer).also { if (it < 0) return all.readByteArray() })
    }

    @Test fun `a whole file, with the token of its session`() = runBlocking {
        server.enqueue(file().build())
        requests.open(session, track, "high", null).use {
            assertEquals(FileAnswer.Whole("\"e\"", 300_000, "v"), it.answer)
            assertArrayEquals(bytes, it.all())
        }
        val request = next()
        assertEquals("/api/tracks/$track/download?quality=high", request.target)
        assertEquals("Bearer t", request.headers["Authorization"])
        assertEquals("identity", request.headers["Accept-Encoding"])
        assertNull(request.headers["Range"])
    }

    @Test fun `a rest is asked for with the ETag of the part`() = runBlocking {
        server.enqueue(file(206, bytes.copyOfRange(100_000, 300_000)).addHeader("Content-Range", "bytes 100000-299999/300000").build())
        requests.open(session, track, "high", From(100_000, Part("p", "\"e\"", 300_000, "v", "high"))).use {
            assertEquals(FileAnswer.Rest("v"), it.answer)
            assertArrayEquals(bytes.copyOfRange(100_000, 300_000), it.all())
        }
        val request = next()
        assertEquals("bytes=100000-", request.headers["Range"])
        assertEquals("\"e\"", request.headers["If-Match"])
    }

    @Test fun `an answer that is cut is no end of a file`() {
        server.enqueue(file().onResponseBody(SocketEffect.ShutdownConnection).build())
        assertThrows(IOException::class.java) { runBlocking { requests.open(session, track, "high", null).use { it.all() } } }
    }

    @Test fun `a redirect or a page is no file, and nothing is sent twice`() = runBlocking {
        val none = FileAnswer.Other(Answer.None(reached = false))
        server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/login").build())
        server.enqueue(MockResponse.Builder().code(200).body("<html>").addHeader("ETag", "\"p\"").addHeader("Content-Type", "text/html").build())
        server.enqueue(MockResponse.Builder().code(408).build())
        server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "1").build())
        server.enqueue(MockResponse.Builder().onRequestStart(SocketEffect.CloseSocket()).build())
        val answers = List(5) { requests.open(session, track, "high", null).use { it.answer } }
        assertEquals(listOf(none, none, FileAnswer.Other(Answer.Refused(408)), FileAnswer.NotReady(1_000), none), answers)
        assertEquals("one for each", 5, generateSequence { server.takeRequest(100, TimeUnit.MILLISECONDS) }.count { it.target.startsWith("/api") })
    }

    @Test fun `connections that died in the background cost one try, not one each`() = runBlocking {
        // Android closes them without a word, and OkHttp notices it only when it uses one.
        repeat(4) { server.enqueue(file().onResponseEnd(SocketEffect.ShutdownConnection).build()) }
        repeat(4) { server.enqueue(file().build()) }
        val pages = List(2) { client.newCall(Request.Builder().url(server.url("/api/stations")).build()).execute() }
        val songs = List(2) { requests.open(session, track, "high", null) }
        pages.forEach { it.use { page -> page.body.bytes() } }
        songs.forEach { it.use { song -> song.all() } }
        val answers = List(3) { requests.open(session, track, "high", null).use { it.answer.also { _ -> it.all() } } }
        assertEquals(listOf(true, true), answers.drop(1).map { it is FileAnswer.Whole })
    }

    @Test fun `nothing goes out for a session that is over, or for an odd id`() = runBlocking {
        val none = FileAnswer.Other(Answer.None(reached = false))
        for (now in listOf(null, session.copy(token = "other"))) {
            current = now
            assertEquals(none, requests.open(session, track, "high", null).answer)
            assertEquals(Answer.None(reached = false), requests.check(session, listOf(track to "v")).answer)
            assertEquals(Answer.None(reached = false), requests.bans(session).answer)
            assertEquals(Answer.None(reached = false), requests.cover(session, track).answer)
        }
        current = session
        assertEquals(FileAnswer.Other(Answer.Refused(400)), requests.open(session, "../admin", "high", null).answer)
        assertEquals(0, server.requestCount)
    }

    @Test fun `what changed is asked for in one request`() = runBlocking {
        fun json(code: Int, body: String) = server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build())
        json(200, """{"tracks":[{"id":"$track","state":"there","version":"w"},{"id":"x","state":"gone"}]}""")
        val said = requests.check(session, listOf(track to "v", "x" to null))
        assertEquals(listOf(CheckedDownload(track, CheckedDownload.State.THERE, "w"), CheckedDownload("x", CheckedDownload.State.GONE)), said.value)
        val request = next()
        assertEquals("POST /api/downloads/check", "${request.method} ${request.target}")
        assertTrue(request.body!!.utf8(), """{"id":"$track","version":"v"}""" in request.body!!.utf8())
        json(404, "{}")
        assertEquals(Answer.Refused(404), requests.check(session, emptyList()).answer)
        server.enqueue(MockResponse.Builder().code(200).body("<html>").addHeader("Content-Type", "text/html").build())
        requests.check(session, emptyList()).let { assertNull(it.value) }
        json(200, "{\"tracks\":3}")
        requests.check(session, emptyList()).let { assertNull(it.value) }
    }

    @Test fun `all banned songs are read, page by page`() = runBlocking {
        val ids = List(3) { "0000000$it-2222-2222-2222-222222222222" }
        fun page(ids: List<String>) = server.enqueue(
            MockResponse.Builder().body("""{"tracks":[${ids.joinToString { """{"id":"$it","title":"T"}""" }}],"total":3}""").addHeader("Content-Type", "application/json").build(),
        )
        page(ids.take(2))
        page(ids.drop(2))
        assertEquals(ids.toSet(), requests.bans(session).value)
        assertTrue("offset=0" in next().target)
        assertTrue("offset=2" in next().target)
        page(ids.take(2))
        server.enqueue(MockResponse.Builder().code(500).build())
        assertNull("half a list would allow the rest", requests.bans(session).value)
    }

    @Test fun `a cover is an image, or there is none`() = runBlocking {
        server.enqueue(MockResponse.Builder().body("jpeg").addHeader("Content-Type", "image/jpeg").build())
        server.enqueue(MockResponse.Builder().code(204).build())
        server.enqueue(MockResponse.Builder().body("<html>").addHeader("Content-Type", "text/html").build())
        assertEquals("jpeg", requests.cover(session, track).value?.decodeToString())
        assertEquals(0, requests.cover(session, track).value?.size)
        assertNull(requests.cover(session, track).value)
    }

    @Test fun `a saved cover is shown only when the server cannot be reached`() {
        val saved = File(folder.root, "cover").apply { writeText("saved") }
        val covers = client.newBuilder().addInterceptor(SavedCovers({ session }) { id -> saved.takeIf { id == track } }).build()
        fun get(path: String) = covers.newCall(Request.Builder().url(session.server.resolve(path)!!).build()).execute().use { it.code to it.body.string() }
        server.enqueue(MockResponse.Builder().body("new").build())
        server.enqueue(MockResponse.Builder().code(500).body("error").build())
        assertEquals(200 to "new", get("/api/tracks/$track/cover"))
        assertEquals(500 to "error", get("/api/tracks/$track/cover"))
        server.close()
        assertEquals(200 to "saved", get("/api/tracks/$track/cover?size=300"))
        assertEquals(200 to "saved", get("/api/releases/$track/cover"))
        for (path in listOf("/api/tracks/other/cover", "/api/tracks/$track", "/api/playlists/$track/cover")) assertThrows(IOException::class.java) { get(path) }
    }

    // --- The whole way ---------------------------------------------------------------------------

    /** The server of #200 in small: one song that can change, whose connection breaks halfway. */
    private inner class SmallServer(var sound: ByteArray, var etag: String) : Dispatcher() {
        var cut = true
        var ignoresParts = false
        var onCut = {}
        override fun dispatch(request: RecordedRequest): MockResponse {
            val json = MockResponse.Builder().addHeader("Content-Type", "application/json")
            val path = request.url.encodedPath
            if (path == "/api/downloads/check") return json.body("""{"tracks":[]}""").build()
            if (path == "/api/feedback") return json.body("""{"tracks":[],"total":0}""").build()
            if (!path.endsWith("/download")) return MockResponse.Builder().code(204).build()
            val from = request.headers["Range"]?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
            if (from == null || ignoresParts) {
                val answer = file(body = sound, etag = etag)
                if (cut) answer.throttleBody(1L * MB, 20, TimeUnit.MILLISECONDS).onResponseBody(SocketEffect.ShutdownConnection).also { onCut() }
                cut = false
                return answer.build()
            }
            if (request.headers["If-Match"] != etag) return MockResponse.Builder().code(412).build()
            return file(206, sound.copyOfRange(from, sound.size), etag).addHeader("Content-Range", "bytes $from-${sound.size - 1}/${sound.size}").build()
        }
    }

    private fun download(small: SmallServer): ByteArray = runBlocking {
        server.dispatcher = small
        val scope = CoroutineScope(Dispatchers.Default + Job())
        try {
            val downloads = Downloads(
                folder.newFolder(), scope, Dispatchers.IO.limitedParallelism(1), Dispatchers.IO, MutableStateFlow(SessionState.SignedIn(session)),
                MutableStateFlow(DownloadSettings()), MutableStateFlow(Net(1, metered = false, roaming = false)), requests,
                object : OutboxKnows {
                    override val changes = flowOf<Unit>()
                    override suspend fun bansOf(session: Session) = emptyMap<String, Boolean>()
                    override fun hasDownloads(server: String): Boolean? = null
                    override fun learned(session: Session, answer: Answer) = Unit
                },
                object : DownloadWaker {
                    override fun now(wifiOnly: Boolean, again: Boolean) = Unit
                    override fun at(atMs: Long, wifiOnly: Boolean) = Unit
                    override fun none() = Unit
                },
                free = { GB },
            )
            withTimeout(20_000) {
                downloads.change(session) { put(Source.Liked, listOf(song(track))) }
                val run = scope.launch { downloads.run() }
                while (!downloads.has(track)) delay(20)
                run.join()
                val local = downloads.fileOf(track)!!
                assertTrue(downloads.isWhole(local))
                local.file.readBytes()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun `a file that was cut goes on, and is the same byte by byte`() {
        val small = SmallServer(Random(2).nextBytes(5 * MB + 3), "\"one\"")
        assertArrayEquals(small.sound, download(small))
    }

    @Test fun `a file that changed between two halves is the new one, also when the server ignores the part`() {
        for (ignores in listOf(false, true)) {
            val small = SmallServer(Random(3).nextBytes(5 * MB), "\"one\"")
            small.ignoresParts = ignores
            val new = Random(4).nextBytes(5 * MB)
            small.onCut = {
                small.sound = new
                small.etag = "\"two\""
            }
            assertArrayEquals("$ignores", new, download(small))
        }
    }
}
