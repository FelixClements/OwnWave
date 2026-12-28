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
