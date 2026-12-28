package io.github.felixclements.ownwave.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.playback.ListQueue
import io.github.felixclements.ownwave.playback.PlaybackQueue
import io.github.felixclements.ownwave.playback.Queued
import io.github.felixclements.ownwave.playback.Repeat
import io.github.felixclements.ownwave.playback.Song
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.flow.first

/**
 * Where playback stopped: the station or list, the track that was playing and how far into it. One of
 * [stationId] and [list] is set, or none while a song plays that was queued in an empty player.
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
    /** Set when the user had queued the track: which one it is, and what they queued it from. */
    val key: String? = null,
    val from: Source? = null,
    /** Of a queued track. The others get theirs with the songs of the source. */
    val liked: Boolean = false,
    /** The release the track is on; null when it has none, or was saved by an app from before releases. */
    val releaseId: String? = null,
    /** The last songs of a list that counted as played, for what follows it. */
    val counted: List<String> = emptyList(),
    /** The similar songs that follow the list, as far as they are known. */
    val follow: SimilarSongs? = null,
    /** Set when the list is over and similar songs play. Then the rest is where the list was, which an older app goes on with. */
    val beyond: Beyond? = null,
) {
    /** The similar song that plays, unless the user had queued another. */
    private val similarSong: Song? get() = beyond?.song.takeIf { key == null }

    /** What the track counts as played from. */
    val playedFrom: Source
        get() = from ?: follow?.source?.takeIf { similarSong != null } ?: list?.source ?: Source.station(stationId.orEmpty())

    /** How far the song that plays is. */
    val startMs: Long get() = beyond?.takeIf { similarSong != null }?.positionMs ?: positionMs

    fun song() = similarSong ?: Song(
        trackId, title.orEmpty(), artist, album, durationMs, artists, liked, similar = similar,
        row = if (key == null) list?.row ?: trackId else trackId, key = key, releaseId = releaseId,
    )
}

/**
 * Where a list was. Only what finds the place again: the songs are read from the server when it
 * resumes, so this stays small for a list of any length.
 */
data class ListPoint(
    val source: Source,
    /** The row that was playing, or that the list was at while a queued song played, and the place it had: "" and -1 before the first one. */
    val row: String,
    val place: Int,
    /** The row the user picked, if any. */
    val began: String? = null,
    /** What the order was shuffled with, see [ListQueue]. */
    val seed: Long? = null,
    /** The row that played when it was shuffled, if it was not from the start. */
    val mixed: ListQueue.Mark? = null,
    /** It has ended and waits at its first song, see [PlaybackQueue.over]. */
    val over: Boolean = false,
)

/** Where the similar songs after a list are: at this one, or before the first without one. */
data class Beyond(val song: Song?, val positionMs: Long = 0)

/** Songs that follow a list. The [id] tells whether they belong to a [ResumePoint], because they are in the other file. */
data class SimilarSongs(val id: String, val source: Source, val songs: List<Song>)

/** The queued songs that are still to come, and repeat. And the similar songs, which change as seldom. */
data class SavedQueue(val queued: List<Queued> = emptyList(), val repeat: Repeat = Repeat.OFF, val similar: SimilarSongs? = null)

/**
 * The last [ResumePoint], saved on every track change and pause, so Android Auto, Bluetooth and the
 * system media controls can resume after the app was stopped. The [SavedQueue] is in a file of its own:
 * each save writes a whole file, and the position is saved every few seconds. Cleared on sign-out.
 */
class ResumeStore(private val dataStore: DataStore<Preferences>, private val queueStore: DataStore<Preferences> = dataStore) {

    /** Without the song of the [ResumePoint], if that was saved last: it plays, so it is not to come. */
    suspend fun loadQueue(): SavedQueue {
        val playing = load()?.key
        val prefs = queueStore.data.first()
        return SavedQueue(
            queued = QueueJson.decodeList(prefs[QUEUED]).filter { it.song.key != null && it.key != playing },
            repeat = Repeat.entries.find { it.name == prefs[REPEAT] } ?: Repeat.OFF,
            similar = QueueJson.decodeSimilar(prefs[FOLLOW]),
        )
    }

    suspend fun saveQueue(queue: SavedQueue) {
        queueStore.edit {
            it[QUEUED] = QueueJson.encode(queue.queued)
            it[REPEAT] = queue.repeat.name
            it.setOrRemove(FOLLOW, queue.similar?.let(QueueJson::encode))
        }
    }

