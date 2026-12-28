package io.github.felixclements.ownwave.data

import okhttp3.Headers
import java.time.DateTimeException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.random.Random

/**
 * What an answer means for asking again (ADR 0014): the same for what the phone reports and what it
 * downloads. Bursts of 4xx answers get its address banned by the edge proxy.
 */
sealed interface Answer {
    data object Done : Answer

    /** Any 4xx but 401 and 429. The same request is never sent again. */
    data class Refused(val code: Int) : Answer

    /** 401: the session is over (see `AuthInterceptor`), and nothing more goes out with its token. */
    data object SignedOut : Answer

    /** 429, or a 503 that says when: nothing is sent to this server for [ms]. Null when it did not say, or something senseless. */
    data class Wait(val ms: Long?) : Answer

    /** Any other 5xx: again, after a pause that grows. */
    data class Failed(val code: Int) : Answer

    /** No answer, or one that is not of OwnWave: again, after a pause that grows. [reached] tells whether the server may have handled the request. */
    data class None(val reached: Boolean) : Answer
}

/**
 * OwnWave answers a report with a 204, and everything else that is no file with JSON. A 200 with a page
 * is the login of a Wi-Fi, or of a gate in front of the server, and so is a redirect.
 */
fun answerOf(code: Int, headers: Headers, now: Long = System.currentTimeMillis()): Answer = when {
    code == 204 || (code in 200..299 && headers["Content-Type"]?.startsWith("application/json") == true) -> Answer.Done
    code < 400 -> Answer.None(reached = false)
    code == 401 -> Answer.SignedOut
    code == 429 || (code == 503 && headers["Retry-After"] != null) -> Answer.Wait(retryAfterMs(headers, now))
    code < 500 -> Answer.Refused(code)
    else -> Answer.Failed(code)
}

/** The longest wait that a server can ask for. */
const val MOST_RETRY_AFTER_MS = 24 * 3_600_000L

/**
 * `Retry-After`, in seconds or as a date. A date is compared with that of the server, because the clock
 * of the phone can be wrong. Null without one, and for a value that would hold the phone for more than a day.
 */
fun retryAfterMs(headers: Headers, now: Long = System.currentTimeMillis()): Long? {
    val text = headers["Retry-After"]?.trim() ?: return null
    val seconds = text.toLongOrNull()
    val ms = if (seconds != null) {
        seconds.takeIf { it in 0..MOST_RETRY_AFTER_MS / 1000 }?.times(1000)
    } else {
        httpDate(text)?.minus(headers["Date"]?.let(::httpDate) ?: now)
    }
    return ms?.takeIf { it in 0..MOST_RETRY_AFTER_MS }
}

private fun httpDate(text: String): Long? = try {
    ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
} catch (_: DateTimeException) {
    null
}

/** Pauses that double from [firstMs] to [mostMs]. Each is cut by up to half at [random], so that phones do not all come back at once. */
class Pauses(
    private val firstMs: Long = 10_000,
    private val mostMs: Long = 3_600_000,
    private val random: () -> Double = Random::nextDouble,
) {
    private var full = firstMs

    fun next(): Long {
        val half = full / 2
        full = (full * 2).coerceAtMost(mostMs)
        return half + (half * random()).toLong()
    }

    fun reset() {
        full = firstMs
    }
}

/** What the answer to a download means (`openapi.yaml`, `/api/tracks/{id}/download`). Only [Whole] and [Rest] have a file. */
sealed interface FileAnswer {
    /** The file from its start: also when the rest of another one was asked for. */
    data class Whole(val etag: String, val size: Long, val version: String) : FileAnswer

    /** The rest of the file that the phone has a part of. */
    data class Rest(val version: String) : FileAnswer

    /** 204: the song is no longer in the library. */
    data object Gone : FileAnswer

    /** 412 or 416: the part is of another file by now. */
    data object Another : FileAnswer

    /** 503 with `Retry-After`: this song again after [ms], and others meanwhile. */
    data class NotReady(val ms: Long?) : FileAnswer

    /** 500: this song cannot be converted now. */
    data object Broken : FileAnswer

    /** 404: the server is older than downloads. */
    data object TooOld : FileAnswer

    /** Everything else is as for a report. */
    data class Other(val answer: Answer) : FileAnswer
}

const val DOWNLOAD_VERSION = "X-Download-Version"

/**
 * [asked] is the start and the `ETag` of the rest that was asked for, and the size of the whole file. A
 * file has an `ETag`, a version and a length: a page of a gate has not all three.
 */
fun fileAnswerOf(code: Int, headers: Headers, asked: Triple<Long, String, Long>? = null, now: Long = System.currentTimeMillis()): FileAnswer {
    val etag = headers["ETag"]
    val version = headers[DOWNLOAD_VERSION]
    val length = headers["Content-Length"]?.toLongOrNull()
    return when {
        code == 200 || code == 206 -> when {
            etag == null || version == null || length == null || length <= 0 -> FileAnswer.Other(Answer.None(reached = false))
            code == 200 -> FileAnswer.Whole(etag, length, version)
            asked == null -> FileAnswer.Other(Answer.None(reached = false))
            etag != asked.second || headers["Content-Range"] != "bytes ${asked.first}-${asked.third - 1}/${asked.third}" -> FileAnswer.Another
            else -> FileAnswer.Rest(version)
        }
        code == 204 -> FileAnswer.Gone
        code == 412 || code == 416 -> FileAnswer.Another
        code == 404 || code == 405 -> FileAnswer.TooOld
        code == 500 -> FileAnswer.Broken
        code == 503 && headers["Retry-After"] != null -> FileAnswer.NotReady(retryAfterMs(headers, now))
        else -> FileAnswer.Other(answerOf(code, headers, now))
    }
}
