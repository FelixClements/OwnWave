package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.infrastructure.Serializer
import io.github.felixclements.ownwave.playback.Queued
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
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

    fun encode(similar: SimilarSongs): String = buildJsonObject {
        put("id", similar.id)
        put("from", source(similar.source))
        put("songs", JsonArray(similar.songs.map(::song)))
    }.toString()

    fun decodeSimilar(text: String?): SimilarSongs? {
        val json = parse(text) as? JsonObject ?: return null
        return SimilarSongs(
            json.text("id") ?: return null,
            source(json["from"]) ?: return null,
            (json["songs"] as? JsonArray)?.mapNotNull { songOf(it) }.orEmpty(),
        )
    }

    /** What a [ResumePoint] says about similar songs, for the state it names. The songs are in the other file ([SimilarSongs]). */
    fun encodeAfter(point: ResumePoint, state: String): String = buildJsonObject {
        put("state", state)
        put("counted", JsonArray(point.counted.map(::JsonPrimitive)))
        put("id", point.follow?.id)
        put("name", point.follow?.source?.name)
        point.beyond?.let { beyond ->
            put("song", beyond.song?.let(::song) ?: JsonNull)
            put("ms", beyond.positionMs)
        }
    }.toString()

    /** Adds to [point] what [encodeAfter] said, if that was for this [state]. An older app leaves it when it saves something else. */
    fun decodeAfter(text: String?, state: String, point: ResumePoint, similar: SimilarSongs?): ResumePoint {
        val json = (parse(text) as? JsonObject)?.takeIf { it.text("state") == state } ?: return point
        val counted = (json["counted"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        val beyond = if ("ms" in json) Beyond(songOf(json["song"]), json.value("ms")?.longOrNull ?: 0) else null
        val song = beyond?.song
        // While a similar song plays the list waits at the start of its last song, and an older app may have gone on from there.
        val list = point.list
        if (list == null || (beyond != null && point.key == null && (song == null || list.over || point.positionMs != 0L))) return point.copy(counted = counted)
        val id = json.text("id") ?: return point.copy(counted = counted)
        // The two files are not written at the same moment.
        val songs = similar?.takeIf { it.id == id }?.songs.orEmpty().let { if (song == null || it.any { s -> s.id == song.id }) it else it + song }
        val source = Source(Source.SIMILAR, name = json.text("name").orEmpty(), after = list.source)
        return point.copy(counted = counted, follow = SimilarSongs(id, source, songs), beyond = beyond)
    }

    fun decodeList(text: String?): List<Queued> = (parse(text) as? JsonArray)?.mapNotNull { song(it) }.orEmpty()
    fun decode(text: String?): Queued? = song(parse(text))
    fun decodeSource(text: String?): Source? = source(parse(text))

    private fun parse(text: String?): JsonElement? = try {
        text?.let(Serializer.kotlinxSerializationJson::parseToJsonElement)
    } catch (_: SerializationException) {
        null
    }

    private fun song(queued: Queued) = JsonObject(song(queued.song) + ("from" to source(queued.from)))

    private fun song(song: Song) = buildJsonObject {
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
    }

    private fun song(json: JsonElement?): Queued? {
        if (json !is JsonObject) return null
        return Queued(songOf(json) ?: return null, source(json["from"]) ?: return null)
    }

    private fun songOf(json: JsonElement?): Song? {
        if (json !is JsonObject) return null
        return Song(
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
        )
    }

    /** Similar songs are written as the list they follow, with their name: an app from before them reads that list. */
    private fun source(source: Source) = buildJsonObject {
        val list = source.after ?: source
        put("type", list.type)
        put("id", list.id)
        put("name", list.name)
        put("query", list.query)
        put("recent", list.recent)
        if (source.isSimilar) put("similar", source.name)
    }

    private fun source(json: JsonElement?): Source? {
        if (json !is JsonObject) return null
        val type = json.text("type")?.takeIf { it == Source.STATION || it in Source.LISTS } ?: return null
        val list = Source(type, json.text("id"), json.text("name").orEmpty(), json.text("query").orEmpty(), json.flag("recent"))
        return json.text("similar")?.let { Source(Source.SIMILAR, name = it, after = list) } ?: list
    }

    private fun JsonObject.value(name: String) = get(name) as? JsonPrimitive
    private fun JsonObject.text(name: String) = value(name)?.contentOrNull
    private fun JsonObject.flag(name: String) = value(name)?.booleanOrNull ?: false
}
