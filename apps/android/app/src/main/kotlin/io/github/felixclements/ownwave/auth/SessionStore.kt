package io.github.felixclements.ownwave.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Keeps the signed-in session in DataStore, with the token encrypted by [TokenCipher].
 * [state] is in memory too, so the OkHttp interceptor can read it without suspending.
 *
 * Signing out removes the session and then all else the user has on this device ([forget]). That runs
 * in [scope], because the screen that asked for it closes as soon as nobody is signed in.
 */
class SessionStore(
    private val dataStore: DataStore<Preferences>,
    private val cipher: TokenCipher,
    private val scope: CoroutineScope,
    private val forget: suspend () -> Unit = {},
) {
    private val _state = MutableStateFlow<SessionState>(SessionState.Loading)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    /** The current session, or null while loading or signed out. */
    val current: Session? get() = (_state.value as? SessionState.SignedIn)?.session

    /** Held while the files change, so signing in waits until everything of the user before is gone. */
    private val writing = Mutex()

    init {
        scope.launch {
            val session = load()
            _state.value = session?.let(SessionState::SignedIn) ?: SessionState.SignedOut
            // The app can be ended before it has removed everything.
            if (session == null) erase()
        }
    }

    suspend fun save(session: Session) = writing.withLock {
        // Signing out may still wait to do this. It does nothing more once somebody is signed in.
        forget()
        dataStore.edit {
            it[SERVER] = session.server.toString()
            it[TOKEN] = cipher.encrypt(session.token)
            it[USER_ID] = session.userId
            it[USERNAME] = session.username
            it[IS_ADMIN] = session.isAdmin
        }
        _state.value = SessionState.SignedIn(session)
    }

    /** Signs [session] out. A late answer for an old one leaves the session after it alone. */
    suspend fun clear(session: Session) {
        if (_state.compareAndSet(SessionState.SignedIn(session), SessionState.SignedOut)) scope.launch { erase() }.join()
    }

    /** The token goes first. */
    private suspend fun erase() = writing.withLock {
        if (current != null) return@withLock
        dataStore.edit { it.clear() }
        forget()
    }

    private suspend fun load(): Session? {
        val prefs = dataStore.data.first()
        val server = prefs[SERVER]?.toHttpUrlOrNull() ?: return null
        val token = prefs[TOKEN]?.let(cipher::decrypt) ?: return null
        return Session(
            server = server,
            token = token,
            userId = prefs[USER_ID] ?: return null,
            username = prefs[USERNAME] ?: return null,
            isAdmin = prefs[IS_ADMIN] ?: false,
        )
    }

    private companion object {
        val SERVER = stringPreferencesKey("server")
        val TOKEN = stringPreferencesKey("token")
        val USER_ID = stringPreferencesKey("user_id")
        val USERNAME = stringPreferencesKey("username")
        val IS_ADMIN = booleanPreferencesKey("is_admin")
    }
}
