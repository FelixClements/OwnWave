package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.playback.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The list of the downloads on the disk. */
class DownloadsFileTest {
    @get:Rule val folder = TemporaryFolder()
    private val path get() = File(folder.root, "list")
    private var shelf = Shelf()

    private fun kept(id: String) = DownloadedSong(song(id), Kept("$id.1", 10, "v", "high", 4_000_000_000), Part("$id.2", "\"e\"", 20, "w", "low"), changed = true, banned = true, later = 5, failures = 2, refused = true)

    private fun DownloadsFile.save(change: DownloadChange) {
        shelf += change
        assertTrue(write(listOf(change)) { shelf })
    }

    @Test fun `everything comes back as it was`() {
        val file = DownloadsFile(path)
        file.read()
        file.save(DownloadChange(songs = listOf(kept("a"), DownloadedSong(song("b"))), lists = listOf(DownloadList(Source.Liked, listOf("b", "a")), DownloadList(Source("later", "x", "New kind", "q|r", true), listOf("a")))))
        file.save(DownloadChange(covers = mapOf("r" to 0, "s" to 5), notes = mapOf("n" to "1", "m" to "2")))
        file.save(DownloadChange(goneSongs = listOf("b"), covers = mapOf("r" to null), notes = mapOf("n" to null)))
        assertEquals(shelf, DownloadsFile(path).read().shelf)
        assertEquals(kept("a"), shelf.songs["a"])
        assertEquals(mapOf("s" to 5L), shelf.covers)
    }

    @Test fun `what was heard and read comes back too, also when the file is written anew`() {
        val file = DownloadsFile(path)
        file.read()
        val station = DownloadList(Source.station("s"), listOf("a", "b"), read = 7, mark = "m \"1\"", again = true)
        file.save(DownloadChange(songs = listOf(kept("a"), kept("b")), lists = listOf(station), turns = mapOf(station.key to mapOf("a" to Turn(3, played = true), "b" to Turn(4, played = false)))))
        repeat(600) { file.save(DownloadChange(notes = mapOf("n" to "$it"))) }
        val read = DownloadsFile(path).read().shelf
        assertEquals(shelf, read)
        assertEquals(station, read.lists[station.key])
        assertEquals(Turn(3, played = true), read.turns[station.key]!!["a"])
    }

    @Test fun `what another version of the app wrote is read, without what this one does not know`() {
        fun line(json: String) = "${java.util.zip.CRC32().apply { update(json.toByteArray()) }.value.toString(16)} $json\n"
        path.writeText(
            line("""{"songs":[{"song":{"id":"a","title":"A"},"new":[1]}],"lists":[{"type":"liked","id":null,"name":"Liked songs","songs":["a"],"new":{"x":1}}]}""") +
                line("""{"new":{"liked":{"a":[1,true]}}}""") + line("""{"turns":{"liked":{"a":"new"}}}"""),
        )
        val read = DownloadsFile(path).read()
        assertFalse(read.damaged)
        assertEquals(setOf("a"), read.shelf.songs.keys)
        val list = read.shelf.lists.values.single()
        assertEquals(listOf("a"), list.songs)
        assertEquals(listOf(0L, "", false), listOf(list.read, list.mark, list.again))
        assertEquals(Downloads.STATION_SONGS, read.shelf.stationSize)
    }

    @Test fun `a change is there as a whole or not at all, wherever the app was killed`() {
        val file = DownloadsFile(path)
        file.read()
        file.save(DownloadChange(songs = listOf(kept("a")), lists = listOf(DownloadList(Source.Liked, listOf("a")))))
        val before = shelf
        val length = path.length().toInt()
        file.save(DownloadChange(songs = listOf(DownloadedSong(song("b"))), goneSongs = listOf("a"), lists = listOf(DownloadList(Source.Liked, listOf("b")))))
        val bytes = path.readBytes()
        for (end in length..bytes.size) {
            path.writeBytes(bytes.copyOf(end))
            val read = DownloadsFile(path).read()
            assertEquals("$end", if (end == bytes.size) shelf else before, read.shelf)
            assertFalse(read.damaged)
        }
        // The next change does not end up behind half a line.
        path.writeBytes(bytes.copyOf(bytes.size - 3))
        val again = DownloadsFile(path)
        shelf = again.read().shelf
        again.save(DownloadChange(songs = listOf(DownloadedSong(song("c")))))
        assertEquals(shelf, DownloadsFile(path).read().shelf)
        assertEquals(setOf("a", "c"), shelf.songs.keys)
    }

    @Test fun `it does not grow without an end, and the one before fills a gap`() {
        val file = DownloadsFile(path)
        file.read()
        file.save(DownloadChange(lists = listOf(DownloadList(Source.Liked, listOf("a", "b"))), songs = listOf(kept("a"), kept("b"))))
        repeat(2000) { file.save(DownloadChange(notes = mapOf("n" to "$it"))) }
        assertTrue(path.readLines().size < 600)
        assertEquals(shelf, DownloadsFile(path).read().shelf)
        val lines = path.readLines()
        for (at in lines.indices.filter { "\"song\"" in lines[it] || "\"lists\"" in lines[it] }) {
            path.writeText(lines.toMutableList().also { it[at] = it[at].replace("a", "e") }.joinToString("") { "$it\n" })
            val read = DownloadsFile(path).read()
            assertTrue(read.damaged)
            assertEquals(shelf.songs, read.shelf.songs)
            assertEquals(shelf.lists, read.shelf.lists)
        }
        // Killed between the two names.
        path.writeText(lines.joinToString("") { "$it\n" })
        assertTrue(path.renameTo(File(path.path + ".x")))
        assertEquals(shelf.songs, DownloadsFile(path).read().shelf.songs)
    }

    @Test fun `what a later app wrote is passed over`() {
        val file = DownloadsFile(path)
        file.read()
        file.save(DownloadChange(songs = listOf(kept("a"))))
        val crc = java.util.zip.CRC32()
        val json = """{"new":[1],"songs":[7,{"song":{"id":"b","title":"B","more":{}},"file":{"odd":1},"mood":"x"}],"lists":"no"}"""
        crc.update(json.toByteArray())
        path.appendText("${crc.value.toString(16)} $json\n")
        assertEquals(setOf("a", "b"), DownloadsFile(path).read().shelf.songs.keys)
    }
}
