package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.infrastructure.Serializer
import io.github.felixclements.ownwave.api.models.CreditedArtist
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer

/** A song's credited artists as one string, for the places that keep no objects: the player's items and the resume point. */
object SongArtists {
    private val serializer = ListSerializer(CreditedArtist.serializer())

    /** Null when the song's artists are not known. */
    fun encode(artists: List<CreditedArtist>?): String? =
        artists?.takeIf { it.isNotEmpty() }?.let { Serializer.kotlinxSerializationJson.encodeToString(serializer, it) }

    /** Empty for anything unreadable: then the plain artist text is shown. */
    fun decode(text: String?): List<CreditedArtist> = try {
        text?.let { Serializer.kotlinxSerializationJson.decodeFromString(serializer, it) }.orEmpty()
    } catch (_: SerializationException) {
        emptyList()
    }
}
