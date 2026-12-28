package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.auth.SentBy
import io.github.felixclements.ownwave.auth.ServerUrl
import io.github.felixclements.ownwave.auth.Session
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.io.IOException

/**
 * Gives the cover that is saved with a downloaded song when the server cannot be reached: for the pages,
 * the notification and a car, which all ask for covers here.
 */
class SavedCovers(private val session: () -> Session?, private val coverOf: (String) -> File?) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        return try {
            chain.proceed(request)
        } catch (e: IOException) {
            val path = request.url.pathSegments
            val isCover = path.size == 4 && path[0] == "api" && path[1] in KINDS && path[3] == "cover"
            val server = session()?.server
            if (!isCover || chain.call().isCanceled() || request.tag(SentBy::class.java) != null || server == null || !ServerUrl.sameOrigin(server, request.url)) throw e
            val image = coverOf(path[2])?.takeIf { it.exists() }?.readBytes() ?: throw e
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Saved")
                .body(image.toResponseBody("image/jpeg".toMediaType())).build()
        }
    }

    private companion object {
        val KINDS = setOf("tracks", "releases")
    }
}
