package io.github.felixclements.ownwave.outbox

import io.github.felixclements.ownwave.api.infrastructure.Serializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * The entries of the [Outbox] on the disk. Every change is a line at the end, so adding or removing one
 * of hundreds writes no more than that, and an app that is killed while it writes loses at most the last
 * line. Now and then the file is written anew, without what is gone, and always when nothing is left of
 * a user: then nothing on the phone tells what they heard. For one thread at a time.
 *
 * Nothing here fails: without a disk that works the entries are only in memory.
 */
class OutboxFile(private val file: File) {
    class Saved(val entries: List<Entry>, val notes: Map<String, String>)

    private val entries = LinkedHashMap<String, Entry>()
    private val notes = LinkedHashMap<String, String>()
    private var lines = 0

    /** The end of the file may be half a line. */
    private var broken = false

    fun read(): Saved {
        entries.clear()
        notes.clear()
        lines = 0
        try {
            if (file.length() > MOST_BYTES) file.delete()
            if (file.exists()) {
                file.forEachLine {
                    lines++
                    take(it)
                }
            }
        } catch (_: IOException) {
            broken = true
        }
        // The last line has no end when the app was killed there.
        if (lines > 0) broken = broken || !endsWithLine()
        return Saved(entries.values.toList(), notes.toMap())
    }

    private fun endsWithLine(): Boolean = try {
        java.io.RandomAccessFile(file, "r").use {
            it.seek(it.length() - 1)
            it.read() == '\n'.code
        }
    } catch (_: IOException) {
        false
    }

    private fun take(line: String) {
        val json = try {
            Serializer.kotlinxSerializationJson.parseToJsonElement(line) as? JsonObject ?: return
        } catch (_: SerializationException) {
            return
        }
        val gone = json[GONE]
        val note = (json[NOTE] as? JsonPrimitive)?.contentOrNull
        when {
            gone is JsonArray -> gone.forEach { entries.remove((it as? JsonPrimitive)?.contentOrNull) }
            note != null -> note(note, (json[VALUE] as? JsonPrimitive)?.contentOrNull)
            else -> EntryJson.decode(json)?.let { entries[it.id] = it }
        }
    }

    private fun note(name: String, value: String?) {
        if (value == null) notes.remove(name) else notes[name] = value
    }

    /** Adds entries, or replaces those with the same id where they are. Then it removes those that are [gone]. */
    fun write(put: List<Entry> = emptyList(), gone: Collection<String> = emptyList(), notes: Map<String, String?> = emptyMap()) {
        val text = StringBuilder()
        fun line(json: String) {
            text.append(json).append('\n')
            lines++
        }
        for (entry in put) {
            entries[entry.id] = entry
            line(EntryJson.encode(entry))
        }
        val owners = gone.mapNotNullTo(HashSet()) { entries[it]?.owner }
        if (gone.isNotEmpty()) {
            entries.keys.removeAll(gone.toSet())
            line(buildJsonObject { put(GONE, JsonArray(gone.map(::JsonPrimitive))) }.toString())
        }
        for ((name, value) in notes) {
            note(name, value)
            line(noteJson(name, value))
        }
        try {
            val nothingLeft = owners.any { owner -> entries.values.none { it.owner == owner } }
            if (broken || nothingLeft || lines > 2 * (entries.size + this.notes.size) + SPARE_LINES) writeAnew() else append(text.toString())
        } catch (_: IOException) {
            broken = true
        }
    }

    private fun append(text: String) = FileOutputStream(file, true).use { it.save(text) }

    /** The old file stays until the new one is whole. */
    private fun writeAnew() {
        val next = File(file.path + ".new")
        val all = entries.values.map(EntryJson::encode) + notes.map { (name, value) -> noteJson(name, value) }
        FileOutputStream(next).use { out -> out.save(all.joinToString("") { it + "\n" }) }
        if (!next.renameTo(file)) throw IOException("Could not replace the outbox")
        lines = all.size
        broken = false
    }

    private fun FileOutputStream.save(text: String) {
        write(text.toByteArray())
        fd.sync()
    }

    private fun noteJson(name: String, value: String?) = buildJsonObject {
        put(NOTE, name)
        put(VALUE, value)
    }.toString()

    private companion object {
        const val GONE = "gone"
        const val NOTE = "note"
        const val VALUE = "value"
        const val SPARE_LINES = 200

        /** More than a full outbox takes. */
        const val MOST_BYTES = 20L * 1024 * 1024
    }
}
