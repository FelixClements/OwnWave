package io.github.felixclements.ownwave.outbox

import io.github.felixclements.ownwave.auth.SentBy
import io.github.felixclements.ownwave.auth.ServerUrl
import io.github.felixclements.ownwave.auth.Session
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * Puts what the user chose, and the server does not know yet, into every answer that comes in: also one
 * that OkHttp has kept. So the pages, the player and Android Auto need not know that something waits.
 *
 * - A song says that it is liked or banned as the user left it.
 * - The queue of a station and similar songs come without songs that were banned or taken off the station,
 *   and the lists of liked, banned and hidden songs without those that no longer are.
 */
class ChosenAnswers(private val session: () -> Session?, private val choices: (Session) -> Choices) : Interceptor {
    /** A request that is under way, and what the outbox was done with since. */
    private class Asked(val owner: Owner) {
        var answered = Choices()
    }

    private val asked = HashSet<Asked>()

    /** An answer that the server made before this must not undo it. */
    fun answered(answer: Answered) {
        val switch = answer.report as? Report.Switch ?: return
        synchronized(asked) {
            asked.forEach { if (it.owner == answer.owner) it.answered = it.answered.with(switch.topic, switch.on == answer.accepted) }
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val user = session()?.takeIf { ServerUrl.sameOrigin(it.server, request.url) }
        if (user == null || request.tag(SentBy::class.java) != null) return chain.proceed(request)
        val ask = Asked(user.owner)
        synchronized(asked) { asked += ask }
        try {
            return chosen(user, ask, choices(user), chain.proceed(request))
        } finally {
            synchronized(asked) { asked -= ask }
        }
    }

    private fun chosen(user: Session, ask: Asked, before: Choices, response: Response): Response {
        val type = response.body.contentType()
        if (!response.isSuccessful || response.code == 204 || type?.subtype != "json") return response
        val now = choices(user)
        val chosen = before + synchronized(asked) { ask.answered } + now
        if (chosen.isEmpty) return response
        val text = response.body.string()
        val changed = try {
            apply(chosen, response.request.url, Json.parseToJsonElement(text)).toString()
        } catch (_: SerializationException) {
            text
        }
        return response.newBuilder().body(changed.toResponseBody(type)).build()
    }

    private fun apply(chosen: Choices, url: HttpUrl, answer: JsonElement): JsonElement {
        val path = url.pathSegments.drop(1) // "api"
        val station = path.getOrNull(1).orEmpty()
        val leaves: (String) -> Boolean = when {
            path.firstOrNull() == "similar-songs" -> { id -> chosen.banned(id) == true }
            path.firstOrNull() == "stations" && path.lastOrNull() == "queue" -> { id -> chosen.banned(id) == true || chosen.hidden(station, id) == true }
            path.firstOrNull() == "stations" && path.lastOrNull() == "hidden-tracks" -> { id -> chosen.hidden(station, id) == false }
            path == listOf("feedback") && url.queryParameter("feedback") == "like" -> { id -> chosen.liked(id) == false }
            path == listOf("feedback") -> { id -> chosen.banned(id) == false }
            else -> { _ -> false }
        }
        val left = (answer as? JsonObject)?.mapValues { (_, rows) ->
            if (rows is JsonArray) JsonArray(rows.filterNot { row -> songId(row)?.let(leaves) == true }) else rows
        }
        return songs(chosen, left?.let(::JsonObject) ?: answer)
    }

    /** Every song has its id next to what the user thinks of it. No other thing has the id of a song. */
    private fun songs(chosen: Choices, json: JsonElement): JsonElement = when (json) {
        is JsonArray -> JsonArray(json.map { songs(chosen, it) })
        is JsonObject -> {
            val id = songId(json)
            val says = mapOf("liked" to id?.let(chosen::liked), "banned" to id?.let(chosen::banned))
            JsonObject(json.mapValues { (_, value) -> songs(chosen, value) } + says.mapNotNull { (name, on) -> on?.let { name to JsonPrimitive(it) } })
        }
        else -> json
    }

    private fun songId(json: JsonElement): String? =
        (json as? JsonObject)?.let { ((it["track_id"] ?: it["id"]) as? JsonPrimitive)?.contentOrNull }
}
