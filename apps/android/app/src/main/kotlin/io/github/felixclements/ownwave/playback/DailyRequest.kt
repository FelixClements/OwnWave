package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.data.Daily
import io.github.felixclements.ownwave.data.SearchText

/** A daily station, as a voice request can mean it. */
data class DailyStation(val id: String, val name: String, val type: String, /** The name of its genre, when it is known. */ val genre: String?)

/**
 * A voice request for a daily station: "play my daily mix", "play my mix", "daily mix techno" and "play
 * rediscover". The search of the server does not know which mix is the first one, and takes "my mix" for a
 * name, so the app reads these itself.
 *
 * The names are English ("Daily mix", "Rediscover"), so people say them in any language, with a word like
 * "my" of their own before it. Case, accents and punctuation do not count.
 */
class DailyRequest private constructor(val rediscover: Boolean, /** Empty for any mix. */ val genre: String) {

    /** The one that is meant, of those there are in the order of the server. */
    fun choose(from: List<DailyStation>): DailyStation? = when {
        rediscover -> from.find { it.type == Daily.REDISCOVER }
        genre.isEmpty() -> from.find { it.type == Daily.MIX }
        else -> from.find { it.type == Daily.MIX && (it.genre?.let(::keyOf) == genre || (wordsOf(it.name) - MIX_WORDS).joinToString(" ") == genre) }
    }

    companion object {
        private val STARTS = listOf(listOf("play"), listOf("start"), listOf("put", "on"), listOf("listen", "to"), listOf("please"))
        private val ENDS = listOf("on", "in", "from").flatMap { listOf(listOf(it, "ownwave"), listOf(it, "own", "wave")) } + listOf(listOf("please"))

        /** "My", "the" and "today's", also in German, French, Spanish, Italian, Dutch and Portuguese. */
        private val MY = setOf(
            "my", "the", "a", "today", "todays",
            "mein", "meine", "meinen", "der", "die", "den", "das", "heutigen",
            "mon", "ma", "mes", "le", "la", "les",
            "mi", "mis", "el", "los",
            "il", "mio", "mia", "i", "miei",
            "mijn", "de", "het",
            "o", "meu", "minha", "os", "meus",
        )
        private val MIX = setOf("mix", "mixes")
        private val MIX_WORDS = MIX + "daily"
        private val BETWEEN = setOf("of", "for", "with")

        /** Null: this is about something else. */
        fun of(query: String): DailyRequest? {
            val said = stripped(wordsOf(query)).flatMap { if (it == "dailymix") listOf("daily", "mix") else listOf(it) }
            val named = said.dropWhile { it in MY }
            return when {
                named == listOf("rediscover") || (named.size == 2 && named[0] == "rediscover" && named[1] in MIX + "station") -> DailyRequest(true, "")
                named.size == 1 && named[0] in MIX && named.size < said.size -> DailyRequest(false, "")
                "daily" in named && named.any { it in MIX } -> DailyRequest(false, (named - MIX_WORDS - BETWEEN - MY - "station").joinToString(" "))
                else -> null
            }
        }

        /** Whether [query] is exactly this [name]: something that the user called so goes first. */
        fun isNameOf(query: String, name: String): Boolean {
            val words = wordsOf(query)
            val key = keyOf(name)
            return key.isNotEmpty() && (key == words.joinToString(" ") || key == stripped(words).joinToString(" "))
        }

        private fun keyOf(text: String) = SearchText(text).key
        private fun wordsOf(text: String) = keyOf(text).split(' ').filter { it.isNotEmpty() }

        private fun stripped(words: List<String>): List<String> {
            var left = words
            while (true) {
                val start = STARTS.find { left.size > it.size && left.take(it.size) == it }
                val end = ENDS.find { left.size > it.size && left.takeLast(it.size) == it }
                left = if (start != null) left.drop(start.size) else if (end != null) left.dropLast(end.size) else return left
            }
        }
    }
}