    suspend fun load(): ResumePoint? {
        val prefs = dataStore.data.first()
        // The station goes first: an app from before lists does not remove the list when it saves one.
        val station = prefs[STATION]
        val list = if (station == null) loadList(prefs) else null
        val trackId = prefs[TRACK] ?: return null
        // An app from before queued songs leaves these when it saves another song.
        val key = prefs[QUEUED_KEY]?.takeIf { prefs[QUEUED_TRACK] == trackId }
        val from = key?.let { QueueJson.decodeSource(prefs[QUEUED_FROM]) }
        if (station == null && list == null && from == null) return null
        val point = ResumePoint(
            stationId = station,
            trackId = trackId,
            title = prefs[TITLE],
            artist = prefs[ARTIST],
            album = prefs[ALBUM],
            durationMs = prefs[DURATION],
            positionMs = prefs[POSITION] ?: 0L,
            artists = SongArtists.decode(prefs[ARTISTS]),
            similar = prefs[SIMILAR] ?: false,
            list = list,
            key = key.takeIf { from != null },
            from = from,
            liked = from != null && prefs[QUEUED_LIKED] == true,
            // For this track: an app from before releases leaves it when it saves another song.
            releaseId = prefs[RELEASE]?.substringAfter("$trackId ", "")?.ifEmpty { null },
        )
        return QueueJson.decodeAfter(prefs[AFTER], point.state(), point, QueueJson.decodeSimilar(queueStore.data.first()[FOLLOW]))
    }

    /** Which song of which list it is. */
    private fun ResumePoint.state() = listOf(trackId, list?.source?.type, list?.source?.id, list?.row, key).joinToString(" ")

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
        // For this seed: an app from before this leaves it when it shuffles another list.
        mixed = prefs[LIST_MIXED]?.split(' ', limit = 3)?.takeIf { it.size == 3 && it[0] == prefs[LIST_SEED]?.toString() }
            ?.let { (_, place, row) -> place.toIntOrNull()?.let { ListQueue.Mark(row, it) } },
        // For this row and its start: an app from before this leaves it when it plays on.
        over = prefs[LIST_OVER] != null && prefs[LIST_OVER] == prefs[LIST_ROW] && prefs[POSITION] == 0L,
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
            it.setOrRemove(RELEASE, point.releaseId?.let { id -> "${point.trackId} $id" })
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
            it.setOrRemove(LIST_MIXED, list?.mixed?.let { mark -> "${list.seed} ${mark.place} ${mark.row}" })
            it.setOrRemove(LIST_OVER, list?.row?.takeIf { list.over })
            it.setOrRemove(QUEUED_KEY, point.key)
            it.setOrRemove(QUEUED_TRACK, point.trackId.takeIf { point.key != null })
            it.setOrRemove(QUEUED_FROM, point.from?.let(QueueJson::encode))
            it.setOrRemove(QUEUED_LIKED, point.liked.takeIf { point.key != null })
            it.setOrRemove(AFTER, if (list == null) null else QueueJson.encodeAfter(point, point.state()))
        }
    }

    suspend fun clear() {
        dataStore.edit { it.clear() }
        queueStore.edit { it.clear() }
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
        val RELEASE = stringPreferencesKey("release")
        val LIST_TYPE = stringPreferencesKey("list_type")
        val LIST_ID = stringPreferencesKey("list_id")
        val LIST_NAME = stringPreferencesKey("list_name")
        val LIST_QUERY = stringPreferencesKey("list_query")
        val LIST_RECENT = booleanPreferencesKey("list_recent")
        val LIST_ROW = stringPreferencesKey("list_row")
        val LIST_PLACE = intPreferencesKey("list_place")
        val LIST_BEGAN = stringPreferencesKey("list_began")
        val LIST_SEED = longPreferencesKey("list_seed")
        val LIST_MIXED = stringPreferencesKey("list_mixed")
        val LIST_OVER = stringPreferencesKey("list_over")
        val QUEUED_KEY = stringPreferencesKey("queued_key")
        val QUEUED_TRACK = stringPreferencesKey("queued_track")
        val QUEUED_FROM = stringPreferencesKey("queued_from")
        val QUEUED_LIKED = booleanPreferencesKey("queued_liked")
        val AFTER = stringPreferencesKey("after")

        // In the file of the queue.
        val QUEUED = stringPreferencesKey("queued")
        val REPEAT = stringPreferencesKey("repeat")
        val FOLLOW = stringPreferencesKey("follow")
    }
}
