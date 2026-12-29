package io.github.felixclements.ownwave.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The same cases as the server's, services/go-api-server/internal/search/search_test.go. */
class TextSearchTest {
    private class Case(val typed: String, val name: String, val rank: Int)

    private fun rank(typed: String, vararg texts: String, typos: Boolean = true) =
        TypedText(typed, typos).match(SearchText(texts[0]), texts.drop(1).map(::SearchText)).rank

    @Test
    fun `a name is found as the server finds it`() {
        val cases = listOf(
            Case("metallica", "Metallica", MatchRank.EXACT),
            Case("metal", "Metallica", MatchRank.START),
            Case("metal", "Heavy Metal", MatchRank.WORD_START),
            Case("heavy met", "The Heavy Metal Band", MatchRank.WORD_START),
            Case("metal heavy", "Heavy Metal", MatchRank.WORDS),
            Case("allica", "Metallica", MatchRank.NONE), // not the start of a word
            Case("heavy wood", "Heavy Metal", MatchRank.NONE),

            // Case and accents, as for artist names.
            Case("BEYONCE", "Beyoncé", MatchRank.EXACT),
            Case("beyoncé", "Beyonce", MatchRank.EXACT),
            Case("sigur ros", "Sigur Rós", MatchRank.EXACT),
            Case("trentemoller", "Trentemøller", MatchRank.EXACT),
            Case("mø", "MO", MatchRank.EXACT),

            // Punctuation.
            Case("dont stop", "Don't Stop", MatchRank.EXACT),
            Case("don’t stop", "Dont Stop", MatchRank.EXACT),
            Case("don't", "Don Toliver", MatchRank.NONE),
            Case("amour", "L'Amour Toujours", MatchRank.WORD_START),
            Case("blink 182", "blink-182", MatchRank.EXACT),
            Case("blink-182", "Blink 182", MatchRank.EXACT),
            Case("blink182", "blink-182", MatchRank.EXACT),
            Case("acdc", "AC/DC", MatchRank.EXACT),
            Case("ac dc", "AC/DC", MatchRank.EXACT),
            Case("rem", "R.E.M.", MatchRank.EXACT),
            Case("aha", "a-ha", MatchRank.EXACT),
            Case("simon & garfunkel", "Simon and Garfunkel", MatchRank.EXACT),
            Case("earth wind and fire", "Earth, Wind & Fire", MatchRank.EXACT),
            Case("earth fire", "Earth, Wind & Fire", MatchRank.WORDS),
            Case("florence and the machine", "Florence + the Machine", MatchRank.EXACT),
            Case("asap", "A\$AP Rocky", MatchRank.START),
            Case("a\$ap", "ASAP Rocky", MatchRank.START),
            Case("pink", "P!nk", MatchRank.EXACT),
            Case("p!nk", "P!nk", MatchRank.EXACT),
            Case("cox, carl!", "Carl Cox", MatchRank.WORDS),
            Case("!!!", "!!!", MatchRank.EXACT),
            Case("!!!", "Help!!!", MatchRank.NONE),
            Case("÷", "÷", MatchRank.EXACT),

            // Numbers and short words.
            Case("99", "99 Luftballons", MatchRank.START),
            Case("u2", "U2", MatchRank.EXACT),
            Case("u", "U2", MatchRank.START),
            Case("a", "Be a Star", MatchRank.WORD_START),

            // Other scripts.
            Case("мумий тролль", "Мумий Тролль", MatchRank.EXACT),
            Case("мум", "Мумий Тролль", MatchRank.START),
            Case("東京", "東京事変", MatchRank.START),
            Case("事変", "東京事変", MatchRank.WORD_START), // written without spaces
            Case("방탄", "방탄소년단", MatchRank.START),
            Case("σας", "ΣΑΣ", MatchRank.EXACT),

            // Typos.
            Case("metalica", "Metallica", MatchRank.TYPO),
            Case("metalic", "Metallica", MatchRank.TYPO), // not finished yet
            Case("mettalica", "Metallica", MatchRank.TYPO),
            Case("beatels", "The Beatles", MatchRank.TYPO),
            Case("nirvanna", "Nirvana", MatchRank.TYPO),
            Case("quen", "Queen", MatchRank.TYPO),
            Case("abby road", "Abbey Road", MatchRank.TYPO),
            Case("tchaikovski", "Tchaikovsky", MatchRank.TYPO),
            Case("chaikovsky", "Tchaikovsky", MatchRank.TYPO),
            Case("metalica one", "Metallica", MatchRank.NONE), // every word counts
            Case("abb", "Ab Ba", MatchRank.NONE), // under 4 letters
            Case("cot", "Cat", MatchRank.NONE),
            Case("meta", "Metz", MatchRank.TYPO),
            Case("meta", "Metropolis", MatchRank.NONE), // a short start is not guessed at
            Case("metrolico", "Metallica", MatchRank.NONE), // too far off
            Case("2001", "2011", MatchRank.NONE), // numbers are right or wrong
            Case("blink183", "blink-182", MatchRank.NONE),
        )
        assertEquals(emptyList<String>(), cases.mapNotNull { c -> rank(c.typed, c.name).takeIf { it != c.rank }?.let { "${c.typed} in ${c.name}: $it, not ${c.rank}" } })
    }

