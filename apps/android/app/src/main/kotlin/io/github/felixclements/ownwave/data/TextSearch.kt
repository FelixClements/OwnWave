package io.github.felixclements.ownwave.data

import java.text.Normalizer

// Whether a name is what the user typed, and how well it fits, as the server decides it
// (services/go-api-server/internal/search), for a search without the server. Case, accents and
// punctuation do not count: AC/DC is found as "acdc", and Don't Stop as "dont stop".

/** The ranks of the API's `match_rank`. */
object MatchRank {
    const val EXACT = 0
    const val START = 1
    const val WORD_START = 2
    const val WORDS = 3
    const val TYPO = 4
    const val NONE = 5
}

private const val MAX_WORDS = 16

/** The words that people put between the artists of a song. */
private val JOINING = setOf("and", "feat", "ft", "featuring")

/** The fewest letters of a word that may have a typo, and of one that may be unfinished as well. */
private const val MIN_TYPO = 4
private const val MIN_TYPO_START = 5
private const val MAX_TYPO_LETTERS = 32

private val MARKS = Regex("\\p{M}")
private val SPACES = Regex("\\s+")
private val QUOTES = "’‘ʼ′`´".associateWith { '\'' }

/** What Unicode takes for letters of their own, and people type without the stroke. */
private val LETTERS = mapOf('ø' to "o", 'ł' to "l", 'đ' to "d", 'ð' to "d", 'þ' to "th", 'æ' to "ae", 'œ' to "oe", 'ß' to "ss", 'ı' to "i", 'ς' to "σ")

/** Written without spaces between the words. */
private val UNSPACED = setOf(
    Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.THAI,
    Character.UnicodeScript.LAO, Character.UnicodeScript.KHMER, Character.UnicodeScript.MYANMAR,
)

private fun isWord(c: Char) = c.isLetterOrDigit() || c.category.code.startsWith("M") || c.isSurrogate()

private fun normal(text: String): String {
    val plain = text.map { QUOTES[it] ?: it }.joinToString("")
    val key = if (plain.all { it.code < 128 }) plain.lowercase() else Normalizer.normalize(plain, Normalizer.Form.NFKD).replace(MARKS, "").lowercase()
    return buildString { key.forEach { append(LETTERS[it] ?: it) } }
}

/** What stands between two spaces: "ac" and "dc" of "AC/DC", or "acdc" [joined], and the "amour" after the apostrophe of "L'Amour". */
private class Chunk(val parts: List<String>, val tail: String = "") {
    val joined = parts.joinToString("")
}

private fun chunksOf(text: String): List<Chunk> {
    val key = normal(text)
    // Such as "!!!": elsewhere punctuation does not count.
    if (key.none(::isWord)) return key.split(SPACES).filter { it.isNotEmpty() }.map { Chunk(listOf(it)) }
    return key.replace("&", " and ").split(SPACES).filter { it.isNotEmpty() }.map { chunk(if (it == "+") "and" else it) }.filter { it.parts.isNotEmpty() }
}

private fun chunk(text: String): Chunk {
    if (text.all(::isWord)) return Chunk(listOf(text))
    val spelled = String(CharArray(text.length) { i ->
        val before = text.getOrNull(i - 1)?.isLetter() == true
        val after = text.getOrNull(i + 1)?.isLetter() == true
        if (text[i] == '$' && (before || after)) 's' else if (text[i] == '!' && before && after) 'i' else text[i]
    })
    // A shorter one is an ending, as in "it's" and "we'll".
    val tail = if ('\'' in spelled) spelled.substringAfterLast('\'').trimEnd { !isWord(it) }.takeIf { it.length >= 3 && it.all(::isWord) }.orEmpty() else ""
    val parts = ArrayList<String>()
    var word = StringBuilder()
    for (c in spelled.filter { it != '\'' }) {
        if (isWord(c)) {
            word.append(c)
        } else if (word.isNotEmpty()) {
            parts += word.toString()
            word = StringBuilder()
        }
    }
    if (word.isNotEmpty()) parts += word.toString()
    return Chunk(parts, tail)
}

/** A name to search in, taken apart once. */
class SearchText(name: String) {
    private val chunks = chunksOf(name)

    /** As search compares it, which also is what to sort by. */
    val key = chunks.joinToString(" ") { it.parts.joinToString(" ") }
    internal val written = chunks.joinToString(" ") { it.joined }
    internal val words = chunks.flatMap { chunk -> chunk.parts + listOfNotNull(chunk.joined.takeIf { chunk.parts.size > 1 }, chunk.tail.takeIf { it.isNotEmpty() }) }
}

/** How well something matches as a whole. The best comes first. */
data class Match(val rank: Int, /** Letters that are wrong. */ val edits: Int = 0, /** Words found as a whole word. */ val whole: Int = 0) {
    val isNone get() = rank == MatchRank.NONE
}

/** What the user typed. The last word may be unfinished. With [typos], words that are slightly wrong count too. */
class TypedText(text: String, private val typos: Boolean = false) {
    private class Word(val text: String, val isLast: Boolean) {
        val isInside = Character.UnicodeScript.of(text.codePointAt(0)) in UNSPACED
        val mayBeTypo = text.length in MIN_TYPO..MAX_TYPO_LETTERS && text.all { it.isLetter() }
    }

