package io.github.felixclements.ownwave.ui.library

import io.github.felixclements.ownwave.data.LibrarySort
import io.github.felixclements.ownwave.data.searchable
import io.github.felixclements.ownwave.data.sortedByName
import io.github.felixclements.ownwave.data.textFilter
import io.github.felixclements.ownwave.ui.common.Format

/** What a tab of cards needs to know about its items, as in apps/web/src/pages/Library.tsx. */
class CardKind<T>(
    /** One of them, and all of them in this tab. */
    val one: String,
    val all: String,
    /** What the order of the server is called. */
    val newest: String,
    val idOf: (T) -> String,
    /** What it is found and sorted by. [byOf] decides between equal names. */
    val nameOf: (T) -> String,
    val byOf: (T) -> String? = { null },
) {
    /** What a screen reader is told once a filter has its results. */
    fun said(count: Int, filter: String): String = when {
        filter.isEmpty() -> ""
        count == 0 -> "No ${one}s for “$filter”"
        else -> "${Format.plural(count, one)} for “$filter”"
    }
}

/** The items of a tab, sorted and filtered. With thousands of them that takes a moment, so what it needs is made once. */
class Cards<T>(val all: List<T>, private val kind: CardKind<T>) {
    private val byName by lazy { sortedByName(all, kind.nameOf, kind.byOf) }
    private val texts by lazy { all.associateBy(kind.idOf) { searchable(kind.nameOf(it), kind.byOf(it)) } }

    @Volatile private var last: Shown<T>? = null

    class Shown<T>(val items: List<T>, val sort: LibrarySort, val filter: String)

    fun shown(sort: LibrarySort, filter: String): List<T> = of(sort, filter).items

    fun of(sort: LibrarySort, filter: String): Shown<T> {
        ready(sort, filter)?.let { return it }
        val sorted = if (sort == LibrarySort.NAME) byName else all
        val found = textFilter(filter)
        return Shown(if (filter.isBlank()) sorted else sorted.filter { found(texts.getValue(kind.idOf(it))) }, sort, filter).also { last = it }
    }

    /** What is known without any work. */
    fun ready(sort: LibrarySort, filter: String): Shown<T>? =
        if (sort == LibrarySort.ADDED && filter.isBlank()) Shown(all, sort, filter) else last?.takeIf { it.sort == sort && it.filter == filter }
}

/**
 * Where a page of cards was left: the cards that showed, the place of the first of them among all, and
 * how far that one was scrolled away, below 0 when it was further down. What is above the first card
 * has a place below 0.
 */
class CardPlace(private val ids: List<String>, private val index: Int, val offset: Int) {
    /** The place in the cards there are now: that of the same card, or of the next one that is still there. */
    fun indexIn(now: List<String>): Int {
        if (index < 0) return index
        val at = ids.asSequence().map(now::indexOf).firstOrNull { it >= 0 }
        return at ?: index.coerceAtMost((now.size - 1).coerceAtLeast(0))
    }

    /** The number of the last card that showed. */
    val reach get() = index + ids.size

    fun save(): List<String> = listOf("$index", "$offset") + ids

    companion object {
        fun restore(saved: List<String>): CardPlace? {
            val index = saved.getOrNull(0)?.toIntOrNull() ?: return null
            return CardPlace(saved.drop(2), index, saved.getOrNull(1)?.toIntOrNull() ?: 0)
        }
    }
}
