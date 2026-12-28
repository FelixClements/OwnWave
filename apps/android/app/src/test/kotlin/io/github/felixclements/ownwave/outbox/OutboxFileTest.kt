package io.github.felixclements.ownwave.outbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OutboxFileTest {
    @get:Rule val folder = TemporaryFolder()

    private val file get() = folder.root.resolve("outbox")
    private val owner = Owner("https://ownwave.example/", "anna")

    private fun like(id: String, on: Boolean = true) = Entry(id, owner, 5, Report.Switch(Report.What.LIKE, "track $id", on))
    private fun read() = OutboxFile(file).read()
    private fun OutboxFile.add(vararg entries: Entry) = write(put = entries.toList())

    @Test fun `every kind comes back as it was, in order`() {
        val all = listOf(
            like("1"),
            like("2", on = false),
            Entry("3", owner, 6, Report.Switch(Report.What.BAN, "b", true), failing = 77),
            Entry("4", owner, 7, Report.Switch(Report.What.HIDE, "c", false, "s")),
            Entry("5", owner, 8, Report.Play("d", null), tried = true),
            Entry("6", owner.copy(userId = "ben"), 9, Report.Play("d", "s")),
            Entry("7", owner, 10, Report.Heard(listenOf("7"))),
        )
        OutboxFile(file).apply { read() }.add(*all.toTypedArray())
        assertEquals(all, read().entries)
    }

    @Test fun `removed entries stay removed, and one that changes keeps its place`() {
        val out = OutboxFile(file).apply { read() }
        out.add(like("1"), like("2"), like("3"))
        out.write(gone = listOf("1"))
        out.write(put = listOf(like("2").copy(tried = true)))
        assertEquals(listOf("2" to true, "3" to false), read().entries.map { it.id to it.tried })
    }

    @Test fun `notes are kept and removed`() {
        val out = OutboxFile(file).apply { read() }
        out.write(notes = mapOf("a" to "1", "b" to "2"))
        out.write(notes = mapOf("a" to null, "b" to "3"))
        assertEquals(mapOf("b" to "3"), read().notes)
    }

    @Test fun `a line that was cut off costs only itself, and what comes after it is readable`() {
        OutboxFile(file).apply { read() }.add(like("1"), like("2"))
        file.writeBytes(file.readBytes().dropLast(9).toByteArray())
        val again = OutboxFile(file)
        assertEquals(listOf("1"), again.read().entries.map { it.id })
        again.add(like("3"))
        assertEquals(listOf("1", "3"), read().entries.map { it.id })
    }

    @Test fun `a damaged file, or lines of a later app, are passed over`() {
        OutboxFile(file).apply { read() }.add(like("1"))
        file.appendText("{\"id\":\"x\",\"kind\":\"rating\",\"stars\":5}\nnonsense\n[]\n{\"id\":3}\n")
        file.appendBytes(ByteArray(300) { it.toByte() })
        val out = OutboxFile(file)
        assertEquals(listOf("1"), out.read().entries.map { it.id })
        out.add(like("2"))
        assertEquals(listOf("1", "2"), read().entries.map { it.id })
        file.writeBytes(ByteArray(5000) { (it * 31).toByte() })
        assertEquals(emptyList<Entry>(), read().entries)
    }

    @Test fun `a file that cannot be read or written stops nothing`() {
        file.mkdirs()
        val out = OutboxFile(file)
        assertEquals(emptyList<Entry>(), out.read().entries)
        out.add(like("1"))
    }

    @Test fun `nothing of a user stays in the file when their last entry is gone`() {
        val out = OutboxFile(file).apply { read() }
        out.add(like("1"), like("2"), like("3").copy(owner = owner.copy(userId = "ben")))
        out.write(gone = listOf("1"))
        out.write(gone = listOf("2"))
        assertTrue(file.readText(), "anna" !in file.readText() && "track 1" !in file.readText())
        assertEquals(listOf("3"), read().entries.map { it.id })
        out.write(gone = listOf("3"))
        assertEquals("", file.readText())
    }

    @Test fun `the file does not grow with what has been sent`() {
        val out = OutboxFile(file).apply { read() }
        out.add(like("stays"))
        repeat(700) {
            out.add(like("$it"))
            out.write(gone = listOf("$it"))
        }
        assertTrue("${file.length()}", file.length() < 100_000)
        assertEquals(listOf("stays"), read().entries.map { it.id })
        assertEquals(listOf("outbox"), folder.root.list()!!.toList())
    }
}
