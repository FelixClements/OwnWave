package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.api.infrastructure.Serializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.CRC32

/** What is known of the downloads of one user. */
data class Shelf(
    val songs: Map<String, DownloadedSong> = emptyMap(),
    val lists: Map<String, DownloadList> = emptyMap(),
    /** The size of each cover, by [DownloadedSong.cover]. 0: the server has none. */
    val covers: Map<String, Long> = emptyMap(),
    val notes: Map<String, String> = emptyMap(),
    /** By the key of a station and the song, see [DownloadChange.turns]. */
    val turns: Map<String, Map<String, Turn>> = emptyMap(),
) {
    /** How many songs a station keeps. */
    val stationSize get() = notes[Downloads.STATION_SIZE]?.toIntOrNull()?.takeIf { it > 0 } ?: Downloads.STATION_SONGS

    operator fun plus(change: DownloadChange): Shelf {
        fun <T> Map<String, T>.with(put: Map<String, T>, gone: Collection<String>) = if (put.isEmpty() && gone.isEmpty()) this else LinkedHashMap(this).also {
            it.putAll(put)
            it.keys.removeAll(gone.toSet())
        }
        fun <T : Any> Map<String, T?>.there() = filterValues { it != null }.mapValues { it.value!! }
        return Shelf(
            songs.with(change.songs.associateBy { it.id }, change.goneSongs),
            lists.with(change.lists.associateBy { it.key }, change.goneLists),
            covers.with(change.covers.there(), change.covers.filterValues { it == null }.keys),
            notes.with(change.notes.there(), change.notes.filterValues { it == null }.keys),
            if (change.turns.isEmpty() && (turns.isEmpty() || (change.lists.isEmpty() && change.goneLists.isEmpty()))) turns else HashMap(turns).also { it.take(change) },
        )
    }
}

private fun MutableMap<String, Map<String, Turn>>.take(change: DownloadChange) {
    for (list in change.lists) {
        val before = get(list.key) ?: continue
        val songs = list.songs.toHashSet()
        if (before.keys.any { it !in songs }) put(list.key, before.filterKeys { it in songs })
    }
    for ((key, turns) in change.turns) put(key, get(key).orEmpty() + turns)
    keys.removeAll(change.goneLists.toSet())
}

/**
 * The list of the downloads of one user on the disk, as lines like the file of the outbox: a change is one
 * line at the end, however many songs it is about, so it is there as a whole or not at all. Now and then
 * the file is written anew, and the one before stays as [old].
 *
 * Every line has a checksum. When one is damaged, what [old] knows fills the gaps: rather a list that the
 * user had removed than one that is lost. For one thread at a time.
 */
class DownloadsFile(private val file: File) {
    private val old = File(file.path + ".old")
    private var lines = 0

    /** The end of the file may be half a line, or a line is missing. */
    private var broken = false

    class Read(val shelf: Shelf, /** Some lines could not be read. */ val damaged: Boolean)

    /** An IOException is a disk that does not answer: that says nothing about the downloads. */
    fun read(): Read {
        val now = linesOf(file)
        lines = now.lines
        broken = now.damaged || now.torn
        // Killed right between the two names, see writeAnew.
        val gone = !file.exists() && old.exists()
        val before = if (now.damaged || gone) linesOf(old).changes else emptyList()
        return Read((before + now.changes).fold(Folding()) { all, it -> all.also { _ -> all.take(it) } }.shelf(), now.damaged)
    }

    /** Thousands of lines, without a copy of everything for each. */
    private class Folding {
        private val songs = LinkedHashMap<String, DownloadedSong>()
        private val lists = LinkedHashMap<String, DownloadList>()
        private val covers = LinkedHashMap<String, Long>()
        private val notes = LinkedHashMap<String, String>()
        private val turns = HashMap<String, Map<String, Turn>>()

        fun take(change: DownloadChange) {
            change.songs.associateByTo(songs) { it.id }
            songs.keys.removeAll(change.goneSongs.toSet())
            change.lists.associateByTo(lists) { it.key }
            lists.keys.removeAll(change.goneLists.toSet())
            change.covers.forEach { (key, size) -> if (size == null) covers.remove(key) else covers[key] = size }
            change.notes.forEach { (name, value) -> if (value == null) notes.remove(name) else notes[name] = value }
            turns.take(change)
        }

        fun shelf() = Shelf(songs, lists, covers, notes, turns)
    }

    private class Lines(val changes: List<DownloadChange>, val lines: Int, val damaged: Boolean, val torn: Boolean)

    private fun linesOf(file: File): Lines {
        val changes = ArrayList<DownloadChange>()
        val text = if (file.exists()) file.readText() else ""
        // The last line has no end when the app was killed there: nothing came of it.
        val torn = text.isNotEmpty() && !text.endsWith('\n')
        val whole = text.split('\n').dropLast(1)
        whole.forEach { line -> changeOf(line)?.let(changes::add) }
        return Lines(changes, whole.size, damaged = changes.size < whole.size || (torn && whole.isEmpty()), torn)
    }

    private fun changeOf(line: String): DownloadChange? {
        val json = line.substringAfter(' ', "")
        if (line.substringBefore(' ') != checksum(json)) return null
        return try {
            (Serializer.kotlinxSerializationJson.parseToJsonElement(json) as? JsonObject)?.let(DownloadJson::decode)
        } catch (_: SerializationException) {
            null
        }
    }

    /** [all] is asked for everything there is, with these [changes], when the file is written anew. False: it is not on the disk. */
    fun write(changes: List<DownloadChange>, all: () -> Shelf): Boolean = try {
        lines += changes.size
        val shelf = all()
        if (broken || lines > 2 * (shelf.songs.size + shelf.lists.size) + SPARE_LINES) {
            writeAnew(shelf)
        } else {
            FileOutputStream(file, true).use { it.save(changes.joinToString("", transform = ::line)) }
        }
        true
    } catch (_: IOException) {
        broken = true
        false
    }

    private fun writeAnew(shelf: Shelf) {
        val next = File(file.path + ".new")
        // A line for each, so that a damaged one costs no more than that.
        val all = shelf.lists.values.map { DownloadChange(lists = listOf(it), turns = shelf.turns.filterKeys { key -> key == it.key }) } +
            shelf.songs.values.map { DownloadChange(songs = listOf(it)) } +
            DownloadChange(covers = shelf.covers, notes = shelf.notes)
        FileOutputStream(next).use { out -> out.save(all.joinToString("", transform = ::line)) }
        if (file.exists() && !file.renameTo(old)) throw IOException("Could not keep the old list")
        if (!next.renameTo(file)) throw IOException("Could not replace the list")
        lines = all.size
        broken = false
    }

    private fun line(change: DownloadChange) = DownloadJson.encode(change).let { "${checksum(it)} $it\n" }

    private fun checksum(text: String) = CRC32().apply { update(text.toByteArray()) }.value.toString(16)

    private fun FileOutputStream.save(text: String) {
        write(text.toByteArray())
        fd.sync()
    }

    private companion object {
        const val SPARE_LINES = 500
    }
}
