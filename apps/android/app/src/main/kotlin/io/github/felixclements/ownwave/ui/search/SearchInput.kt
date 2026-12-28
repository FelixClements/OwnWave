package io.github.felixclements.ownwave.ui.search

import io.github.felixclements.ownwave.data.MAX_SEARCH
import io.github.felixclements.ownwave.ui.common.Format

/** The kinds of results, in the order they show. [one]: a single one of them. */
enum class Kind(val label: String, val one: String) {
    Stations("Stations", "station"),
    Songs("Songs", "song"),
    Playlists("Your playlists", "playlist"),
    Artists("Artists", "artist"),
    Releases("Releases", "release"),
}

/**
 * What the user has typed and which filter is on. [opened] is the text the page was opened with, when
 * something else led to it. Plain Kotlin, so that what back does is unit tested (ADR 0011).
 */
data class SearchInput(val opened: String = "", val text: String = opened, val filter: Kind? = null) {
    /** What to search for: nothing for a single letter. */
    val query: String get() = text.trim().take(MAX_SEARCH).takeIf { it.length > 1 }.orEmpty()

    /** A filter stays when the text changes, and goes when it is cleared. */
    fun type(text: String) = copy(text = text, filter = filter.takeIf { text.isNotBlank() })

    /** The filter that is on goes off when it is pressed again. */
    fun show(kind: Kind?) = copy(filter = kind.takeIf { it != filter })

    private val filtered get() = filter != null && query.isNotEmpty()

    /** Whether [back] stays on this page. */
    val canGoBack: Boolean get() = filtered || (opened.isEmpty() && text.isNotBlank())

    /** Back leaves the filter first, however many were on before it, and then the results. */
    fun back(): SearchInput = if (filtered) copy(filter = null) else SearchInput(opened)

    fun save(): List<String> = listOf(opened, text, filter?.name.orEmpty())

    companion object {
        fun restore(saved: List<String>) = SearchInput(saved[0], saved[1], Kind.entries.find { it.name == saved[2] })
    }
}

/** What a screen reader is told once the results are there. */
fun summaryOf(query: String, filter: Kind?, counts: Map<Kind, Int>): String {
    val found = Kind.entries.filter { (filter == null || it == filter) && (counts[it] ?: 0) > 0 }
    return "${found.joinToString { Format.plural(counts.getValue(it), it.one) }.ifEmpty { "No results" }} for “$query”"
}
