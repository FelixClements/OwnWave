package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.AddToPersonalPlaylist200Response
import io.github.felixclements.ownwave.api.models.AddToPersonalPlaylist200ResponseAddedInner
import io.github.felixclements.ownwave.api.models.GetPersonalPlaylist200Response
import io.github.felixclements.ownwave.api.models.PersonalPlaylist
import io.github.felixclements.ownwave.api.models.PersonalPlaylistEntry
import io.github.felixclements.ownwave.api.models.PersonalPlaylistSongs
import io.github.felixclements.ownwave.api.models.RemoveFromPersonalPlaylist200Response
import io.github.felixclements.ownwave.api.models.Track
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** One user's personal playlists on a fake server, with the rules of the real one (apps/web/src/test-playlist.ts). */
class FakePlaylists {
    data class Entry(val id: String, val track: String)

    /** A request: what it asks for, and its body. */
    data class Call(val kind: String, val ids: List<String> = emptyList(), val place: Place = Place(), val text: String = "")

    private class Kept(var name: String, var entries: List<Entry>, var used: Int, var revision: Int = 0)

    private val all = LinkedHashMap<String, Kept>()
    private var count = 0
    private var clock = 0

    val calls = mutableListOf<Call>()
    val sent get() = calls.filter { it.kind != "read" }

    /** "offset,limit" of each request for songs. */
    val reads get() = calls.filter { it.kind == "read" }.map { it.text }

    /** The next change is answered with this status, and does nothing. */
    var refuse: Int? = null

    /** The next change is done, but its answer gets lost. */
    var lose = false

    /** Runs before each request is answered; true for a change. */
    var before: suspend (change: Boolean) -> Unit = {}

    /** Runs before an answer to something else than a change is on its way. */
    var after: suspend () -> Unit = {}

    /** A server from before issue #187 does not say which version was there before a change. */
    var old = false

    /** Makes a playlist with entries e1, e2, … of these songs. */
    fun make(id: String, name: String, vararg tracks: String) {
        all[id] = Kept(name, tracks.map { Entry("e${++count}", it) }, ++clock)
    }

    /** What another device does. */
    fun edit(id: String, change: (List<Entry>) -> List<Entry>) = of(id).let {
        it.entries = change(it.entries)
        it.revision++
        Unit
    }

    /** A file leaves the library, which writes nothing to the playlists it was on. */
    fun forget(track: String) = all.values.forEach { p -> p.entries = p.entries.filter { it.track != track } }

    fun drop(id: String) {
        all.remove(id)
    }

    fun has(id: String) = id in all

    fun tracks(id: String) = of(id).entries.map { it.track }

    fun entries(id: String) = of(id).entries.map { it.id }

    fun names() = list().map { it.name }

    private fun of(id: String) = all[id] ?: refused(404)

    private fun refused(status: Int): Nothing = throw ApiException(
        when (status) {
            400 -> "name must be 1 to 100 characters"
            404 -> "Not found."
            409 -> "the playlist has changed; read it again"
            503 -> "the library is being scanned; try again in a minute"
            else -> "The server had a problem (HTTP $status)."
        },
        status,
    )

    private fun meta(id: String): PersonalPlaylist {
        val p = of(id)
        val time = OffsetDateTime.of(2026, 12, 27, 0, 0, 0, 0, ZoneOffset.UTC).plusSeconds(p.used.toLong())
        return PersonalPlaylist(id, p.name, p.entries.size, p.entries.size * 321.0, time, time, time, "${p.revision}-${p.entries.size}")
    }

    private fun list() = all.keys.map(::meta).sortedByDescending { it.lastUsedAt }

    private fun answer(id: String, previous: String? = null) = meta(id).let { if (old) it else it.copy(previousVersion = previous ?: it.version) }

    /** [more]: how many entries it has more. The version before follows from that, as on the server. */
    private fun changed(id: String, more: Int = 0): PersonalPlaylist {
        val p = of(id)
        return answer(id, "${p.revision++}-${p.entries.size - more}")
    }

