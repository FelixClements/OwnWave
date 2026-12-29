package io.github.felixclements.ownwave.reach

import io.github.felixclements.ownwave.auth.SentBy
import io.github.felixclements.ownwave.auth.ServerUrl
import io.github.felixclements.ownwave.auth.SignedOutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import okhttp3.CacheControl
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

/**
 * Sends nothing to the server that [Reach] says cannot be asked, and tells it what came of the rest.
 * Such a request fails at once with [NotAsked]. Three things go out all the same: what the phone sends by
 * itself, that is what the user did and new downloads ([SentBy]: they have rules of their own for when),
 * signing in, and signing out. A cover that OkHttp has kept is shown from there.
 */
class ReachInterceptor(private val reach: Reach, private val server: () -> HttpUrl?) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val server = server()
        if (server == null || !ServerUrl.sameOrigin(server, request.url) || request.url.encodedPath in ALWAYS) return chain.proceed(request)
        val isWaitedFor = request.tag(SentBy::class.java) == null
        if (isWaitedFor) {
            blocking { reach.ready() }
            reach.current?.let { return kept(chain, it) }
        }
        val response = try {
            reach.waiting(isWaitedFor) { chain.call().cancel() }.use { chain.proceed(request) }
        } catch (e: IOException) {
            throw failed(chain, isWaitedFor, e)
        }
        when (response.isOfOwnWave()) {
            true -> reach.answered()
            false -> {
                reach.noAnswer(isWaitedFor)
                val why = if (isWaitedFor) blocking { reach.verdict() } else null
                if (why != null) {
                    response.close()
                    throw NotAsked(why)
                }
            }
            null -> Unit
        }
        return response
    }

    private fun failed(chain: Interceptor.Chain, isWaitedFor: Boolean, e: IOException): IOException {
        if (e is SignedOutException) return e
        if (isWaitedFor) reach.current?.let { return NotAsked(it) }
        // Whoever asked has gone.
        if (chain.call().isCanceled()) return e
        reach.noAnswer(isWaitedFor)
        return if (isWaitedFor) blocking { reach.verdict() }?.let(::NotAsked) ?: e else e
    }

    private fun kept(chain: Interceptor.Chain, why: Why): Response {
        val request = chain.request()
        if (request.method != "GET" || request.url.pathSegments.last() != "cover") throw NotAsked(why)
        val response = chain.proceed(request.newBuilder().cacheControl(CacheControl.FORCE_CACHE).build())
        if (response.isSuccessful) return response
        response.close()
        throw NotAsked(why)
    }

    /** On a thread of OkHttp, which may wait. */
    private fun <T> blocking(block: suspend () -> T): T = try {
        runBlocking { block() }
    } catch (_: InterruptedException) {
        throw InterruptedIOException()
    }

    private companion object {
        val ALWAYS = setOf("/api/auth/device", "/api/logout")
    }
}

/**
 * Whether the server gave this answer itself. A page or a redirect comes from the login of a Wi-Fi or of a
 * gate, and a 502, 503 or 504 from the proxy in front of a server that is not there. Null when that
 * cannot be told: the answer was kept, or the server is there and has a problem.
 */
private fun Response.isOfOwnWave(): Boolean? {
    val sent = networkResponse ?: return null
    return when (sent.code) {
        304 -> true
        in 200..299 -> header("Content-Type")?.startsWith("text/html") != true
        in 300..399 -> false
        in 400..499 -> true
        500, 501 -> null
        503 -> header("Retry-After") != null
        else -> false
    }
}

/** A connection does not outlive its [network]: nobody says so, and a request on it would wait for an answer until it gives up. */
suspend fun ConnectionPool.keepTo(network: Flow<Long?>) = network.drop(1).collect { evictAll() }

/** Small, and everybody may ask it: no token goes with it. */
const val PROBE_PATH = "/api/setup/status"

/**
 * Asks [server] something small, on a connection of its own: one that is stuck says nothing about the next.
 * A server that cannot answer even this is as good as away. With nobody signed in there is nothing to find out.
 */
class Probe(private val server: () -> HttpUrl?) : suspend () -> Boolean {
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(Reach.PROBE_MS, TimeUnit.MILLISECONDS)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .build()

    override suspend fun invoke(): Boolean {
        val url = server()?.resolve(PROBE_PATH) ?: return true
        return try {
            runInterruptible(Dispatchers.IO) { client.newCall(Request.Builder().url(url).build()).execute().use { it.isOfOwnWave() == true } }
        } catch (_: IOException) {
            false
        }
    }
}
