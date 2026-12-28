package io.github.felixclements.ownwave.data

import java.text.CollationKey
import java.text.Collator
import java.util.Locale

// Filtering and sorting the Library by name, as in apps/web/src/lib/names.ts.

/** Texts as [textFilter] looks through them: their words as search compares them, and as they are written. */
fun searchable(vararg texts: String?): String {
    val all = texts.filterNot { it.isNullOrEmpty() }.joinToString(" ")
    return "${words(all).joinToString(" ")} ${all.lowercase()}"
}

/** Finds the texts with every word of the filter in them, or a part of one, in any order. */
fun textFilter(filter: String): (String) -> Boolean {
    val wanted = words(filter)
    if (wanted.isNotEmpty()) return { text -> wanted.all { it in text } }
    // Only signs, or nothing.
    val signs = filter.trim().lowercase()
    return { text -> signs in text }
}

/** The items by name. [then] decides between those with the same name, before the order they had. */
fun <T> sortedByName(items: List<T>, nameOf: (T) -> String, then: (T) -> String? = { null }): List<T> {
    // Without case and accents. Of its own: a collator is not for two threads at once.
    val collator = Collator.getInstance(Locale.ENGLISH).apply { strength = Collator.PRIMARY }
    return items
        .map { Triple(it, SortKey.of(nameOf(it), collator), SortKey.of(then(it).orEmpty(), collator)) }
        .sortedWith(compareBy({ it.second }, { it.third }))
        .map { it.first }
}

/**
 * What a name is sorted by, word by word: "The Beatles" are under B, and signs do not count. Words are
 * compared one by one because collators differ in what they make of the space between them.
 */
private class SortKey(private val words: List<List<Part>>) : Comparable<SortKey> {
    override fun compareTo(other: SortKey) = compare(words, other.words) { a, b -> compare(a, b, Part::compareTo) }

    companion object {
        fun of(name: String, collator: Collator): SortKey {
            val all = words(name)
            val counted = if (all.size > 1 && all[0] == "the") all.drop(1) else all
            return SortKey(counted.ifEmpty { listOf(name.trim()).filter { it.isNotEmpty() } }.map { partsOf(it, collator) })
        }

        private fun <P> compare(a: List<P>, b: List<P>, of: (P, P) -> Int): Int {
            for (i in 0 until minOf(a.size, b.size)) of(a[i], b[i]).let { if (it != 0) return it }
            return a.size.compareTo(b.size)
        }
    }
}

/** A run of digits, which count as a number so that 2 is before 10, or of anything else. Signs, digits, letters. */
private class Part(private val digits: String?, private val text: CollationKey) : Comparable<Part> {
    private val kind = when {
        digits != null -> 1
        text.sourceString.any { it.isLetter() } -> 2
        else -> 0
    }

    override fun compareTo(other: Part): Int = when {
        kind != other.kind -> kind.compareTo(other.kind)
        digits != null && other.digits != null -> compareValuesBy(digits, other.digits, { it.length }, { it })
        else -> text.compareTo(other.text)
    }
}

private fun partsOf(word: String, collator: Collator): List<Part> = buildList {
    var at = 0
    while (at < word.length) {
        val digit = word[at].isDigit()
        val end = (at..word.length).first { it == word.length || word[it].isDigit() != digit }
        val run = word.substring(at, end)
        val number = if (digit) run.map { Character.digit(it, 10) }.joinToString("").trimStart('0') else null
        add(Part(number, collator.getCollationKey(run)))
        at = end
    }
}