    @Test
    fun `typos count only when they are asked for`() = assertEquals(MatchRank.NONE, rank("metalica", "Metallica", typos = false))

    @Test
    fun `the words may be spread over a name and what goes with it`() {
        val song = arrayOf("One More Time", "Daft Punk", "Discovery")
        assertEquals(MatchRank.WORDS, rank("daft one more", *song))
        assertEquals(MatchRank.WORDS, rank("one more daft", *song))
        assertEquals("the artist, not the name", MatchRank.WORD_START, rank("daft punk", *song))
        assertEquals(MatchRank.WORD_START, rank("disco", *song))
        assertEquals(MatchRank.TYPO, rank("daft pnuk discovery", *song))
        assertEquals(MatchRank.NONE, rank("daft punk homework", *song))
    }

    @Test
    fun `fewer typos and whole words are closer`() {
        fun match(typed: String, name: String) = TypedText(typed, typos = true).match(SearchText(name))
        assertEquals(1, match("tchaikovski", "Tchaikovsky").edits)
        assertEquals(2, match("metalicca", "Metallica").edits)
        assertEquals(1, match("metal", "Heavy Metal").whole)
        assertEquals(0, match("metal", "Metallica").whole)
    }

    @Test
    fun `an and between two artists says that the song has both`() {
        fun rank(typed: String, isJoint: Boolean) = TypedText(typed).match(SearchText("Song"), listOf(SearchText("Virtua; Akraa")), isJoint).rank
        assertEquals(MatchRank.NONE, rank("virtua & akraa", isJoint = false))
        assertEquals(MatchRank.WORDS, rank("virtua & akraa", isJoint = true))
        assertEquals(MatchRank.WORDS, rank("virtua feat akraa", isJoint = true))
        assertEquals(MatchRank.NONE, rank("feat", isJoint = true))
    }

    @Test
    fun `odd input finds nothing and breaks nothing`() {
        for (empty in listOf("", " ", "\t\n")) assertTrue(TypedText(empty).isEmpty)
        for (odd in listOf("%", "_", "\\", "'", "\"", "\u0000", "--", "%%%")) {
            assertFalse(odd, TypedText(odd).isEmpty)
            assertEquals(odd, MatchRank.NONE, rank(odd, "Metallica", "Don't"))
        }
        assertEquals(MatchRank.NONE, rank("met%ica", "Metallica"))
        assertEquals(MatchRank.EXACT, rank("metallica\u0000", "Metallica"))
        assertEquals(MatchRank.EXACT, rank("100%", "100%"))
        assertTrue(rank("a ".repeat(5_000), "A".repeat(5_000)) <= MatchRank.NONE)
    }
}
