package io.github.felixclements.ownwave.ui.playlists

import io.github.felixclements.ownwave.auth.OfUser
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.auth.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** The [PersonalPlaylists] of who is signed in. */
class PersonalPlaylistsOfUser(
    sessions: StateFlow<SessionState>,
    scope: CoroutineScope,
    make: (Session, CoroutineScope) -> PersonalPlaylists,
) : OfUser<PersonalPlaylists>(sessions, scope, make, PersonalPlaylists::end)
