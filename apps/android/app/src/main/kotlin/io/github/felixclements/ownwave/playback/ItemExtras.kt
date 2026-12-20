package io.github.felixclements.ownwave.playback

import android.os.Bundle
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.data.SongArtists

/**
 * What the phone UI needs about a queued song that Media3's metadata has no field for. It travels in
 * the item's metadata extras, so it also reaches a UI that connects while the service already plays.
 * Android Auto, the notification and the lock screen keep showing the artist text.
 */
object ItemExtras {
    private const val ARTISTS = "io.github.felixclements.ownwave.ARTISTS"
    private const val SIMILAR = "io.github.felixclements.ownwave.SIMILAR"

    fun of(artists: List<CreditedArtist>?, similar: Boolean) = Bundle().apply {
        SongArtists.encode(artists)?.let { putString(ARTISTS, it) }
        if (similar) putBoolean(SIMILAR, true)
    }

    fun artists(extras: Bundle?): List<CreditedArtist> = SongArtists.decode(extras?.getString(ARTISTS))

    fun similar(extras: Bundle?): Boolean = extras?.getBoolean(SIMILAR) ?: false
}
