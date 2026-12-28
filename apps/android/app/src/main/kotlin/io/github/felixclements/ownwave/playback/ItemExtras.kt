package io.github.felixclements.ownwave.playback

import android.os.Bundle
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.data.QueueJson
import io.github.felixclements.ownwave.data.SongArtists

/**
 * What the phone UI needs about a queued song that Media3's metadata has no field for. It travels in
 * the item's metadata extras, so it also reaches a UI that connects while the service already plays.
 * Android Auto, the notification and the lock screen keep showing the artist text.
 */
object ItemExtras {
    private const val ARTISTS = "io.github.felixclements.ownwave.ARTISTS"
    private const val SIMILAR = "io.github.felixclements.ownwave.SIMILAR"
    private const val LIKED = "io.github.felixclements.ownwave.LIKED"
    private const val RELEASE = "io.github.felixclements.ownwave.RELEASE"
    private const val FROM = "io.github.felixclements.ownwave.FROM"

    /** [from] is for a song the user queued, what they queued it from, and for a similar song after a list. */
    fun of(artists: List<CreditedArtist>?, similar: Boolean, liked: Boolean = false, releaseId: String? = null, from: Source? = null) = Bundle().apply {
        SongArtists.encode(artists)?.let { putString(ARTISTS, it) }
        if (similar) putBoolean(SIMILAR, true)
        if (liked) putBoolean(LIKED, true)
        if (releaseId != null) putString(RELEASE, releaseId)
        if (from != null) putString(FROM, QueueJson.encode(from))
    }

    fun artists(extras: Bundle?): List<CreditedArtist> = SongArtists.decode(extras?.getString(ARTISTS))

    /** What the server said when the song was loaded. The user may have changed it since. */
    fun liked(extras: Bundle?): Boolean = extras?.getBoolean(LIKED) ?: false

    fun releaseId(extras: Bundle?): String? = extras?.getString(RELEASE)

    fun from(extras: Bundle?): Source? = QueueJson.decodeSource(extras?.getString(FROM))

    fun similar(extras: Bundle?): Boolean = extras?.getBoolean(SIMILAR) ?: false
}
