package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.data.QueueJson
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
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

/** A file of a song that is all there. */
data class Kept(
    /** In the folder of the downloads. Every file has a new one, so no bytes of one are taken for those of another. */
    val name: String,
    val size: Long,
    /** `X-Download-Version`, or the last one that a check gave. */
    val version: String,
    val quality: String,
    /** Of all its bytes, to notice one that was damaged. */
    val crc: Long,
)

/** A file that has begun. Another [etag] is another file, and nothing of this one is used for it. */
data class Part(val name: String, val etag: String, val size: Long, val version: String, val quality: String)

/** A song that some list wants on the phone. The title, the artists and the release are kept with it, for the pages without a connection. */
data class DownloadedSong(
    /** As its list has it, also whether it is banned: through any copy. */
    val song: Song,
    val file: Kept? = null,
    val part: Part? = null,
    /** The server has another sound of it. [file] plays until that is here. */
    val changed: Boolean = false,
    /** Its file is gone, and it is wanted again when the user allows the song again. */
    val banned: Boolean = false,
    /** The server could not convert it: not before this time again. */
    val later: Long? = null,
    /** How often it could not. */
    val failures: Int = 0,
    /** A 4xx: the same request is never sent again, unless the user says so. */
    val refused: Boolean = false,
) {
    val id get() = song.id
    val isMissing get() = !banned && (file == null || changed)

    /** Whose cover its file has. The songs of a release share one. */
    val cover get() = song.releaseId ?: song.id
}

/** A station or a list whose songs are kept, in its order. A song can be in many, and is one file. */
data class DownloadList(
    val source: Source,
    val songs: List<String>,
    /** When it was last as the server has it. */
    val read: Long = 0,
    /** What the server said then that tells, without its songs, whether it is another now ([ListRefresh]). */
    val mark: String = "",
    /** Something changed since: it is read again as soon as that is possible, and not only the next day. */
    val again: Boolean = false,
) {
    val key get() = keyOf(source)

    companion object {
        /** A name can change. */
        fun keyOf(source: Source) = listOf(source.type, source.id.orEmpty(), source.query, if (source.recent) "recent" else "").joinToString("|")
    }
}

/** All at once, or nothing of it. What is here takes the place of what was there with the same id or key. */
data class DownloadChange(
    val songs: Collection<DownloadedSong> = emptyList(),
    val goneSongs: Collection<String> = emptyList(),
    val lists: Collection<DownloadList> = emptyList(),
    val goneLists: Collection<String> = emptyList(),
    /** The size of a cover, or 0 where there is none. Null: it was removed. */
    val covers: Map<String, Long?> = emptyMap(),
    val notes: Map<String, String?> = emptyMap(),
    /** What was heard of the downloaded stations, by the key of the list and the song. A song that leaves the list takes its turn with it. */
    val turns: Map<String, Map<String, Turn>> = emptyMap(),
) {
    val isEmpty get() = songs.isEmpty() && goneSongs.isEmpty() && lists.isEmpty() && goneLists.isEmpty() && covers.isEmpty() && notes.isEmpty() && turns.isEmpty()
}

/** Changes as text. What cannot be read, such as a field of a later app, is left out. */
object DownloadJson {
    fun encode(change: DownloadChange) = buildJsonObject {
        if (change.songs.isNotEmpty()) put("songs", JsonArray(change.songs.map(::song)))
        if (change.goneSongs.isNotEmpty()) put("gone", texts(change.goneSongs))
        if (change.lists.isNotEmpty()) put("lists", JsonArray(change.lists.map(::list)))
        if (change.goneLists.isNotEmpty()) put("off", texts(change.goneLists))
        if (change.covers.isNotEmpty()) put("covers", JsonObject(change.covers.mapValues { JsonPrimitive(it.value) }))
        if (change.notes.isNotEmpty()) put("notes", JsonObject(change.notes.mapValues { JsonPrimitive(it.value) }))
        if (change.turns.isNotEmpty()) put("turns", JsonObject(change.turns.mapValues { (_, turns) -> JsonObject(turns.mapValues { (_, it) -> turn(it) }) }))
    }.toString()