    private val chunks = chunksOf(text.take(MAX_SEARCH))
    private val apart = chunks.joinToString(" ") { it.parts.joinToString(" ") }
    private val written = chunks.joinToString(" ") { it.joined }
    private val words = chunks.flatMap { it.parts }.distinct().take(MAX_WORDS).let { all -> all.mapIndexed { i, it -> Word(it, i == all.lastIndex) } }
    private val joined = chunks.filter { it.parts.size > 1 }.map { chunk -> chunk.joined to chunk.parts.fold(0) { mask, it -> mask or bitOf(it) } }
    private val all = (1 shl words.size) - 1

    val isEmpty get() = words.isEmpty()

    /** The words between artists. */
    private val joint = words.foldIndexed(0) { i, bits, it -> if (it.text in JOINING) bits or (1 shl i) else bits }

    private fun bitOf(part: String) = words.indexOfFirst { it.text == part }.let { if (it < 0) 0 else 1 shl it }

    /** What one text has of the words. */
    private inner class Look(text: SearchText) {
        var whole = 0
        var starts = 0
        val edits = IntArray(words.size)
        val rank: Int

        init {
            text.words.forEach(::look)
            rank = if (starts != all) MatchRank.NONE else minOf(rankOf(text.key), rankOf(text.written), if (chunks.size == 1) MatchRank.WORD_START else MatchRank.NONE)
        }

        private fun look(found: String) {
            words.forEachIndexed { i, word ->
                val bit = 1 shl i
                if (found.startsWith(word.text)) {
                    starts = starts or bit
                    if (found.length == word.text.length) whole = whole or bit
                } else if (word.isInside && word.text in found) {
                    starts = starts or bit
                } else if (typos && word.mayBeTypo && starts and bit == 0) {
                    val wrong = wrongLetters(word.text, word.isLast, found)
                    if (wrong > 0 && (edits[i] == 0 || wrong < edits[i])) edits[i] = wrong
                }
            }
            for ((text, mask) in joined) if (found.startsWith(text)) {
                starts = starts or mask
                if (found.length == text.length) whole = whole or mask
            }
        }
    }

    private fun rankOf(name: String): Int {
        var rank = MatchRank.NONE
        for (typed in listOf(apart, written)) when {
            name == typed -> return MatchRank.EXACT
            name.startsWith(typed) -> rank = MatchRank.START
            rank == MatchRank.NONE && " $typed" in name -> rank = MatchRank.WORD_START
        }
        return rank
    }

    /**
     * Every word has to be in the [name] of something or in what goes with it, such as the artist of a
     * song. [isJoint]: it has several artists, and "feat" and "&" between them say just that.
     */
    fun match(name: SearchText, more: List<SearchText> = emptyList(), isJoint: Boolean = false): Match {
        if (isEmpty) return Match(MatchRank.NONE)
        val named = Look(name)
        val others = more.map { Look(it) }
        val looks = others + named
        val starts = looks.fold(if (isJoint && joint != all) joint else 0) { bits, it -> bits or it.starts }
        val whole = Integer.bitCount(looks.fold(0) { bits, it -> bits or it.whole })
        val rank = minOf(named.rank, if (others.any { it.rank < MatchRank.NONE }) MatchRank.WORD_START else MatchRank.NONE)
        if (rank < MatchRank.NONE) return Match(rank, whole = whole)
        if (starts == all) return Match(MatchRank.WORDS, whole = whole)
        var edits = 0
        for (i in words.indices) if (starts and (1 shl i) == 0) edits += looks.mapNotNull { look -> look.edits[i].takeIf { it > 0 } }.minOrNull() ?: return Match(MatchRank.NONE)
        return Match(MatchRank.TYPO, edits, whole)
    }
}

/**
 * How many letters are wrong in [typed] for [found] to be it: one left out, added or replaced, or two
 * swapped. 0 for too many: more than one, or two in a word of 8 letters. An unfinished word may be the
 * start of [found], but its last letter must be right then.
 */
private fun wrongLetters(typed: String, isLast: Boolean, found: String): Int {
    val n = typed.length
    val most = if (n >= 2 * MIN_TYPO) 2 else 1
    val start = isLast && n >= MIN_TYPO_START
    if (found.length < MIN_TYPO || found.length < n - most || (!start && found.length > n + most)) return 0
    var before = IntArray(n + 1)
    var last = IntArray(n + 1) { it }
    var row = IntArray(n + 1)
    var best = most + 1
    found.forEachIndexed { at, c ->
        row[0] = at + 1
        for (j in 1..n) {
            var wrong = minOf(last[j] + 1, row[j - 1] + 1, last[j - 1] + if (typed[j - 1] == c) 0 else 1)
            if (at > 0 && j > 1 && typed[j - 1] == found[at - 1] && typed[j - 2] == c) wrong = minOf(wrong, before[j - 2] + 1)
            row[j] = wrong
        }
        if (at == found.lastIndex || (start && typed[n - 1] == c)) best = minOf(best, row[n])
        val old = before
        before = last
        last = row
        row = old
    }
    return if (best > most) 0 else best
}
