package io.github.felixclements.ownwave.auth

import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException

/** A request of a session that is no longer there. It was not sent. */
class SignedOutException : IOException("Signed out")

/**
 * Adds `Authorization: Bearer` to requests for the signed-in server only, never to other hosts.
 * A 401 from that server means the token was revoked or expired: [onUnauthorized] ends the session, so no
 * further requests go out with a dead token (bursts of 4xx get IPs banned by CrowdSec). While it
 * [isExpired], every request gets that same answer here.
 * A request that belongs to one session ([SentBy]) never goes out with the token of another.
 */
class AuthInterceptor(
    private val session: () -> Session?,
    private val isExpired: () -> Boolean = { false },
    private val onUnauthorized: (Session) -> Unit,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val current = session()
        request.tag(SentBy::class.java)?.let { if (it.session != current) throw SignedOutException() }
        // To sign in again, no token is sent, and a 401 says that the password is wrong.
        if (current == null || !ServerUrl.sameOrigin(current.server, request.url) || request.url.encodedPath == SIGN_IN) {
            return chain.proceed(request)
        }
        // What OkHttp has kept can still be shown.
        if (isExpired() && !request.cacheControl.onlyIfCached) {
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401).message("Signed out").body("".toResponseBody()).build()
        }
        val response = chain.proceed(
            request.newBuilder().header("Authorization", "Bearer ${current.token}").build(),
        )
        if (response.code == 401) onUnauthorized(current)
        return response
    }

    private companion object {
        const val SIGN_IN = "/api/auth/device"
    }
}
