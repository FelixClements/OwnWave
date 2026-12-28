package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.ArtistPage
import io.github.felixclements.ownwave.api.models.ArtistRelease
import io.github.felixclements.ownwave.api.models.CreditedArtist
import io.github.felixclements.ownwave.api.models.FollowedArtist
import io.github.felixclements.ownwave.api.models.ReleasePage
import io.github.felixclements.ownwave.api.models.SavedRelease
import io.github.felixclements.ownwave.api.models.Track
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** What one user saved and follows on a fake server, with the rules of the real one. */
class FakeYourMusic {
    class Release(val title: String, val songs: List<String>, val artist: String? = "oxia")

    /** The library: releases by id, and the names and numbers of songs of its artists. */
    val library = LinkedHashMap<String, Release>()
    val people = LinkedHashMap<String, Pair<String, Int>>()

    /** Ids of what is on, with the time it was turned on. */
    val saved = LinkedHashMap<String, Int>()
    val followed = LinkedHashMap<String, Int>()
    private val moved = HashMap<String, String>()
    private var clock = 0

    /** Every request, as "save r1", "unsave r1", "releases", "artist oxia". */
    val calls = mutableListOf<String>()
    val sent get() = calls.filter { it.substringBefore(' ') in setOf("save", "unsave", "follow", "unfollow") }

    /** Runs when a request arrives, and before its answer leaves with what was true then. */
    var before: suspend (call: String) -> Unit = {}
    var after: suspend (call: String) -> Unit = {}

    /** What the next requests of this kind fail with, before they do anything. */
    var refuse: (call: String) -> Exception? = { null }

    /** The next change is done, but its answer gets lost. */
    var lose = false

    fun add(id: String, title: String = "Title $id", songs: List<String> = listOf("$id-1", "$id-2"), artist: String? = "oxia") {
        library[id] = Release(title, songs, artist)
    }

    fun artist(id: String, name: String = "Name $id", songs: Int = 3) {
        people[id] = name to songs
    }

    /** A scan makes a release again, with another id. */
    fun move(old: String, new: String, title: String = library.getValue(old).title) {
        val was = library.remove(old)!!
        library[new] = Release(title, was.songs, was.artist)
        saved.remove(old)?.let { saved[new] = it }
        moved[old] = new
    }

    private fun time(n: Int) = OffsetDateTime.of(2026, 12, 27, 10, 0, 0, 0, ZoneOffset.UTC).plusSeconds(n.toLong())

    private suspend fun <T> answer(call: String, change: Boolean = false, block: () -> T): Result<T> {
        calls += call
        before(call)
        refuse(call)?.let { return Result.failure(it) }
        val answer = runCatching(block)
        if (change && lose) {
            lose = false
            return Result.failure(ApiException("timeout"))
        }
        after(call)
        return answer
    }

    fun page(id: String): ReleasePage {
        val r = library[id] ?: throw ApiException("Not found.", 404)
        return ReleasePage(id, r.title, isCompilation = false, r.songs.size, 60.0, r.songs.map { track(it, r) }, saved = id in saved)
    }

    private fun track(id: String, r: Release) = Track(id, "Song $id", artists = listOfNotNull(r.artist?.let { CreditedArtist(it, it) }))

    val requests = object : YourMusicRequests {
        override suspend fun releases() = answer("releases") {
            saved.entries.sortedByDescending { it.value }.mapNotNull { (id, at) ->
                library[id]?.let { SavedRelease(id, it.title, it.songs.size, time(at), albumArtist = it.artist) }
            }
        }

        override suspend fun artists() = answer("artists") {
            followed.entries.sortedByDescending { it.value }.map { (id, at) -> people.getValue(id).let { FollowedArtist(id, it.first, it.second, time(at)) } }
        }

        override suspend fun save(id: String, on: Boolean) = answer(if (on) "save $id" else "unsave $id", change = true) {
            if (on) {
                if (id !in library) throw ApiException("Not found.", 404)
                saved.getOrPut(id) { ++clock }
            } else {
                saved.remove(moved[id] ?: id) // the real one knows old ids here too
            }
            Unit
        }

        override suspend fun follow(id: String, on: Boolean) = answer(if (on) "follow $id" else "unfollow $id", change = true) {
            if (on) {
                if (id !in people) throw ApiException("Not found.", 404)
                followed.getOrPut(id) { ++clock }
            } else {
                followed.remove(id)
            }
            Unit
        }

        override suspend fun artist(id: String) = answer("artist $id") {
            val mine = library.filterValues { it.artist == id }
            if (mine.isEmpty()) throw ApiException("Not found.", 404)
            ArtistPage(id, id, mine.values.sumOf { it.songs.size }, emptyList(), mine.map { (r, release) -> ArtistRelease(release.songs.map { track(it, release) }, r, release.title) })
        }
    }
}
