package io.github.felixclements.ownwave.outbox

import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.outbox.Report.What.BAN
import io.github.felixclements.ownwave.outbox.Report.What.HIDE
import io.github.felixclements.ownwave.outbox.Report.What.LIKE
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class ChosenAnswersTest {
    private val server = MockWebServer()
    private var signedIn: Session? = null
    private var chosen = Choices()
    private var whileAnswering: () -> Unit = {}
    private var answer = ""
    private var type = "application/json"
    private val answers = ChosenAnswers({ signedIn }) { chosen }
    private val client = OkHttpClient.Builder().addInterceptor(answers).build()

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                whileAnswering()
                return MockResponse.Builder().code(200).body(answer).addHeader("Content-Type", type).build()
            }
        }
        server.start()
        signedIn = session("anna", server = server.url("/").toString())
    }

    @After fun tearDown() = server.close()

    private fun choose(vararg switches: Report.Switch) {
        val owner = signedIn!!.owner
        chosen = Choices.of(switches.mapIndexed { i, it -> Entry("$i", owner, 0, it) }, owner)
    }

    private fun get(path: String, says: String): String {
        answer = says
        return client.newCall(Request.Builder().url(server.url(path)).build()).execute().use { it.body.string() }
    }

    private fun like(id: String, on: Boolean = true) = Report.Switch(LIKE, id, on)
    private fun ban(id: String, on: Boolean = true) = Report.Switch(BAN, id, on)
    private fun hide(id: String, on: Boolean = true, station: String = "s") = Report.Switch(HIDE, id, on, station)

    @Test fun `a song says what the user chose, wherever it is in the answer`() {
        choose(like("a"), like("b", on = false), ban("c"))
        assertEquals(
            """{"tracks":[{"id":"a","liked":true},{"id":"b","liked":false},{"id":"c","liked":false,"banned":true},{"id":"d","liked":false}],"total":4}""",
            get("/api/artists/x", """{"tracks":[{"id":"a","liked":false},{"id":"b","liked":true},{"id":"c","liked":false,"banned":false},{"id":"d","liked":false}],"total":4}"""),
        )
        // A list item has an id of its own.
        assertEquals("""{"item":{"id":"b","track_id":"a","liked":true}}""", get("/api/playlists/x", """{"item":{"id":"b","track_id":"a","liked":false}}"""))
        assertEquals("""[{"id":"a","liked":true}]""", get("/api/x", """[{"id":"a"}]"""))
    }

    @Test fun `a banned or hidden song is not in the queue of the station`() {
        choose(ban("a"), hide("b"), hide("c", station = "other"), hide("d", on = false))
        val songs = """{"id":"a"},{"id":"b"},{"id":"c"},{"id":"d"}"""
        assertEquals("""{"queue":[{"id":"c"},{"id":"d"}]}""", get("/api/stations/s/queue", """{"queue":[$songs]}"""))
        assertEquals("""{"songs":[{"id":"b"},{"id":"c"},{"id":"d"}]}""", get("/api/similar-songs", """{"songs":[$songs]}"""))
    }

    @Test fun `what is taken back is not in the lists of liked, banned and hidden songs`() {
        choose(like("a", on = false), ban("b", on = false), hide("c", on = false))
        val songs = """{"tracks":[{"id":"a","liked":true},{"id":"b"},{"id":"c"}]}"""
        fun ids(path: String) = Regex("\"id\":\"(.)\"").findAll(get(path, songs)).map { it.groupValues[1] }.toList()
        assertEquals(listOf("b", "c"), ids("/api/feedback?feedback=like&limit=50"))
        assertEquals(listOf("a", "c"), ids("/api/feedback?feedback=ban"))
        assertEquals(listOf("a", "b"), ids("/api/stations/s/hidden-tracks"))
        assertEquals(listOf("a", "b", "c"), ids("/api/stations/other/hidden-tracks"))
    }

    @Test fun `an answer that was made before the like arrived does not undo it`() {
        choose(like("a"))
        // The outbox is done with it while this answer is under way.
        whileAnswering = { chosen = Choices() }
        assertEquals("""{"id":"a","liked":true}""", get("/api/x", """{"id":"a","liked":false}"""))
        // And changed again meanwhile: the last one counts.
        choose(like("a"))
        whileAnswering = { choose(like("a", on = false)) }
        assertEquals("""{"id":"a","liked":false}""", get("/api/x", """{"id":"a","liked":true}"""))
    }

    @Test fun `a like that was made and sent while the server answered counts too`() {
        val old = """{"id":"a","liked":false}"""
        whileAnswering = { answers.answered(Answered(signedIn!!.owner, like("a"), accepted = true)) }
        assertEquals("""{"id":"a","liked":true}""", get("/api/x", old))
        // Of somebody else.
        whileAnswering = { answers.answered(Answered(ben.owner, like("a"), accepted = true)) }
        assertEquals(old, get("/api/x", old))
        // Refused meanwhile: it shows the truth again.
        choose(like("a"))
        whileAnswering = {
            chosen = Choices()
            answers.answered(Answered(signedIn!!.owner, like("a"), accepted = false))
        }
        assertEquals(old, get("/api/x", """{"id":"a","liked":true}"""))
        // The next request asks the server alone.
        whileAnswering = {}
        assertEquals(old, get("/api/x", old))
    }

    @Test fun `everything else is left alone`() {
        val odd = """{ "id" : "a", "n": 1.50, "liked": false }"""
        assertEquals(odd, get("/api/x", odd))
        choose(like("a"))
        assertEquals("not json", get("/api/x", "not json"))
        type = "audio/mpeg"
        assertEquals(odd, get("/api/tracks/a/stream", odd))
        type = "application/json"
        signedIn = null
        assertEquals(odd, get("/api/x", odd))
        // Another server than that of the user.
        signedIn = anna
        assertEquals(odd, get("/api/x", odd))
    }

    @Test fun `numbers and texts come through as they were`() {
        choose(like("a"))
        assertEquals("""{"id":"a","liked":true,"n":1.50,"big":12345678901234567890,"t":"é\"","no":null}""", get("/api/x", """{"id":"a","liked":false,"n":1.50,"big":12345678901234567890,"t":"é\"","no":null}"""))
    }
}
