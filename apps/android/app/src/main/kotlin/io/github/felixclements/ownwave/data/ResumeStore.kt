package io.github.felixclements.ownwave.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.flow.first

/**
 * Where playback stopped: the station or list, the track that was playing and how far into it. One of
 * [stationId] and [list] is set.
 */
data class ResumePoint(
    val stationId: String?,
    val trackId: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    val durationMs: Long?,
    val positionMs: Long,
    /** The credited artists; empty when not known, or saved by an app from before artist links. */
    val artists: List<CreditedArtist> = emptyList(),
    /** A similar song of an artist station. */
    val similar: Boolean = false,
    val list: ListPoint? = null,
)

/**
 * Where a list was. Only what finds the place again: the songs are read from the server when it
 * resumes, so this stays small for a list of any length.
 */
data class ListPoint(
    val source: Source,
    /** The row that was playing, and the place it had in the list. */
    val row: String,
    val place: Int,
    /** The row the user picked, if any. */
    val began: String? = null,
    /** What the order was shuffled with, see [io.github.felixclements.ownwave.playback.ListQueue]. */
    val seed: Long? = null,
)

/**
 * The last [ResumePoint], saved on every track change and pause, so Android Auto, Bluetooth and the
 * system media controls can resume after the app was stopped. Cleared on sign-out.
 */
class ResumeStore(private val dataStore: DataStore<Preferences>) {

    suspend fun load(): ResumePoint? {
        val prefs = dataStore.data.first()
        // The station goes first: an app from before lists does not remove the list when it saves one.
        val station = prefs[STATION]
        val list = if (station == null) loadList(prefs) ?: return null else null
        return ResumePoint(
            stationId = station,
            trackId = prefs[TRACK] ?: return null,
            title = prefs[TITLE],
            artist = prefs[ARTIST],
            album = prefs[ALBUM],
            durationMs = prefs[DURATION],
            positionMs = prefs[POSITION] ?: 0L,
            artists = SongArtists.decode(prefs[ARTISTS]),
            similar = prefs[SIMILAR] ?: false,
            list = list,
        )
    }

    private fun loadList(prefs: Preferences): ListPoint? = ListPoint(
        source = Source(
            type = prefs[LIST_TYPE]?.takeIf { it in Source.LISTS } ?: return null,
            id = prefs[LIST_ID],
            name = prefs[LIST_NAME].orEmpty(),
            query = prefs[LIST_QUERY].orEmpty(),
            recent = prefs[LIST_RECENT] ?: false,
        ),
        row = prefs[LIST_ROW] ?: return null,
        place = prefs[LIST_PLACE] ?: 0,
        began = prefs[LIST_BEGAN],
        seed = prefs[LIST_SEED],
    )

    /** An app from before lists reads the station first, and finds nothing to resume without one. */

    suspend fun save(point: ResumePoint) {
        dataStore.edit {
            it.setOrRemove(STATION, point.stationId)
            it[TRACK] = point.trackId
            it.setOrRemove(TITLE, point.title)
            it.setOrRemove(ARTIST, point.artist)
            it.setOrRemove(ALBUM, point.album)
            it.setOrRemove(DURATION, point.durationMs)
            it[POSITION] = point.positionMs
            it.setOrRemove(ARTISTS, SongArtists.encode(point.artists))
            it[SIMILAR] = point.similar
            val list = point.list
            it.setOrRemove(LIST_TYPE, list?.source?.type)
            it.setOrRemove(LIST_ID, list?.source?.id)
            it.setOrRemove(LIST_NAME, list?.source?.name)
            it.setOrRemove(LIST_QUERY, list?.source?.query)
            it.setOrRemove(LIST_RECENT, list?.source?.recent)
            it.setOrRemove(LIST_ROW, list?.row)
            it.setOrRemove(LIST_PLACE, list?.place)
            it.setOrRemove(LIST_BEGAN, list?.began)
            it.setOrRemove(LIST_SEED, list?.seed)
        }
    }

    suspend fun clear() {
        dataStore.edit { it.clear() }
    }

    private fun <T> androidx.datastore.preferences.core.MutablePreferences.setOrRemove(key: Preferences.Key<T>, value: T?) {
        if (value == null) remove(key) else set(key, value)
    }

    private companion object {
        val STATION = stringPreferencesKey("station")
        val TRACK = stringPreferencesKey("track")
        val TITLE = stringPreferencesKey("title")
        val ARTIST = stringPreferencesKey("artist")
        val ALBUM = stringPreferencesKey("album")
        val DURATION = longPreferencesKey("duration_ms")
        val POSITION = longPreferencesKey("position_ms")
        val ARTISTS = stringPreferencesKey("artists")
        val SIMILAR = booleanPreferencesKey("similar")
        val LIST_TYPE = stringPreferencesKey("list_type")
        val LIST_ID = stringPreferencesKey("list_id")
        val LIST_NAME = stringPreferencesKey("list_name")
        val LIST_QUERY = stringPreferencesKey("list_query")
        val LIST_RECENT = booleanPreferencesKey("list_recent")
        val LIST_ROW = stringPreferencesKey("list_row")
        val LIST_PLACE = intPreferencesKey("list_place")
        val LIST_BEGAN = stringPreferencesKey("list_began")
        val LIST_SEED = longPreferencesKey("list_seed")
    }
}
