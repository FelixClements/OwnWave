package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.api.apis.PlaybackApi.FeedbackListFeedback
import io.github.felixclements.ownwave.api.models.CheckDownloadsRequest
import io.github.felixclements.ownwave.api.models.CheckDownloadsRequestTracksInner
import io.github.felixclements.ownwave.api.models.CheckedDownload
import io.github.felixclements.ownwave.auth.SentBy
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.data.ApiFactory
import io.github.felixclements.ownwave.data.FileAnswer
import io.github.felixclements.ownwave.data.MAX_PAGE
import io.github.felixclements.ownwave.data.answerOf
import io.github.felixclements.ownwave.data.fileAnswerOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import retrofit2.Response as ApiResponse
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The rest of a file is asked for from here on. */
data class From(val at: Long, val part: Part)

/** What the server says about downloads: [value] only when it is [Answer.Done]. */
class Said<T>(val answer: Answer, val value: T? = null)

/** The requests of the downloads, for the server of a session and no other. None of them is repeated here. */
interface DownloadServer {
    /** An answer, with the bytes when it has a file. It is closed by who asked. */
    interface Incoming : Closeable {
        val answer: FileAnswer

        /** Into [buffer], and how many; -1 at the end. An IOException is a connection that broke. */
        suspend fun read(buffer: ByteArray): Int
    }

    suspend fun open(session: Session, trackId: String, quality: String, from: From?): Incoming

    /** At most [MOST_CHECKED]. Their versions; none for one that is not here yet. A server from before downloads refuses it. */
    suspend fun check(session: Session, tracks: List<Pair<String, String?>>): Said<List<CheckedDownload>>

    /** All songs that the user has banned. */
    suspend fun bans(session: Session): Said<Set<String>>

    /** The image, or nothing in it when there is none. */
    suspend fun cover(session: Session, trackId: String): Said<ByteArray>

    companion object {
        const val MOST_CHECKED = 500
    }
}

class DownloadRequests(client: OkHttpClient, private val apis: ApiFactory, private val io: CoroutineDispatcher = Dispatchers.IO) : DownloadServer {
    private val client = client.newBuilder()
        // They are kept elsewhere, and would push everything else out of the cache.
        .cache(null)
        // The server is silent for up to 5 seconds while it makes a file.
        .readTimeout(30, TimeUnit.SECONDS)
        // Else OkHttp repeats a request after a 408 by itself.
        .retryOnConnectionFailure(false)
        // So a dead connection is an error too. Those of the pages are often dead: Android closes them when the
        // app leaves the screen.
        .connectionPool(ConnectionPool(2, 10, TimeUnit.SECONDS))
        .build()

    /** After an error the next request gets a new connection. */
    private fun noAnswer() = Answer.None(reached = false).also { client.connectionPool.evictAll() }

    override suspend fun open(session: Session, trackId: String, quality: String, from: From?): DownloadServer.Incoming {
        val url = url(session, trackId, "download")?.newBuilder()?.addQueryParameter("quality", quality)?.build()
            ?: return Nothing(FileAnswer.Other(Answer.Refused(400)))
        val request = Request.Builder().url(url).tag(SentBy::class.java, SentBy(session))
            // Else OkHttp asks for it compressed, and hides how long it is.
            .header("Accept-Encoding", "identity")
        if (from != null) request.header("Range", "bytes=${from.at}-").header("If-Match", from.part.etag)
        val call = client.newCall(request.build())
        val response = try {
            call.running { execute() }
        } catch (_: IOException) {
            return Nothing(FileAnswer.Other(noAnswer()))
        }
        val asked = from?.let { Triple(it.at, it.part.etag, it.part.size) }
        return Answered(call, response, fileAnswerOf(response.code, response.headers, asked))
    }

    private class Nothing(override val answer: FileAnswer) : DownloadServer.Incoming {
        override suspend fun read(buffer: ByteArray) = -1
        override fun close() = Unit
    }

    private inner class Answered(private val call: Call, private val response: Response, override val answer: FileAnswer) : DownloadServer.Incoming {
        /** OkHttp gives a few kilobytes each time. The disk and the threads get more at once. */
        override suspend fun read(buffer: ByteArray) = call.running {
            var has = 0
            while (has < buffer.size) {
                val more = response.body.source().read(buffer, has, buffer.size - has)
                if (more < 0) break
                has += more
            }
            if (has == 0) -1 else has
        }

        /** What was not read is not waited for. */
        override fun close() {
            call.cancel()
            response.close()
        }
    }

    /** On a thread that may wait. The connection is closed when nobody wants the answer any more. */
    private suspend fun <T> Call.running(block: Call.() -> T): T = suspendCancellableCoroutine { waiting ->
        waiting.invokeOnCancellation { cancel() }
        io.asExecutor().execute {
            val result = runCatching { block() }
            result.onSuccess { value -> waiting.resume(value) { _, late, _ -> (late as? Closeable)?.close() } }
            result.onFailure(waiting::resumeWithException)
        }
    }

    override suspend fun check(session: Session, tracks: List<Pair<String, String?>>) =
        ask({ apis.ofSession(session).playback.checkDownloads(CheckDownloadsRequest(tracks.map { (id, version) -> CheckDownloadsRequestTracksInner(id, version) })) }) { it.tracks }

    override suspend fun bans(session: Session): Said<Set<String>> {
        val all = HashSet<String>()
        var offset = 0
        while (true) {
            val page = ask({ apis.ofSession(session).playback.listFeedback(FeedbackListFeedback.BAN, MAX_PAGE, offset) }) { it }
            val (tracks, total) = page.value ?: return Said(page.answer)
            tracks.mapTo(all) { it.id }
            offset += tracks.size
            if (tracks.isEmpty() || offset >= (total ?: 0)) return Said(Answer.Done, all)
        }
    }

    override suspend fun cover(session: Session, trackId: String): Said<ByteArray> {
        val url = url(session, trackId, "cover") ?: return Said(Answer.Refused(400))
        val call = client.newCall(Request.Builder().url(url).tag(SentBy::class.java, SentBy(session)).build())
        return try {
            call.running {
                execute().use { response ->
                    when {
                        response.code == 204 -> Said(Answer.Done, ByteArray(0))
                        response.code == 200 && response.body.contentType()?.type == "image" -> Said(Answer.Done, response.body.bytes())
                        else -> Said(answerOf(response.code, response.headers))
                    }
                }
            }
        } catch (_: IOException) {
            Said(noAnswer())
        }
    }

    /** Null for an id that the server would refuse. */
    private fun url(session: Session, trackId: String, what: String): HttpUrl? = try {
        session.server.newBuilder().addPathSegments("api/tracks").addPathSegment(UUID.fromString(trackId).toString()).addPathSegment(what).build()
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** One request, and what its answer means. */
internal suspend fun <T : Any, R> ask(request: suspend () -> ApiResponse<T>, value: (T) -> R): Said<R> = try {
    val response = request()
    val body = response.body()
    when (val answer = answerOf(response.code(), response.headers())) {
        Answer.Done -> if (body == null) Said(Answer.None(reached = false)) else Said(answer, value(body))
        else -> Said(answer)
    }
} catch (_: IOException) {
    Said(Answer.None(reached = false))
} catch (_: SerializationException) {
    // A page, or something else that is not of OwnWave.
    Said(Answer.None(reached = false))
} catch (_: IllegalArgumentException) {
    // Not a UUID: never sent, as the server would refuse it.
    Said(Answer.Refused(400))
}
