package io.github.felixclements.ownwave.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cases of `names.test.ts` of the web app. */
class NamesTest {
    private fun found(filter: String, vararg texts: String?) = textFilter(filter)(searchable(*texts))

    @Test fun `a text filter finds words and parts of words, in any order and however they are written`() {
        val cases = listOf(
            "BEYONCE" to listOf("Beyoncé"),
            "beyoncé" to listOf("Beyonce"),
            "don’t" to listOf("Don't Stop"),
            "ac/dc" to listOf("AC/DC"),
            "ac dc" to listOf("AC/DC"),
            "arbo" to listOf("Harbour"), // a part of a word
            "oxia first" to listOf("First", "Oxia"), // in any order, over both
            "first ox" to listOf("First", "Oxia"),
            "  " to listOf("Anything"),
            "" to listOf("Anything"),
            "!!!" to listOf("!!!"),
            "(" to listOf("Mix (2)"),
            "النور" to listOf("فرقة النور"),
        )
        for ((filter, texts) in cases) assertTrue(filter, found(filter, *texts.toTypedArray()))
    }

    @Test fun `a text filter needs every word, and signs only when nothing else was typed`() {
        val cases = listOf(
            "oxia second" to listOf("First", "Oxia"),
            "!!!" to listOf("First"),
            ".*" to listOf("First"),
            "oxia" to listOf("First", null),
        )
        for ((filter, texts) in cases) assertFalse(filter, found(filter, *texts.toTypedArray()))
    }

    private fun sorted(vararg names: String) = sortedByName(names.toList(), { it })

    @Test fun `sorting does not mind case and accents, and has numbers in order`() {
        assertEquals(listOf("Apple", "eko", "Élan", "Vol 2", "vol 10", "zoo"), sorted("vol 10", "Élan", "zoo", "Vol 2", "eko", "Apple"))
        assertEquals(listOf("7", "07 Days", "99", "A2", "a10", "Vol 9", "Vol 12345678901234567890"), sorted("Vol 12345678901234567890", "a10", "99", "A2", "Vol 9", "7", "07 Days"))
    }

    @Test fun `sorting passes over a first “The” and signs, but not when that is the whole name`() {
        assertEquals(
            listOf("Air", "“Bad” Company", "The Beatles", "Can", "The The", "The", "Theodor", "The Zombies"),
            sorted("The Zombies", "The Beatles", "Air", "“Bad” Company", "The The", "Theodor", "The", "Can"),
        )
    }

    @Test fun `a shorter word goes before a longer one, whatever follows it`() {
        assertEquals(listOf("Air Zoo", "Airbag"), sorted("Airbag", "Air Zoo"))
    }

    @Test fun `sorting has something for names of signs only, and keeps the order of equal names`() {
        assertEquals(listOf("!!!", "a", "b"), sorted("b", "!!!", "a"))
        data class Hit(val n: String, val by: String? = null, val second: Boolean = false)
        val hits = listOf(Hit("Hits", "Zoe"), Hit("Hits", "Abe"), Hit("hits", "Abe", second = true), Hit("Hits"))
        assertEquals(listOf(hits[3], hits[1], hits[2], hits[0]), sortedByName(hits, { it.n }, { it.by }))
    }

    @Test fun `sorting has a place for every script`() {
        val names = listOf("Молчат Дома", "فيروز", "坂本", "Zoe", "", "42", "ß", "…")
        assertEquals(names.toSet(), sorted(*names.toTypedArray()).toSet())
        assertTrue(sorted(*names.toTypedArray()).let { it.indexOf("42") < it.indexOf("Zoe") && it.indexOf("Zoe") < it.indexOf("فيروز") })
    }
}
