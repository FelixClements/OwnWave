package io.github.felixclements.ownwave.data

import okhttp3.Headers.Companion.headersOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What each kind of answer means, for reports and for downloads (ADR 0014). */
class AnswersTest {
    private val now = 1_800_000_000_000 // Fri, 15 Jan 2027 08:00:00 GMT

    @Test fun `only an answer of OwnWave itself is done`() {
        assertEquals(Answer.Done, answerOf(204, headersOf(), now))
        assertEquals(Answer.Done, answerOf(200, headersOf("Content-Type", "application/json"), now))
        // The login page of a hotel, or an empty answer of something in between.
        assertEquals(Answer.None(reached = false), answerOf(200, headersOf("Content-Type", "text/html; charset=utf-8"), now))
        assertEquals(Answer.None(reached = false), answerOf(200, headersOf(), now))
        for (code in listOf(301, 302, 303, 307, 308)) assertEquals(Answer.None(reached = false), answerOf(code, headersOf("Location", "/login"), now))
    }

    @Test fun `a 4xx is final, apart from 401 and 429`() {
        for (code in listOf(400, 403, 404, 405, 408, 409, 410, 413, 421, 425)) assertEquals(Answer.Refused(code), answerOf(code, headersOf("Retry-After", "5"), now))
        assertEquals(Answer.SignedOut, answerOf(401, headersOf(), now))
        assertEquals(Answer.Wait(5_000), answerOf(429, headersOf("Retry-After", "5"), now))
        assertEquals(Answer.Wait(null), answerOf(429, headersOf(), now))
    }

    @Test fun `a 5xx is the server's problem, and a 503 can say for how long`() {
        for (code in listOf(500, 502, 503, 504)) assertEquals(Answer.Failed(code), answerOf(code, headersOf(), now))
        assertEquals(Answer.Wait(120_000), answerOf(503, headersOf("Retry-After", "120"), now))
        assertEquals(Answer.Wait(null), answerOf(503, headersOf("Retry-After", "soon"), now))
    }

    @Test fun `Retry-After is seconds or a date`() {
        assertEquals(0L, retryAfterMs(headersOf("Retry-After", "0"), now))
        assertEquals(60_000L, retryAfterMs(headersOf("Retry-After", " 60 "), now))
        assertEquals(90_000L, retryAfterMs(headersOf("Retry-After", "Fri, 15 Jan 2027 08:01:30 GMT"), now))
        // The phone's clock is two hours ahead: the server's own date tells.
        val both = headersOf("Date", "Fri, 15 Jan 2027 08:00:00 GMT", "Retry-After", "Fri, 15 Jan 2027 08:01:30 GMT")
        assertEquals(90_000L, retryAfterMs(both, now + 2 * 3_600_000))
        assertNull(retryAfterMs(headersOf(), now))
    }

    @Test fun `a file is one only with its ETag, its version and its length`() {
        val all = mapOf("ETag" to "\"e\"", DOWNLOAD_VERSION to "v", "Content-Length" to "10")
        fun headers(map: Map<String, String>) = map.entries.fold(okhttp3.Headers.Builder()) { b, (k, v) -> b.add(k, v) }.build()
        assertEquals(FileAnswer.Whole("\"e\"", 10, "v"), fileAnswerOf(200, headers(all)))
        val none = FileAnswer.Other(Answer.None(reached = false))
        // The page of a gate can be a 200 with an ETag and a length.
        for (left in all.keys) assertEquals(none, fileAnswerOf(200, headers(all - left)))
        assertEquals(none, fileAnswerOf(200, headers(all + ("Content-Length" to "0"))))
        assertEquals("nobody asked for a part", none, fileAnswerOf(206, headers(all + ("Content-Range" to "bytes 5-14/15"))))
    }

    @Test fun `a rest counts only when it is that of the part`() {
        val asked = Triple(5L, "\"e\"", 15L)
        fun rest(etag: String, range: String?) = headersOf("ETag", etag, DOWNLOAD_VERSION, "v", "Content-Length", "10", "Content-Range", range ?: "none")
        assertEquals(FileAnswer.Rest("v"), fileAnswerOf(206, rest("\"e\"", "bytes 5-14/15"), asked))
        assertEquals(FileAnswer.Another, fileAnswerOf(206, rest("\"f\"", "bytes 5-14/15"), asked))
        for (range in listOf(null, "bytes 4-14/15", "bytes 5-13/15", "bytes 5-14/16", "bytes 5-14/*")) assertEquals(FileAnswer.Another, fileAnswerOf(206, rest("\"e\"", range), asked))
        assertEquals("the whole file begins anew", FileAnswer.Whole("\"e\"", 10, "v"), fileAnswerOf(200, rest("\"e\"", null), asked))
    }

    @Test fun `every other answer to a download says what to do`() {
        val expected = mapOf(
            204 to FileAnswer.Gone, 412 to FileAnswer.Another, 416 to FileAnswer.Another, 404 to FileAnswer.TooOld, 405 to FileAnswer.TooOld, 500 to FileAnswer.Broken,
            302 to FileAnswer.Other(Answer.None(false)), 304 to FileAnswer.Other(Answer.None(false)), 400 to FileAnswer.Other(Answer.Refused(400)), 401 to FileAnswer.Other(Answer.SignedOut),
            403 to FileAnswer.Other(Answer.Refused(403)), 428 to FileAnswer.Other(Answer.Refused(428)), 429 to FileAnswer.Other(Answer.Wait(null)), 502 to FileAnswer.Other(Answer.Failed(502)), 503 to FileAnswer.Other(Answer.Failed(503)),
        )
        for ((code, answer) in expected) assertEquals("$code", answer, fileAnswerOf(code, headersOf(), now = now))
        assertEquals(FileAnswer.NotReady(2_000), fileAnswerOf(503, headersOf("Retry-After", "2"), now = now))
        assertEquals(FileAnswer.NotReady(null), fileAnswerOf(503, headersOf("Retry-After", "soon"), now = now))
        assertEquals(FileAnswer.Other(Answer.Wait(60_000)), fileAnswerOf(429, headersOf("Retry-After", "60"), now = now))
    }

    @Test fun `a senseless Retry-After says nothing`() {
        for (value in listOf("", "-5", "soon", "1e9", "99999999999999999999", "604800", "Fri, 15 Jan 2027 07:00:00 GMT", "Sat, 15 Jan 2028 08:00:00 GMT")) {
            assertNull(value, retryAfterMs(headersOf("Retry-After", value), now))
        }
        assertEquals("a day is the most", 86_400_000L, retryAfterMs(headersOf("Retry-After", "86400"), now))
    }

    @Test fun `pauses grow up to a bound, and differ between phones`() {
        val longest = Pauses(firstMs = 10_000, mostMs = 60_000) { 1.0 }
        assertEquals(listOf(10_000L, 20_000L, 40_000L, 60_000L, 60_000L), List(5) { longest.next() })
        longest.reset()
        assertEquals(10_000L, longest.next())
        val shortest = Pauses(firstMs = 10_000, mostMs = 60_000) { 0.0 }
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 30_000L, 30_000L), List(5) { shortest.next() })
        val many = Pauses(firstMs = 10_000, mostMs = 60_000)
        repeat(200) { assertTrue(many.next() in 5_000..60_000) }
    }
}
