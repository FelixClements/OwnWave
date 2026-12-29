package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.infrastructure.Serializer
import io.github.felixclements.ownwave.api.models.Home
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The app stays installed while the server gets new versions: a Home with sections and items that this
 * app does not know must still be read, so that it can show the rest.
 */
class HomeAnswerTest {
    private val json = Serializer.kotlinxSerializationJson

    @Test fun `a home of a later server is read`() {
        val home = json.decodeFromString<Home>(
            """{"new_user":false,"later":1,"sections":[
              {"type":"section_of_later","title":"Later","subtitle":"new","items":[{"type":"item_of_later","title":"No id","colour":"red"}]},
              {"type":"genre_stations","title":"Genre stations","items":[
                {"type":"station","id":"s1","title":"Techno","genre":{"id":"techno","name":"Techno"},"station":
                  {"id":"s1","name":"Techno","shared":true,"kind":"genre","all_playlists":false,"playlist_ids":[],"genres":["techno"],
                   "main_genres":[],"enhance":false,"track_count":12,"updated_at":"2026-12-20T10:00:00Z"}}]}]}""",
        )
        assertEquals(listOf("section_of_later", "genre_stations"), home.sections.map { it.type })
        val later = home.sections[0].items.single()
        assertEquals("item_of_later", later.type)
        assertNull(later.id)
        assertNull(later.station)
        assertEquals(12, home.sections[1].items.single().station?.trackCount)
    }
}
