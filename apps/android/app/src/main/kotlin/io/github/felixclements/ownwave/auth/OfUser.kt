package io.github.felixclements.ownwave.auth

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * Something that belongs to who is signed in. It ends as soon as that is somebody else, or nobody:
 * nothing of it is saved, and the answers OkHttp keeps go with the session. Used from the thread of
 * [scope], the main one.
 */
open class OfUser<T : Any>(
    private val sessions: StateFlow<SessionState>,
    private val scope: CoroutineScope,
    private val make: (Session, CoroutineScope) -> T,
    private val end: (T) -> Unit,
) {
    private var held: Pair<Session, T>? = null

    init {
        scope.launch { sessions.collect { if (held?.first != current) end() } }
    }

    private val current get() = (sessions.value as? SessionState.SignedIn)?.session

    fun of(session: Session): T {
        held?.let { (of, it) -> if (of == session) return it }
        val own = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
        val made = make(session, own)
        // A page that closes can still ask, after the user was signed out.
        if (session != current) return made.also(end)
        end()
        held = session to made
        return made
    }

    private fun end() {
        held?.second?.let(end)
        held = null
    }
}
