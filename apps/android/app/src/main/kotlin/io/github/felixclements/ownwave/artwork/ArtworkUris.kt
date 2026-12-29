package io.github.felixclements.ownwave.artwork

import io.github.felixclements.ownwave.playback.ControllerAccess
import java.time.LocalDate

/**
 * Cover URIs that Android Auto (and the notification) can load without the Bearer token.
 *
 * `content://<AUTHORITY>/<kind>/<id>` maps one to one to the server's `api/<kind>/<id>/cover`, where
 * kind is one of [KINDS]. [ArtworkProvider] serves them. Anything else is refused, so the provider can
 * never be used to read other server paths.
 */
object ArtworkUris {
    const val AUTHORITY = "io.github.felixclements.ownwave.artwork"

    private const val PERSONAL = "personal-playlists"
    private val KINDS = setOf("stations", "playlists", "tracks", "releases", PERSONAL)
    private val ID = Regex("[A-Za-z0-9_-]{1,64}")
    private val VERSION = Regex("[A-Za-z0-9._-]{1,64}")
    private val SERVER_PATH = Regex("/?api/([a-z]+)/([^/]+)/cover")

    /** The cover of a daily station is another one every [day]. */
    fun station(id: String, day: LocalDate? = null): String? = of("stations", id)?.let { uri -> day?.let { "$uri?v=$it" } ?: uri }

    fun track(id: String): String? = of("tracks", id)

    fun release(id: String): String? = of("releases", id)

    /** With the [version] in the address, a change of the playlist gives it another cover. */
    fun personalPlaylist(id: String, version: String?): String? =
        of(PERSONAL, id)?.let { uri -> version(version)?.let { "$uri?v=$it" } ?: uri }

    /** A version that may go to the server, or null. */
    fun version(text: String?): String? = text?.takeIf(VERSION::matches)

    /**
     * Whether [caller] may read this cover. The id of a playlist is in the media ids of its songs, which
     * any media controller sees, and its cover shows what is on it. So that is for the app and the car.
     */
    fun mayRead(segments: List<String>, caller: String?, ownPackage: String): Boolean =
        segments.firstOrNull() != PERSONAL || caller == ownPackage || caller in ControllerAccess.CAR_PACKAGES

    /** The content URI for a server-relative `artwork_url` such as `/api/stations/<id>/cover`, or null. */
    fun fromServerPath(path: String?): String? {
        val match = path?.let(SERVER_PATH::matchEntire) ?: return null
        return of(match.groupValues[1], match.groupValues[2])
    }

    /** The server path to fetch for a content URI's path segments (`[kind, id]`), or null if not allowed. */
    fun serverPath(segments: List<String>): String? {
        if (segments.size != 2) return null
        val (kind, id) = segments
        return if (allowed(kind, id)) "api/$kind/$id/cover" else null
    }

    private fun of(kind: String, id: String): String? =
        if (allowed(kind, id)) "content://$AUTHORITY/$kind/$id" else null

    private fun allowed(kind: String, id: String) = kind in KINDS && ID.matches(id)
}
