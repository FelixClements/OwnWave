package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.ArtistPage
import io.github.felixclements.ownwave.api.models.FollowedArtist
import io.github.felixclements.ownwave.api.models.SavedRelease
import java.util.UUID

/** What is asked of the server for the releases the user saved and the artists they follow. */
interface YourMusicRequests {
    /** All of them, newest first. */
    suspend fun releases(): Result<List<SavedRelease>>
    suspend fun artists(): Result<List<FollowedArtist>>

    /** Both ways also when it is like that already. */
    suspend fun save(id: String, on: Boolean): Result<Unit>
    suspend fun follow(id: String, on: Boolean): Result<Unit>
    suspend fun artist(id: String): Result<ArtistPage>
}

fun ApiFactory.Apis.yourMusicRequests(): YourMusicRequests = object : YourMusicRequests {
    override suspend fun releases() = apiBody { yourMusic.listSavedReleases() }.map { it.releases }

    override suspend fun artists() = apiBody { yourMusic.listFollowedArtists() }.map { it.artists }

    override suspend fun save(id: String, on: Boolean) =
        apiCall { UUID.fromString(id).let { if (on) yourMusic.saveRelease(it) else yourMusic.unsaveRelease(it) } }.map { }

    override suspend fun follow(id: String, on: Boolean) =
        apiCall { UUID.fromString(id).let { if (on) yourMusic.followArtist(it) else yourMusic.unfollowArtist(it) } }.map { }

    override suspend fun artist(id: String) = apiBody { library.getArtist(UUID.fromString(id)) }
}
