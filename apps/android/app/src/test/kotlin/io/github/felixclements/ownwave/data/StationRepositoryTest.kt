package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.api.models.Station
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class StationRepositoryTest {
    private val server = MockWebServer()
    private lateinit var repo: StationRepository
    private lateinit var session: Session

    private val station = "11111111-1111-1111-1111-111111111111"
    private val artist = "44444444-4444-4444-4444-444444444444"

    private val artistStation = """{"id":"$station","name":"Vela North","shared":false,"kind":"custom","all_playlists":false,
      "playlist_ids":[],"genres":[],"main_genres":[],"enhance":true,"track_count":84,"updated_at":"2026-12-20T10:00:00Z",
      "artist":{"id":"$artist","name":"Vela North"},"similar_songs":true,"artist_track_count":42,"similar_track_count":42}"""

    @Before fun setUp() {
        server.start()
        repo = StationRepository(ApiFactory(OkHttpClient()))
        session = Session(server.url("/"), token = "t", userId = "u", username = "me", isAdmin = false)
    }

    @After fun tearDown() = server.close()

    private fun enqueue(code: Int, body: String) {
        server.enqueue(
            MockResponse.Builder().code(code).body(body).addHeader("Content-Type", "application/json").build(),
        )
    }

    @Test fun `browse asks for the node and parses items`() = runTest {
        enqueue(
            200,
            """{"id":"genre:techno","title":"Techno","items":[
              {"id":"station:$station","title":"Techno","browsable":false,"playable":true,
               "station_id":"$station","track_count":12,"artwork_url":"/api/stations/$station/cover"}
            ]}""",
        )
        val items = repo.browse(session, "genre:techno").getOrThrow()
        assertEquals(station, items.single().stationId)
        assertEquals("/api/stations/$station/cover", items.single().artworkUrl)
        val url = server.takeRequest().url
        assertEquals("/api/browse", url.encodedPath)
        assertEquals("genre:techno", url.queryParameter("node"))
    }

    @Test fun `browse failure is a failure and not retried`() = runTest {
        enqueue(404, """{"error":"unknown node"}""")
        assertTrue(repo.browse(session, "genre:gone").isFailure)
        assertEquals(1, server.requestCount)
    }

    @Test fun `a server without Home says so with a 404`() = runTest {
        enqueue(404, "404 page not found")
        assertEquals(404, (repo.home(session).exceptionOrNull() as ApiException).code)
        assertEquals("/api/home", server.takeRequest().url.encodedPath)
        assertEquals("it is asked once", 1, server.requestCount)
    }

    @Test fun `Home of an older server is made of its stations and what was played last`() = runTest {
        enqueue(200, """{"stations":[$artistStation]}""")
        enqueue(500, "{}")
        val home = repo.olderHome(session).getOrThrow()
        assertEquals("without what was played last there is still the rest", listOf("your_stations"), home.sections.map { it.type })
        assertEquals(listOf("/api/stations", "/api/browse"), List(2) { server.takeRequest().url.encodedPath })

        enqueue(200, """{"stations":[$artistStation]}""")
        enqueue(200, """{"id":"recent","title":"Recently played","items":[{"id":"station:$station","title":"x","browsable":false,"playable":true,"station_id":"$station"}]}""")
        assertEquals(listOf("jump_back_in", "your_stations"), repo.olderHome(session).getOrThrow().sections.map { it.type })

        enqueue(500, "{}")
        assertTrue(repo.olderHome(session).isFailure)
    }

    @Test fun `search trims the query and parses hits`() = runTest {
        enqueue(
            200,
            """{"query":"techno","results":[
              {"id":"station:$station","title":"Techno","browsable":false,"playable":true,"reason":"genre","station_id":"$station"}
            ]}""",
        )
        val hits = repo.searchStations(session, "  techno ").getOrThrow()
        assertEquals(station, hits.single().stationId)
        val url = server.takeRequest().url
        assertEquals("/api/search/stations", url.encodedPath)
        assertEquals("techno", url.queryParameter("q"))
    }

    @Test fun `an artist comes with their releases and the user's station`() = runTest {
        enqueue(
            200,
            """{"id":"$artist","name":"Vela North","song_count":2,"main_genres":["techno"],"similar_count":38,"station":$artistStation,
              "releases":[
                {"id":"r1","title":"Beacon","songs":[{"id":"t1","title":"One","artist":"Vela North; Akra Sol",
                  "artists":[{"id":"$artist","name":"Vela North"},{"id":"a2","name":"Akra Sol"}]}]},
                {"songs":[{"id":"t2","title":"Two","artist":"Vela North"}]}
              ]}""",
        )
        val page = repo.artist(session, artist).getOrThrow()
        assertEquals("/api/artists/$artist", server.takeRequest().url.encodedPath)
        assertEquals(38, page.similarCount)
        assertEquals(station, page.station?.id)
        assertEquals(listOf("Vela North", "Akra Sol"), page.releases[0].songs.single().artists?.map { it.name })
        assertNull(page.releases[1].id)
        assertNull(page.releases[1].songs.single().artists)
    }

    @Test fun `an artist who is gone says so with the status, a malformed id is never sent`() = runTest {
        enqueue(404, """{"error":"artist not found"}""")
        val gone = repo.artist(session, artist).exceptionOrNull() as ApiException
        assertEquals(404, gone.code)
        assertTrue(repo.artist(session, "../admin").isFailure)
        assertEquals(1, server.requestCount)
    }

    @Test fun `starting an artist station sends the artist alone`() = runTest {
        enqueue(201, artistStation)
        val created = repo.createArtistStation(session, artist).getOrThrow()
        assertEquals(station, created.id)
        assertEquals(artist, created.artist?.id)
        assertEquals(Station.Kind.CUSTOM, created.kind)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/stations", request.url.encodedPath)
        assertEquals(mapOf("artist_id" to JsonPrimitive(artist)), sent(request))
    }

    @Test fun `the editor also sends a name and the similar songs switch`() = runTest {
        enqueue(201, artistStation)
        repo.createArtistStation(session, artist, name = "Vela", similarSongs = false).getOrThrow()
        assertEquals(
            mapOf("artist_id" to JsonPrimitive(artist), "name" to JsonPrimitive("Vela"), "similar_songs" to JsonPrimitive(false)),
            sent(server.takeRequest()),
        )
    }

    private val songStation = """{"id":"$station","name":"Nude","shared":false,"kind":"custom","all_playlists":false,
      "playlist_ids":[],"genres":[],"main_genres":[],"enhance":false,"track_count":40,"updated_at":"2026-12-28T10:00:00Z",
      "song":{"id":"$artist","title":"Nude","artist":"Vela North","in_library":true}}"""

    @Test fun `starting a station from a song sends the song alone, also when there is one already`() = runTest {
        for (code in listOf(201, 200)) {
            enqueue(code, songStation)
            val made = repo.createSongStation(session, artist).getOrThrow()
            assertEquals(station to "Nude", made.id to made.song?.title)
            val request = server.takeRequest()
            assertEquals("POST /api/stations", "${request.method} ${request.url.encodedPath}")
            assertEquals(mapOf("song_id" to JsonPrimitive(artist)), sent(request))
        }
    }

    @Test fun `a song without a station says why, in the words of the server`() = runTest {
        for ((code, why) in listOf(409 to "No songs in your library sound like this one yet", 400 to "This song is not in the library")) {
            enqueue(code, """{"error":"$why"}""")
            val error = repo.createSongStation(session, artist).exceptionOrNull() as ApiException
            assertEquals(code to why, error.code to error.message)
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun `a station from a song is asked for once when the answer is lost`() = runTest {
        enqueue(201, songStation)
        repo.createSongStation(session, artist).getOrThrow()
        // Only once the request was read: cut off earlier, the server may count it after the app has the error.
        repeat(2) { server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()) }
        assertNull((repo.createSongStation(session, artist).exceptionOrNull() as ApiException).code)
        assertEquals(2, server.requestCount)
    }

    private val playlistStation = """{"id":"$station","name":"Mix","shared":false,"kind":"custom","all_playlists":false,
      "playlist_ids":[],"genres":[],"main_genres":[],"enhance":false,"track_count":40,"updated_at":"2026-12-28T10:00:00Z",
      "personal_playlist":{"id":"$artist","name":"Night"},"playlist_track_count":20}"""

    @Test fun `starting a station from a playlist sends the playlist alone, also when there is one already`() = runTest {
        for (code in listOf(201, 200)) {
            enqueue(code, playlistStation)
            val made = repo.createPlaylistStation(session, artist).getOrThrow()
            assertEquals(listOf(station, artist, "Night", 20), listOf(made.id, made.personalPlaylist?.id, made.personalPlaylist?.name, made.playlistTrackCount))
            val request = server.takeRequest()
            assertEquals("POST /api/stations", "${request.method} ${request.url.encodedPath}")
            assertEquals(mapOf("personal_playlist_id" to JsonPrimitive(artist)), sent(request))
        }
    }

    @Test fun `an empty or deleted playlist says why it has no station, in the words of the server`() = runTest {
        for ((code, why) in listOf(409 to "This playlist is empty. Add songs to it, then start its station.", 404 to "playlist not found")) {
            enqueue(code, """{"error":"$why"}""")
            val error = repo.createPlaylistStation(session, artist).exceptionOrNull() as ApiException
            assertEquals(code to why, error.code to error.message)
        }
    }

    /** The fields a request sets; the server reads null as left out. */
    private fun sent(request: RecordedRequest): Map<String, JsonElement> =
        Json.parseToJsonElement(request.body!!.utf8()).jsonObject.filterValues { it != JsonNull }

    @Test fun `a blank search sends nothing`() = runTest {
        assertTrue(repo.searchStations(session, "   ").getOrThrow().isEmpty())
        assertEquals(0, server.requestCount)
    }
}
