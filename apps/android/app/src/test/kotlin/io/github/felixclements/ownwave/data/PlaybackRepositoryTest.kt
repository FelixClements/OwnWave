package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.Listen
import io.github.felixclements.ownwave.auth.Session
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
import java.time.OffsetDateTime
import java.time.ZoneOffset

class PlaybackRepositoryTest {
    private val server = MockWebServer()
    private lateinit var repo: PlaybackRepository
    private lateinit var session: Session

    private val station = "11111111-1111-1111-1111-111111111111"
    private val track = "22222222-2222-2222-2222-222222222222"

    @Before fun setUp() {
        server.start()
        repo = PlaybackRepository(ApiFactory(OkHttpClient()))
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
        assertFalse(repo.ban(session, "not-a-uuid"))
        assertEquals(0, server.requestCount)
    }

    @Test fun `record play posts the station`() = runTest {
        enqueue(204)
        assertTrue(repo.recordPlay(session, track, station))
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/tracks/$track/played", request.url.encodedPath)
        // To the server null is the same as nothing: a play of this moment.
        assertEquals("""{"station_id":"$station","id":null,"played_at":null}""", request.body!!.utf8())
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
        assertFalse(repo.recordListen(session, listen))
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
        assertTrue(repo.setLiked(session, track, liked = true))
        assertTrue(repo.setLiked(session, track, liked = false))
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
        assertFalse(repo.ban(session, track))
        val request = server.takeRequest()
        assertEquals("""{"feedback":"ban"}""", request.body!!.utf8())
        assertEquals(1, server.requestCount)
    }
}
