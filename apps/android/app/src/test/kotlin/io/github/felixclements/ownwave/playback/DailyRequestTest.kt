package io.github.felixclements.ownwave.playback

import io.github.felixclements.ownwave.data.Daily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Play my daily mix" and the like. What no daily station is meant by goes to the search, as ever. */
class DailyRequestTest {
    private val techno = DailyStation("t", "Techno daily mix", Daily.MIX, "Techno")
    private val dnb = DailyStation("d", "Drum & Bass daily mix", Daily.MIX, "Drum & Bass")
    private val hipHop = DailyStation("h", "Hip-Hop daily mix", Daily.MIX, null)
    private val rediscover = DailyStation("r", "Rediscover", Daily.REDISCOVER, null)
    private val later = DailyStation("l", "Late night", "late_night", null)
    private val all = listOf(rediscover, techno, dnb, hipHop, later)

    private fun chosen(query: String, from: List<DailyStation> = all) = DailyRequest.of(query)?.choose(from)?.id

    @Test fun `my daily mix is the first mix in the order of the server`() {
        for (query in listOf(
            "my daily mix", "daily mix", "Daily Mix", "MY DAILY MIX", "the daily mix", "my daily mixes", "daily mixes", "dailymix", "  my   daily mix ",
            "play my daily mix", "Play my daily mix on OwnWave", "play my daily mix on own wave", "put on my daily mix", "start the daily mix please",
            "my mix", "play my mix", "today's mix", "today’s daily mix",
        )) {
            assertEquals(query, "t", chosen(query))
            assertEquals(query, "d", chosen(query, listOf(dnb, techno)))
        }
    }

    @Test fun `in other languages people say the name as it is, with their own word for my`() {
        for (query in listOf("mein daily mix", "meinen Daily Mix", "den daily mix", "mon daily mix", "le daily mix", "mi daily mix", "il mio daily mix", "mijn daily mix", "o meu daily mix")) {
            assertEquals(query, "t", chosen(query))
        }
    }

    @Test fun `with a genre it is the mix of that`() {
        for (query in listOf("daily mix techno", "techno daily mix", "my daily techno mix", "my techno daily mix", "daily mix of techno", "play the Techno Daily Mix on OwnWave")) {
            assertEquals(query, "t", chosen(query, listOf(dnb, techno)))
        }
        for (query in listOf("drum & bass daily mix", "daily mix drum and bass")) assertEquals(query, "d", chosen(query))
        for (query in listOf("hip hop daily mix", "daily mix hip-hop")) assertEquals("by its name: $query", "h", chosen(query))
    }

    @Test fun `rediscover plays Rediscover`() {
        for (query in listOf("rediscover", "Rediscover", "play rediscover", "my rediscover", "rediscover mix", "play my rediscover station on OwnWave")) assertEquals(query, "r", chosen(query))
        assertNull("it is not a mix", chosen("my daily mix", listOf(rediscover, later)))
        assertNull(chosen("rediscover", listOf(techno)))
    }

    @Test fun `a genre without a mix is for the search`() {
        val request = DailyRequest.of("daily mix jazz")!!
        assertNull(request.choose(all))
        assertEquals("jazz", request.genre)
        assertEquals("", DailyRequest.of("my daily mix")!!.genre)
    }

    @Test fun `other requests are not about the daily stations`() {
        for (query in listOf("", " ", "techno", "mix", "my mixtape", "techno mix", "daily", "my techno", "Rediscover Weekly by Oxia", "daily bread", "my", "play", "!!!", "(", "remix")) {
            assertNull(query, DailyRequest.of(query))
        }
    }

    @Test fun `something of the user with exactly that name goes first`() {
        val names = listOf("My Daily Mix!", "Late")
        assertTrue(DailyRequest.isNameOf("play my daily mix", names[0]))
        assertTrue(DailyRequest.isNameOf("my daily mix on OwnWave", names[0]))
        assertTrue("of a name that starts with play", DailyRequest.isNameOf("play my daily mix", "Play my daily mix"))
        assertEquals(false, DailyRequest.isNameOf("daily mix", names[0]))
        assertEquals(false, DailyRequest.isNameOf("play", ""))
        assertEquals(false, DailyRequest.isNameOf("", ""))
    }
}
