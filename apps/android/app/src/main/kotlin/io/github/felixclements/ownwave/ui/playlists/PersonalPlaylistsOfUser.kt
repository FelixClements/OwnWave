package io.github.felixclements.ownwave.ui.playlists

import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.auth.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * The [PersonalPlaylists] of who is signed in. They end as soon as that is somebody else, or nobody:
 * nothing of them is saved, and the answers OkHttp keeps go with the session. Used from the thread of
 * [scope], the main one.
 */
class PersonalPlaylistsOfUser(
    private val sessions: StateFlow<SessionState>,
    private val scope: CoroutineScope,
    private val make: (Session, CoroutineScope) -> PersonalPlaylists,
) {
    private var held: Pair<Session, PersonalPlaylists>? = null

    init {
        scope.launch { sessions.collect { if (held?.first != current) end() } }
    }

    private val current get() = (sessions.value as? SessionState.SignedIn)?.session

    fun of(session: Session): PersonalPlaylists {
        held?.let { (of, playlists) -> if (of == session) return playlists }
        val own = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
        val playlists = make(session, own)
        // A page that closes can still ask, after the user was signed out.
        if (session != current) return playlists.apply { end() }
        end()
        held = session to playlists
        return playlists
    }

    private fun end() {
        held?.second?.end()
        held = null
    }
}