    private suspend fun <T> on(call: Call, block: () -> T): Result<T> = try {
        calls += call
        val change = call.kind !in setOf("read", "list")
        before(change)
        val refuse = refuse
        val lose = lose
        if (change) {
            this.refuse = null
            this.lose = false
        }
        if (change && refuse != null) refused(refuse)
        val answer = block()
        if (change && lose) refused(502)
        if (!change) after()
        Result.success(answer)
    } catch (e: ApiException) {
        Result.failure(e)
    }

    private fun placeIn(entries: List<Entry>, place: Place): Int? =
        if (place.first) 0 else entries.indexOfFirst { it.id == place.after }.let { if (it < 0) null else it + 1 }

    val requests = object : PersonalPlaylistsRequests {
        override suspend fun list() = on(Call("list")) { this@FakePlaylists.list() }

        override suspend fun create(name: String) = on(Call("create", text = name)) {
            if (name.length > 100) refused(400)
            val id = "n${++count}"
            make(id, name.trim())
            meta(id)
        }

        override fun of(id: String) = this@FakePlaylists.requestsOf(id)
    }

    fun requestsOf(id: String) = object : PlaylistRequests {
        override suspend fun read(offset: Int, limit: Int) = on(Call("read", text = "$offset,$limit")) {
            val time = OffsetDateTime.of(2026, 12, 27, 0, 0, 0, 0, ZoneOffset.UTC)
            GetPersonalPlaylist200Response(
                meta(id),
                of(id).entries.drop(offset).take(limit).map { PersonalPlaylistEntry(it.id, time, Track(it.track, "Title ${it.track}", "Oxia", durationSeconds = 321.0)) },
            )
        }

        override suspend fun add(trackIds: List<String>, place: Place, allowDuplicates: Boolean) = on(Call("add", trackIds, place, if (allowDuplicates) "again" else "")) {
            val p = of(id)
            val there = if (allowDuplicates) mutableSetOf() else p.entries.mapTo(mutableSetOf()) { it.track }
            val added = mutableListOf<Entry>()
            val alreadyThere = mutableListOf<String>()
            val missing = mutableListOf<String>()
            for (track in trackIds) when {
                track.startsWith("gone") -> missing += track
                track in there -> alreadyThere += track
                else -> {
                    if (!allowDuplicates) there += track
                    added += Entry("e${++count}", track)
                }
            }
            val at = placeIn(p.entries, place) ?: p.entries.size
            p.entries = p.entries.take(at) + added + p.entries.drop(at)
            if (added.isNotEmpty()) p.used = ++clock
            AddToPersonalPlaylist200Response(
                if (added.isEmpty()) answer(id) else changed(id, added.size),
                added.map { AddToPersonalPlaylist200ResponseAddedInner(it.id, it.track) },
                alreadyThere,
                missing,
            )
        }

        override suspend fun remove(entryIds: List<String>) = on(Call("remove", entryIds)) {
            val p = of(id)
            val removed = mutableListOf<PersonalPlaylistSongs>()
            p.entries.forEachIndexed { i, e ->
                if (e.id !in entryIds) return@forEachIndexed
                val before = p.entries.getOrNull(i - 1)?.id
                if (before != null && before in entryIds) {
                    removed[removed.lastIndex] = removed.last().let { it.copy(trackIds = it.trackIds + e.track) }
                } else {
                    removed += PersonalPlaylistSongs(listOf(e.track), before, if (before == null) true else null)
                }
            }
            val count = p.entries.size
            p.entries = p.entries.filter { it.id !in entryIds }
            RemoveFromPersonalPlaylist200Response(if (removed.isEmpty()) answer(id) else changed(id, p.entries.size - count), removed)
        }

        override suspend fun move(entryId: String, place: Place) = on(Call("move", listOf(entryId), place)) {
            val p = of(id)
            val entry = p.entries.find { it.id == entryId } ?: refused(404)
            val others = p.entries - entry
            val at = placeIn(others, place) ?: refused(409)
            p.entries = others.take(at) + entry + others.drop(at)
            changed(id)
        }

        override suspend fun rename(name: String) = on(Call("rename", text = name)) {
            if (name.length > 100) refused(400)
            of(id).name = name.trim()
            answer(id)
        }

        override suspend fun delete(): Result<Unit> = on(Call("delete")) {
            of(id)
            drop(id)
        }
    }
}
