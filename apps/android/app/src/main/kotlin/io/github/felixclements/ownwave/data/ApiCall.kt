package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.infrastructure.Serializer
import io.github.felixclements.ownwave.reach.NotAsked
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import retrofit2.Response
import java.io.IOException

/** A failed call, with the server's own message when it sent one (`{"error": "..."}` or plain text). */
class ApiException(message: String, val code: Int? = null, cause: Throwable? = null) : IOException(message, cause)

/**
 * Runs one request and turns it into a [Result]. A 2xx without a body (204) succeeds with null.
 * Nothing retries: bursts of 4xx responses get the phone's IP banned by CrowdSec.
 */
suspend fun <T> apiCall(request: suspend () -> Response<T>): Result<T?> = try {
    val response = request()
    if (response.isSuccessful) {
        Result.success(response.body())
    } else {
        Result.failure(ApiException(errorMessage(response), response.code()))
    }
} catch (e: IOException) {
    Result.failure(e.toTell())
} catch (e: SerializationException) {
    Result.failure(ApiException("The server sent something unexpected."))
} catch (e: IllegalArgumentException) {
    // A malformed id (not a UUID): never sent.
    Result.failure(ApiException(e.message ?: "Invalid request."))
}

/** Like [apiCall], but a missing body is an error. */
suspend fun <T : Any> apiBody(request: suspend () -> Response<T>): Result<T> =
    apiCall(request).mapCatching { it ?: throw ApiException("The server sent an empty answer.") }

/** What Java says is for nobody who listens to music, and has the address of the server in it. */
internal fun IOException.toTell(): ApiException = when (this) {
    is ApiException -> this
    is NotAsked -> ApiException(why.text, cause = this)
    else -> ApiException("The server did not answer. Try again.")
}

/** Why no answer came, for the end of a sentence. */
internal fun Throwable.whyNoAnswer(): String =
    (cause as? NotAsked)?.why?.text?.removeSuffix(".")?.replaceFirstChar { it.lowercase() } ?: "the server cannot be reached"

private fun errorMessage(response: Response<*>): String {
    val body = response.errorBody()
    val text = runCatching { body?.string() }.getOrNull().orEmpty()
    val fromJson = runCatching {
        (Serializer.kotlinxSerializationJson.parseToJsonElement(text) as? JsonObject)
            ?.get("error")
            ?.let { (it as? JsonPrimitive)?.content }
    }.getOrNull()
    // What the server refuses, it explains in plain text. Something in front of it sends a page.
    val plain = text.trim().takeIf { body?.contentType()?.subtype == "plain" && response.code() in EXPLAINED }
    return (fromJson ?: plain)?.takeIf { it.isNotBlank() } ?: when (response.code()) {
        401 -> "Signed out. Sign in again."
        403 -> "You are not allowed to do that."
        404 -> "Not found."
        429 -> "Too many requests. Wait a minute and try again."
        in 500..599 -> "The server had a problem (HTTP ${response.code()})."
        else -> "HTTP ${response.code()}"
    }
}

private val EXPLAINED = setOf(400, 409, 503)
