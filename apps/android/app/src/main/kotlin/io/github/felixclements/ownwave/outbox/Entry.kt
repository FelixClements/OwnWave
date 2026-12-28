package io.github.felixclements.ownwave.outbox

import io.github.felixclements.ownwave.api.infrastructure.Serializer
import io.github.felixclements.ownwave.api.models.Listen
import io.github.felixclements.ownwave.auth.Session
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Whose an [Entry] is: a user on a server, by the address they signed in at. */
data class Owner(val server: String, val userId: String)

val Session.owner get() = Owner(server.toString(), userId)

/** Something the user did that the server is told. */
sealed interface Report {
    enum class What { LIKE, BAN, HIDE }

    /** Something that is on or off for a song: a like, a ban, or "Not in this station" for [stationId]. Only the last one counts. */
    data class Switch(val what: What, val trackId: String, val on: Boolean, val stationId: String? = null) : Report {
        /** Two with the same one are about the same thing. */
        val topic get() = Topic(what, trackId, stationId)
    }

    data class Topic(val what: What, val trackId: String, val stationId: String?)

    /** A song counted as played. */
    data class Play(val trackId: String, val stationId: String?) : Report

    data class Heard(val listen: Listen) : Report
}

/** One [report] in the [Outbox]. */
data class Entry(
    /** The server knows a play and a listen by it, so one that is sent twice counts once. */
    val id: String,
    val owner: Owner,
    /** When it was done, by the clock of the phone. */
    val at: Long,
    val report: Report,
    /** A play that may have reached a server which is not known to understand its [id]. */
    val tried: Boolean = false,
    /** Since when the server fails on it. */
    val failing: Long? = null,
)

/** Entries as text, a line for each. What cannot be read, such as a kind of a later app, is null. */
object EntryJson {
    fun encode(entry: Entry): String = buildJsonObject {
        put("id", entry.id)
        put("server", entry.owner.server)
        put("user", entry.owner.userId)
        put("at", entry.at)
        when (val report = entry.report) {
            is Report.Switch -> {
                put("kind", report.what.name)
                put("track", report.trackId)
                put("station", report.stationId)
                put("on", report.on)
            }
            is Report.Play -> {
                put("kind", PLAY)
                put("track", report.trackId)
                put("station", report.stationId)
            }
            is Report.Heard -> {
                put("kind", LISTEN)
                put("listen", Serializer.kotlinxSerializationJson.encodeToJsonElement(Listen.serializer(), report.listen))
            }
        }
        if (entry.tried) put("tried", true)
        if (entry.failing != null) put("failing", entry.failing)
    }.toString()

    fun decode(json: JsonObject): Entry? {
        val report = when (val kind = json.text("kind")) {
            PLAY -> Report.Play(json.text("track") ?: return null, json.text("station"))
            LISTEN -> Report.Heard(listen(json["listen"]) ?: return null)
            else -> Report.Switch(
                Report.What.entries.find { it.name == kind } ?: return null,
                json.text("track") ?: return null,
                json.value("on")?.booleanOrNull ?: return null,
                json.text("station"),
            )
        }
        return Entry(
            id = json.text("id") ?: return null,
            owner = Owner(json.text("server") ?: return null, json.text("user") ?: return null),
            at = json.value("at")?.longOrNull ?: return null,
            report = report,
            tried = json.value("tried")?.booleanOrNull ?: false,
            failing = json.value("failing")?.longOrNull,
        )
    }

    private fun listen(json: JsonElement?): Listen? = try {
        json?.let { Serializer.kotlinxSerializationJson.decodeFromJsonElement(Listen.serializer(), it) }
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: java.time.DateTimeException) {
        null
    }

    private fun JsonObject.value(name: String) = get(name) as? JsonPrimitive
    private fun JsonObject.text(name: String) = value(name)?.contentOrNull

    private const val PLAY = "PLAY"
    private const val LISTEN = "LISTEN"
}
