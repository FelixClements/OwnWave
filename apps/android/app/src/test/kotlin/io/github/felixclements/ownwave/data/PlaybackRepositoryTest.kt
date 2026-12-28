package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.Listen
import io.github.felixclements.ownwave.auth.AuthInterceptor
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.outbox.Entry
import io.github.felixclements.ownwave.outbox.Report
import io.github.felixclements.ownwave.outbox.owner
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.Headers.Companion.headersOf
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

class PlaybackRepositoryTest {
    private val server = MockWebServer()
    private lateinit var repo: PlaybackRepository
    private lateinit var session: Session

    private val station = "11111111-1111-1111-1111-111111111111"
    private val track = "22222222-2222-2222-2222-222222222222"
    private val entryId = "55555555-5555-5555-5555-555555555555"

    private suspend fun send(report: Report) =
        repo.send(session, listOf(Entry(entryId, session.owner, Instant.parse("2026-12-27T10:00:00Z").toEpochMilli(), report)))

    @Before fun setUp() {
        server.start()
        repo = PlaybackRepository(ApiFactory(OkHttpClient.Builder().followRedirects(false).build()))
        session = Session(server.url("/"), token = "t", userId = "u", username = "me", isAdmin = false)
    }

    @After fun tearDown() = server.close()

    private fun enqueue(code: Int, body: String = "") {
        server.enqueue(
            MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build(),
        )
    }

    @Test fun `queue parses tracks in order`() = runTest {
        enqueue(
            200,
            """{"queue":[
              {"id":"$track","title":"One","position":0,"liked":true,"artist":"A","duration_seconds":200.5},
              {"id":"33333333-3333-3333-3333-333333333333","title":"Two","position":1,"liked":false}
            ]}""",
        )
        val tracks = repo.queue(session, station).getOrThrow()
        assertEquals(listOf("One", "Two"), tracks.map { it.title })
        assertTrue(tracks[0].liked)
        assertEquals("/api/stations/$station/queue", server.takeRequest().url.encodedPath)
    }

    @Test fun `queue failure is a failure, not an empty list`() = runTest {
        enqueue(404, """{"error":"not found"}""")
        assertTrue(repo.queue(session, station).isFailure)
        assertEquals(1, server.requestCount)
    }

    @Test fun `similar songs go by the songs heard, without the ones left out`() = runTest {
        enqueue(200, """{"songs":[{"id":"$track","title":"One","position":0,"liked":false}]}""")
        assertEquals(listOf("One"), repo.similarSongs(session, like = listOf("a", "b"), leaveOut = listOf("a", "b", "c")).getOrThrow().map { it.title })
        val request = server.takeRequest()
        assertEquals("POST /api/similar-songs", "${request.method} ${request.url.encodedPath}")
        assertEquals("""{"track_ids":["a","b"],"exclude_track_ids":["a","b","c"]}""", request.body!!.utf8())
    }

    @Test fun `no similar songs is an answer, and an error is none`() = runTest {
        enqueue(200, """{"songs":[],"reason":"not_analysed"}""")
        assertEquals(emptyList<Any>(), repo.similarSongs(session, listOf("a"), emptyList()).getOrThrow())
        enqueue(503, """{"error":"no"}""")
        assertTrue(repo.similarSongs(session, listOf("a"), emptyList()).isFailure)
        assertEquals(2, server.requestCount)
    }

    @Test fun `bad ids are never sent`() = runTest {
        assertTrue(repo.queue(session, "../admin").isFailure)
        assertEquals(Answer.Refused(400), send(Report.Switch(Report.What.BAN, "not-a-uuid", on = true)))
        assertEquals(Answer.Refused(400), send(Report.Switch(Report.What.HIDE, track, on = false, stationId = "../admin")))
        assertEquals(Answer.Refused(400), send(Report.Play("../admin", null)))
        assertEquals(0, server.requestCount)
    }

    @Test fun `record play posts the station, the id and the time`() = runTest {
        enqueue(204)
        assertEquals(Answer.Done, send(Report.Play(track, station)))
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/tracks/$track/played", request.url.encodedPath)
        // With its id and time, so that it can come late and more than once.
        assertEquals("""{"station_id":"$station","id":"$entryId","played_at":"2026-12-27T10:00:00Z"}""", request.body!!.utf8())
    }

    @Test fun `a listen is posted as the server reads it, and not retried`() = runTest {
        enqueue(500)
        val listen = Listen(
            id = "44444444-4444-4444-4444-444444444444",
            trackId = track,
            // A whole minute: the seconds must be there all the same.
            startedAt = OffsetDateTime.of(2026, 12, 27, 10, 0, 0, 0, ZoneOffset.UTC),
            secondsHeard = 12.5,
            endReason = Listen.EndReason.NEXT,
            fromType = "station",
            fromId = station,
        )
        assertEquals(Answer.Failed(500), send(Report.Heard(listen)))
        assertEquals(1, server.requestCount)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/listens", request.url.encodedPath)
        assertEquals(
            """{"listens":[{"id":"44444444-4444-4444-4444-444444444444","track_id":"$track",""" +
                """"started_at":"2026-12-27T10:00:00Z","seconds_heard":12.5,"end_reason":"next",""" +
                """"from_type":"station","from_id":"$station"}]}""",
            request.body!!.utf8(),
        )
    }

