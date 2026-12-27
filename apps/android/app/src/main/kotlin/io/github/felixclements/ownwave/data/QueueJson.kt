package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.infrastructure.Serializer
import io.github.felixclements.ownwave.playback.Queued
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Queued songs as text: to save them, and to send one from a page to the player. Anything that cannot
 * be read, such as a source of a later app, is left out.
 */
object QueueJson {
    fun encode(queued: List<Queued>): String = JsonArray(queued.map(::song)).toString()
    fun encode(queued: Queued): String = song(queued).toString()
    fun encode(source: Source): String = source(source).toString()

    fun decodeList(text: String?): List<Queued> = (parse(text) as? JsonArray)?.mapNotNull { song(it) }.orEmpty()
    fun decode(text: String?): Queued? = song(parse(text))
    fun decodeSource(text: String?): Source? = source(parse(text))

    private fun parse(text: String?): JsonElement? = try {
        text?.let(Serializer.kotlinxSerializationJson::parseToJsonElement)
    } catch (_: SerializationException) {
        null
    }

    private fun song(queued: Queued) = buildJsonObject {
        val song = queued.song
        put("id", song.id)
        put("title", song.title)
        put("artist", song.artist)
        put("album", song.album)
        put("ms", song.durationMs)
        put("artists", SongArtists.encode(song.artists))
        put("liked", song.liked)
        put("banned", song.banned)
        put("similar", song.similar)
        put("key", song.key)
        put("release", song.releaseId)
        put("from", source(queued.from))
    }

    private fun song(json: JsonElement?): Queued? {
        if (json !is JsonObject) return null
        return Queued(
            Song(
                id = json.text("id") ?: return null,
                title = json.text("title").orEmpty(),
                artist = json.text("artist"),
                album = json.text("album"),
                durationMs = json.value("ms")?.longOrNull,
                artists = SongArtists.decode(json.text("artists")),
                liked = json.flag("liked"),
                banned = json.flag("banned"),
                similar = json.flag("similar"),
                key = json.text("key"),
                releaseId = json.text("release"),
            ),
            source(json["from"]) ?: return null,
        )
    }

    private fun source(source: Source) = buildJsonObject {
        put("type", source.type)
        put("id", source.id)
        put("name", source.name)
        put("query", source.query)
        put("recent", source.recent)
    }

    private fun source(json: JsonElement?): Source? {
        if (json !is JsonObject) return null
        val type = json.text("type")?.takeIf { it == Source.STATION || it in Source.LISTS } ?: return null
        return Source(type, json.text("id"), json.text("name").orEmpty(), json.text("query").orEmpty(), json.flag("recent"))
    }

    private fun JsonObject.value(name: String) = get(name) as? JsonPrimitive
    private fun JsonObject.text(name: String) = value(name)?.contentOrNull
    private fun JsonObject.flag(name: String) = value(name)?.booleanOrNull ?: false
}