    fun decode(json: JsonObject) = DownloadChange(
        songs = json.array("songs").mapNotNull { songOf(it) },
        goneSongs = json.array("gone").mapNotNull { it.text() },
        lists = json.array("lists").mapNotNull { listOf(it) },
        goneLists = json.array("off").mapNotNull { it.text() },
        covers = (json["covers"] as? JsonObject)?.mapValues { (it.value as? JsonPrimitive)?.longOrNull }.orEmpty(),
        notes = (json["notes"] as? JsonObject)?.mapValues { it.value.text() }.orEmpty(),
        turns = (json["turns"] as? JsonObject)?.mapValues { (_, turns) -> (turns as? JsonObject).orEmpty().mapNotNull { (id, it) -> turnOf(it)?.let { id to it } }.toMap() }.orEmpty(),
    )

    private fun turn(turn: Turn) = JsonArray(listOf(JsonPrimitive(turn.at), JsonPrimitive(turn.played)))

    private fun turnOf(json: JsonElement): Turn? {
        val (at, played) = (json as? JsonArray)?.takeIf { it.size >= 2 } ?: return null
        return Turn((at as? JsonPrimitive)?.longOrNull ?: return null, (played as? JsonPrimitive)?.booleanOrNull ?: return null)
    }

    private fun song(song: DownloadedSong) = buildJsonObject {
        put("song", QueueJson.song(song.song))
        song.file?.let { file ->
            put("file", buildJsonObject {
                put("name", file.name)
                put("size", file.size)
                put("version", file.version)
                put("quality", file.quality)
                put("crc", file.crc)
            })
        }
        song.part?.let { part ->
            put("part", buildJsonObject {
                put("name", part.name)
                put("size", part.size)
                put("version", part.version)
                put("quality", part.quality)
                put("etag", part.etag)
            })
        }
        if (song.changed) put("changed", true)
        if (song.banned) put("banned", true)
        if (song.later != null) put("later", song.later)
        if (song.failures > 0) put("failures", song.failures)
        if (song.refused) put("refused", true)
    }

    private fun songOf(json: JsonElement): DownloadedSong? {
        if (json !is JsonObject) return null
        return DownloadedSong(
            song = QueueJson.songOf(json["song"]) ?: return null,
            file = (json["file"] as? JsonObject)?.let(::file),
            part = (json["part"] as? JsonObject)?.let(::part),
            changed = json.flag("changed"),
            banned = json.flag("banned"),
            later = json.number("later"),
            failures = json.number("failures")?.toInt() ?: 0,
            refused = json.flag("refused"),
        )
    }

    private fun file(json: JsonObject): Kept? {
        return Kept(
            name = json["name"].text() ?: return null,
            size = json.number("size") ?: return null,
            version = json["version"].text() ?: return null,
            quality = json["quality"].text() ?: return null,
            crc = json.number("crc") ?: return null,
        )
    }

    private fun part(json: JsonObject): Part? {
        return Part(
            name = json["name"].text() ?: return null,
            etag = json["etag"].text() ?: return null,
            size = json.number("size") ?: return null,
            version = json["version"].text() ?: return null,
            quality = json["quality"].text() ?: return null,
        )
    }

    private fun list(list: DownloadList) = buildJsonObject {
        put("type", list.source.type)
        put("id", list.source.id)
        put("name", list.source.name)
        if (list.source.query.isNotEmpty()) put("query", list.source.query)
        if (list.source.recent) put("recent", true)
        put("songs", texts(list.songs))
        if (list.read > 0) put("read", list.read)
        if (list.mark.isNotEmpty()) put("mark", list.mark)
        if (list.again) put("again", true)
    }

    /** Also of a type that this app does not know: its songs stay. */
    private fun listOf(json: JsonElement): DownloadList? {
        if (json !is JsonObject) return null
        val source = Source(
            type = json["type"].text() ?: return null,
            id = json["id"].text(),
            name = json["name"].text().orEmpty(),
            query = json["query"].text().orEmpty(),
            recent = json.flag("recent"),
        )
        return DownloadList(source, json.array("songs").mapNotNull { it.text() }, json.number("read") ?: 0, json["mark"].text().orEmpty(), json.flag("again"))
    }

    private fun texts(all: Collection<String>) = JsonArray(all.map(::JsonPrimitive))
    private fun JsonObject.array(name: String) = get(name) as? JsonArray ?: JsonArray(emptyList())
    private fun JsonElement?.text() = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private fun JsonObject.number(name: String) = (get(name) as? JsonPrimitive)?.longOrNull
    private fun JsonObject.flag(name: String) = (get(name) as? JsonPrimitive)?.booleanOrNull ?: false
}