    @Test fun `like posts and unlike deletes`() = runTest {
        enqueue(204)
        enqueue(204)
        assertEquals(Answer.Done, send(Report.Switch(Report.What.LIKE, track, on = true)))
        assertEquals(Answer.Done, send(Report.Switch(Report.What.LIKE, track, on = false)))
        val like = server.takeRequest()
        assertEquals("POST", like.method)
        assertEquals("/api/tracks/$track/feedback", like.url.encodedPath)
        assertEquals("""{"feedback":"like"}""", like.body!!.utf8())
        val unlike = server.takeRequest()
        assertEquals("DELETE", unlike.method)
        assertEquals("/api/tracks/$track/feedback", unlike.url.encodedPath)
        assertEquals("""{"feedback":"like"}""", unlike.body!!.utf8())
    }

    @Test fun `ban posts ban and reports failure without retrying`() = runTest {
        enqueue(500)
        assertEquals(Answer.Failed(500), send(Report.Switch(Report.What.BAN, track, on = true)))
        val request = server.takeRequest()
        assertEquals("""{"feedback":"ban"}""", request.body!!.utf8())
        assertEquals(1, server.requestCount)
    }

    @Test fun `never play, allow, not in this station and bring back`() = runTest {
        repeat(3) { enqueue(204) }
        send(Report.Switch(Report.What.BAN, track, on = false))
        send(Report.Switch(Report.What.HIDE, track, on = true, stationId = station))
        send(Report.Switch(Report.What.HIDE, track, on = false, stationId = station))
        val requests = List(3) { server.takeRequest() }
        assertEquals(
            listOf("DELETE /api/tracks/$track/feedback", "POST /api/stations/$station/hidden-tracks", "DELETE /api/stations/$station/hidden-tracks/$track"),
            requests.map { "${it.method} ${it.url.encodedPath}" },
        )
        assertEquals(listOf("""{"feedback":"ban"}""", """{"track_id":"$track"}"""), requests.take(2).map { it.body!!.utf8() })
    }

    @Test fun `the question whether late plays are known has no songs`() = runTest {
        enqueue(200, """{"tracks":[]}""")
        assertEquals(Answer.Done, repo.knowsLatePlays(session))
        val request = server.takeRequest()
        assertEquals("""POST /api/downloads/check {"tracks":[]}""", "${request.method} ${request.url.encodedPath} ${request.body!!.utf8()}")
        enqueue(404, "404 page not found")
        assertEquals(Answer.Refused(404), repo.knowsLatePlays(session))
        // The page of a hotel says neither yes nor no.
        server.enqueue(MockResponse.Builder().code(200).body("<html>").addHeader("Content-Type", "text/html").build())
        assertEquals(Answer.None(reached = false), repo.knowsLatePlays(session))
    }

    /** Whatever comes back, OkHttp may not send it a second time by itself. */
    @Test fun `each answer is told apart, for one request`() = runTest {
        val like = Report.Switch(Report.What.LIKE, track, on = true)
        val page = MockResponse.Builder().code(200).body("<html>Sign in</html>").addHeader("Content-Type", "text/html").build()
        val answers = listOf(
            MockResponse(code = 204) to Answer.Done,
            MockResponse(code = 400) to Answer.Refused(400),
            MockResponse(code = 401) to Answer.SignedOut,
            MockResponse(code = 404) to Answer.Refused(404),
            MockResponse(code = 408) to Answer.Refused(408),
            MockResponse(code = 421) to Answer.Refused(421),
            MockResponse(code = 429, headers = headersOf("Retry-After", "60")) to Answer.Wait(60_000),
            MockResponse(code = 500) to Answer.Failed(500),
            MockResponse(code = 503) to Answer.Failed(503),
            MockResponse(code = 503, headers = headersOf("Retry-After", "0")) to Answer.Wait(0),
            MockResponse(code = 302, headers = headersOf("Location", "/login")) to Answer.None(reached = false),
            MockResponse(code = 307, headers = headersOf("Location", "/login")) to Answer.None(reached = false),
            MockResponse(code = 200) to Answer.None(reached = false),
            page to Answer.None(reached = false),
        )
        answers.forEachIndexed { i, (response, answer) ->
            server.enqueue(response)
            assertEquals("$response", answer, send(like))
            assertEquals("$response", i + 1, server.requestCount)
        }
    }

    @Test fun `an answer that is lost is not no connection`() = runTest {
        // On a connection that was used before, OkHttp likes to try once more.
        enqueue(204)
        send(Report.Play(track, null))
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build())
        assertEquals(Answer.None(reached = true), send(Report.Play(track, null)))
        assertEquals(2, server.requestCount)
        server.close()
        assertEquals(Answer.None(reached = false), send(Report.Play(track, null)))
    }

    @Test fun `a report goes out with the token of its own session only`() = runTest {
        var current: Session? = session
        val dead = mutableListOf<Session>()
        val client = OkHttpClient.Builder().followRedirects(false).addInterceptor(AuthInterceptor({ current }) { dead += it }).build()
        repo = PlaybackRepository(ApiFactory(client))
        enqueue(204)
        assertEquals(Answer.Done, send(Report.Play(track, null)))
        assertEquals("Bearer t", server.takeRequest().headers["Authorization"])

        // Somebody else signs in between the outbox and the interceptor.
        current = session.copy(token = "other", userId = "other")
        assertEquals(Answer.None(reached = false), send(Report.Play(track, null)))
        current = null
        assertEquals(Answer.None(reached = false), send(Report.Play(track, null)))
        assertEquals(1, server.requestCount)

        current = session
        enqueue(401)
        assertEquals(Answer.SignedOut, send(Report.Play(track, null)))
        assertEquals(listOf(session), dead)
        assertEquals(2, server.requestCount)
    }
}
