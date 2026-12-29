package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.auth.AuthInterceptor
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.data.ApiFactory
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** What is asked of the server for the downloaded stations and lists. */
class ListRequestsTest {
    private val server = MockWebServer()
    private lateinit var session: Session
    private var current: Session? = null
    private lateinit var lists: ListRequests

    private val id = "11111111-1111-1111-1111-111111111111"
    private val time = "2026-12-27T10:00:00Z"

    @Before fun setUp() {
        server.start()
        session = Session(server.url("/"), token = "t", userId = "u", username = "me", isAdmin = false)
        current = session
        val client = OkHttpClient.Builder().followRedirects(false).addInterceptor(AuthInterceptor({ current }) { current = null }).build()
        lists = ListRequests(ApiFactory(client))
    }

    @After fun tearDown() = server.close()

    private fun answers(body: String, code: Int = 200, type: String = "application/json", vararg headers: Pair<String, String>) =
        server.enqueue(MockResponse.Builder().code(code).body(body).addHeader("Content-Type", type).also { headers.forEach { (name, value) -> it.addHeader(name, value) } }.build())

    private fun asked(): String {
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("Bearer t", request.headers["Authorization"])
        return "${request.method} ${request.target}"
    }

    private fun station(name: String = "One", genres: String = """"techno","house"""", count: Int = 40, updated: String = time) =
        """{"id":"$id","name":"$name","shared":false,"kind":"custom","all_playlists":true,"playlist_ids":[],"genres":[$genres],"main_genres":[],"enhance":false,"track_count":$count,"updated_at":"$updated"}"""

    private suspend fun stationNow(json: String): StationNow {
        answers(json)
        return lists.station(session, id).value!!.also { asked() }
    }

    @Test fun `stations, and what makes one another`() = runBlocking {
        answers("""{"stations":[${station()}]}""")
        val one = lists.stations(session).value!!.single()
        assertEquals("GET /api/stations", asked())
        assertEquals(40, one.pool)
        answers(station())
        assertEquals("alone it is the same", one, lists.station(session, id).value)
        assertEquals("GET /api/stations/$id", asked())
        assertEquals("the order of the genres is nothing", one.rules, stationNow(station(genres = """"house","techno"""")).rules)
        assertEquals("nor is the name", one.rules, stationNow(station(name = "Two", updated = "2026-12-28T10:00:00Z")).rules)
        assertNotEquals(one.mark, stationNow(station(name = "Two", updated = "2026-12-28T10:00:00Z")).mark)
        assertNotEquals(one.rules, stationNow(station(genres = """"house"""")).rules)
    }

    @Test fun `a daily station says what it is, and the others have the rules they had`() = runBlocking {
        val mix = stationNow(station().replace("}", ""","made_for_you":{"type":"daily_mix","date":"2026-12-29"}}"""))
        val next = stationNow(station(updated = "2026-12-28T02:00:00Z").replace("}", ""","made_for_you":{"type":"daily_mix","date":"2026-12-30"}}"""))
        fun list(now: StationNow, source: Source = Source.station(id)) = DownloadList(source, listOf("a"), mark = now.mark)
        assertEquals("daily_mix", list(mix).dailyType)
        assertNull(list(stationNow(station())).dailyType)
        assertNull("a download of version 0.3.0", DownloadList(Source.station(id), listOf("a")).dailyType)
        assertNull(list(mix, Source.release(id, "R")).dailyType)
        assertEquals("the same station the next day", mix.rules, next.rules)
        assertNotEquals("with other songs", mix.mark, next.mark)
    }

    @Test fun `the station of a playlist is found by the playlist, and the others have the rules they had`() = runBlocking {
        val plain = stationNow(station())
        // Of a download from an earlier version of the app: another text would read all stations again.
        assertEquals("true;;[house, techno];false;null;null;null", plain.rules)
        val own = stationNow(station().dropLast(1) + ""","similar_songs":true,"personal_playlist":{"id":"p1","name":"One"}}""")
        fun list(now: StationNow, id: String) = DownloadList(Source.station(id), listOf("a"), mark = now.mark)
        val shelf = Shelf() + DownloadChange(lists = listOf(list(plain, "s1"), list(own, "s2")))
        assertEquals("s2", shelf.stationOf("p1")?.source?.id)
        assertNull(shelf.stationOf("p2"))
    }

    @Test fun `the queue, hidden songs and plays`() = runBlocking {
        answers("""{"queue":[{"id":"a","title":"A","position":0,"liked":false},{"id":"b","title":"B","position":1,"liked":true}]}""")
        assertEquals(listOf("a", "b"), lists.queue(session, id).value!!.map { it.id })
        assertEquals("GET /api/stations/$id/queue", asked())
        answers("""{"tracks":[{"track_id":"a","title":"A"}]}""")
        assertEquals(setOf("a"), lists.hidden(session, id).value)
        assertEquals("GET /api/stations/$id/hidden-tracks", asked())
        answers("""{"history":[{"track_id":"a","title":"A","played_at":"$time","station_id":"$id"},{"track_id":"b","title":"B","played_at":"$time"}],"total":2}""")
        val plays = lists.plays(session, 200).value!!
        assertEquals(listOf(id to "a", null to "b"), plays.map { it.stationId to it.trackId })
        assertEquals(1798365600000, plays[0].at)
        assertTrue(asked().let { "limit=200" in it && "offset=200" in it })
    }

    @Test fun `playlists tell by one request which of them changed`() = runBlocking {
        fun list(synced: String) = """{"playlists":[{"id":"$id","spotify_id":"x","name":"P","track_count":5,"matched_count":3,"hidden_count":0,"pick_count":0,"has_cover":false,"last_synced_at":"$synced"}]}"""
        answers(list(time))
        val before = lists.playlists(session).value!!
        answers(list("2026-12-28T10:00:00Z"))
        assertNotEquals(before, lists.playlists(session).value)
        assertEquals("GET /api/playlists", asked())
        asked()
        answers("""{"playlists":[{"id":"$id","name":"P","song_count":1,"duration_seconds":1,"created_at":"$time","updated_at":"$time","last_used_at":"$time","version":"v7"}]}""")
        assertEquals(mapOf(id to "v7"), lists.personalPlaylists(session).value)
        assertEquals("GET /api/personal-playlists", asked())
    }

    @Test fun `of a Spotify playlist the songs that are in the library and not hidden`() = runBlocking {
        fun item(track: String?, hidden: Boolean) =
            """{"spotify_track_id":"s","title":"T","artists":[],"first_seen_at":"$time","last_seen_at":"$time","manual":false,"hidden":$hidden${track?.let { ""","track_id":"$it"""" }.orEmpty()}}"""
        fun playlist(vararg items: String) =
            answers("""{"playlist":{"id":"$id","spotify_id":"x","name":"New name","track_count":3,"matched_count":2,"hidden_count":1,"pick_count":0,"has_cover":false},"items":[${items.joinToString()}]}""")
        val source = Source(Source.PLAYLIST, id, "Old name")
        playlist(item("a", false), item(null, false), item("b", true))
        val page = lists.page(session, source, 0).value!!
        assertEquals("GET /api/playlists/$id", asked())
        assertEquals(listOf("a"), page.songs.map { it.id })
        assertEquals("New name", page.name)
        playlist(item("a", true), item("b", true))
        assertEquals("the user has hidden all", emptyList<Song>(), ListReader(lists).read(session, source).value!!.songs)
        playlist()
        assertNull("but nothing where some are is no answer", ListReader(lists).read(session, source).value)
    }

    @Test fun `long lists come in pages`() = runBlocking {
        answers("""{"tracks":[{"id":"a","title":"A"}],"total":201}""")
        val liked = lists.page(session, Source.Liked, 200).value!!
        assertTrue(asked().let { "feedback=like" in it && "limit=200" in it && "offset=200" in it })
        assertEquals(201, liked.total)
        assertFalse(liked.whole)
        val playlist = """"id":"$id","name":"P","song_count":250,"duration_seconds":1,"created_at":"$time","updated_at":"$time","last_used_at":"$time","version":"v7""""
        answers("""{"playlist":{$playlist},"entries":[{"id":"e1","added_at":"$time","track":{"id":"a","title":"A"}},{"id":"e2","added_at":"$time","track":{"id":"a","title":"A"}}]}""")
        val personal = lists.page(session, Source(Source.PERSONAL_PLAYLIST, id), 200).value!!
        assertTrue(asked().let { it.startsWith("GET /api/personal-playlists/$id?") && "offset=200" in it })
        assertEquals(listOf("a", "a"), personal.songs.map { it.id })
        assertEquals(250 to "v7", personal.total to personal.mark)
    }

    @Test fun `a release, and where it is now`() = runBlocking {
        answers("""{"id":"$id","title":"R","is_compilation":false,"song_count":2,"duration_seconds":2,"songs":[{"id":"b","title":"B","disc_number":2,"track_number":1},{"id":"a","title":"A","disc_number":1,"track_number":1}]}""")
        assertEquals(listOf("a", "b"), lists.page(session, Source(Source.RELEASE, id), 0).value!!.songs.map { it.id })
        assertEquals("GET /api/releases/$id", asked())
        answers("""{"tracks":[{"id":"x","title":"A","release_id":"other"},{"id":"a","title":"A","release_id":"now"}],"total":2}""")
        assertEquals("now", lists.releaseOf(session, Song("a", "A")).value)
        assertTrue("q=A" in asked())
    }

    @Test fun `what is no answer`() = runBlocking {
        answers("no", 404, "text/plain")
        assertEquals(Answer.Refused(404), lists.queue(session, id).answer)
        answers("no", 503, "text/plain")
        assertEquals(Answer.Failed(503), lists.queue(session, id).answer)
        answers("no", 429, "text/plain", "Retry-After" to "7")
        assertEquals(Answer.Wait(7_000), lists.queue(session, id).answer)
        answers("<html>sign in</html>", type = "text/html")
        assertTrue(lists.stations(session).answer is Answer.None)
        answers("""{"stations":[{"id":"cut""")
        assertTrue(lists.stations(session).answer is Answer.None)
        repeat(5) { asked() }
        assertEquals("an id that is none", Answer.Refused(400), lists.queue(session, "sample:1").answer)
        assertEquals(5, server.requestCount)
    }

    @Test fun `an expired sign-in, and a session that is over, tell nothing`() = runBlocking {
        answers("no", 401, "text/plain")
        assertEquals(Answer.SignedOut, lists.stations(session).answer)
        assertNull("the next one is not even sent", lists.stations(session).value)
        assertEquals(1, server.requestCount)
    }
}
