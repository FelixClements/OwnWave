package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.AddToPersonalPlaylistRequest
import io.github.felixclements.ownwave.api.models.MovePersonalPlaylistEntryRequest
import io.github.felixclements.ownwave.api.models.PersonalPlaylist
import io.github.felixclements.ownwave.api.models.PersonalPlaylistName
import io.github.felixclements.ownwave.api.models.RemoveFromPersonalPlaylistRequest
import java.util.UUID

/** What is asked of the server for the user's own playlists. */
interface PersonalPlaylistsRequests {
    suspend fun list(): Result<List<PersonalPlaylist>>
    suspend fun create(name: String): Result<PersonalPlaylist>
    fun of(id: String): PlaylistRequests
}

fun ApiFactory.Apis.personalPlaylistRequests(): PersonalPlaylistsRequests = object : PersonalPlaylistsRequests {
    private val api = personalPlaylists

    override suspend fun list() = apiBody { api.listPersonalPlaylists() }.map { it.playlists }

    override suspend fun create(name: String) = apiBody { api.createPersonalPlaylist(PersonalPlaylistName(name)) }

    override fun of(id: String) = object : PlaylistRequests {
        // In each request: a malformed id is an error of the request.
        private val uuid get() = UUID.fromString(id)

        override suspend fun read(offset: Int, limit: Int) = apiBody { api.getPersonalPlaylist(uuid, limit, offset) }

        override suspend fun add(trackIds: List<String>, place: Place, allowDuplicates: Boolean) =
            apiBody { api.addToPersonalPlaylist(uuid, AddToPersonalPlaylistRequest(trackIds, place.after, place.front, allowDuplicates)) }

        override suspend fun remove(entryIds: List<String>) =
            apiBody { api.removeFromPersonalPlaylist(uuid, RemoveFromPersonalPlaylistRequest(entryIds)) }

        override suspend fun move(entryId: String, place: Place) =
            apiBody { api.movePersonalPlaylistEntry(uuid, UUID.fromString(entryId), MovePersonalPlaylistEntryRequest(place.after, place.front)) }

        override suspend fun rename(name: String) = apiBody { api.renamePersonalPlaylist(uuid, PersonalPlaylistName(name)) }

        override suspend fun delete() = apiCall { api.deletePersonalPlaylist(uuid) }.map { }
    }

    private val Place.front get() = true.takeIf { first }
}
