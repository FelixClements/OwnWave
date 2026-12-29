package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.data.ApiException
import io.github.felixclements.ownwave.downloads.Chosen
import io.github.felixclements.ownwave.downloads.over
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException

/**
 * The songs of a station for the player: from the server, and from the downloads when it gives no answer
 * (ADR 0014, D11). A station that is not downloaded waits for the server as long as a request can take.
 */
class StationSongs(
    private val canAsk: () -> Boolean,
    private val ask: suspend (String) -> Result<List<Song>>,
    /** Those that are here, in the order for playing without the server. Null for a station that is not downloaded. */
    private val downloaded: suspend (String) -> List<Song>?,
    private val chosen: suspend () -> Chosen,
    /** Whether the user waits for it: nothing else is left to play. */
    private val isUrgent: () -> Boolean,
    /** Ends when it turns out that the server cannot be asked. */
    private val untilAway: suspend () -> Unit = { awaitCancellation() },
) {
    suspend fun of(id: String): Result<List<Song>> {
        if (downloaded(id).isNullOrEmpty()) return asked(id)
        val answer = if (canAsk()) withTimeoutOrNull(if (isUrgent()) PATIENCE_MS else REFILL_MS) { askedUntilAway(id) } else null
        if (answer != null && !answer.isNone()) return answer
        return downloaded(id)?.let { Result.success(it) } ?: answer ?: asked(id)
    }

    private suspend fun askedUntilAway(id: String): Result<List<Song>>? = coroutineScope {
        val answer = async { asked(id) }
        val away = async { untilAway() }
        select {
            answer.onAwait { it }
            away.onAwait { null }
        }.also {
            answer.cancel()
            away.cancel()
        }
    }

    private suspend fun asked(id: String) = ask(id).map { chosen().over(it, id) }

    /** An error of OwnWave itself (a 4xx) is an answer. A server that is away, or a login page in front of it, is none. */
    private fun Result<*>.isNone(): Boolean = when (val e = exceptionOrNull()) {
        is ApiException -> e.code == null || e.code !in 400..499
        is IOException, is SerializationException -> true
        else -> false
    }

    private companion object {
        /** A slow server mostly answers in this time, and nobody waits much longer for a song. */
        const val PATIENCE_MS = 4_000L

        /** Three songs are left when more are asked for. */
        const val REFILL_MS = 15_000L
    }
}
