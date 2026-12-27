package io.github.felixclements.ownwave.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.felixclements.ownwave.api.infrastructure.Serializer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * What a user searched for, on this device (ADR 0011). A text counts when they press search on the
 * keyboard or a result, so the pauses while typing leave nothing behind. [clear]ed on sign-out: a
 * search that is written later is dropped, because its user is not [signedIn] then.
 */
class RecentSearches(private val dataStore: DataStore<Preferences>, private val signedIn: () -> String?) {

    /** The last ones first. What is stored may be damaged. */
    fun of(userId: String): Flow<List<String>> = dataStore.data.map { read(it, userId) }.distinctUntilChanged()

    suspend fun remember(userId: String, text: String) {
        val next = tidy(text)
        if (next.isNotEmpty()) edit(userId) { before -> listOf(next) + before.filterNot { it.equals(next, ignoreCase = true) } }
    }

    suspend fun forget(userId: String, text: String) = edit(userId) { before -> before.filterNot { it.equals(tidy(text), ignoreCase = true) } }

    suspend fun forgetAll(userId: String) = edit(userId) { emptyList() }

    /** Those of every user. */
    suspend fun clear() {
        dataStore.edit { it.clear() }
    }

    private suspend fun edit(userId: String, change: (List<String>) -> List<String>) {
        dataStore.edit { prefs ->
            // Asked here: everything that signing out removes is removed after it signed out.
            if (signedIn() != userId) return@edit
            val texts = change(read(prefs, userId)).take(MAX)
            if (texts.isEmpty()) prefs.remove(key(userId)) else prefs[key(userId)] = JsonArray(texts.map(::JsonPrimitive)).toString()
        }
    }

    private fun read(prefs: Preferences, userId: String): List<String> {
        val stored = try {
            prefs[key(userId)]?.let(Serializer.kotlinxSerializationJson::parseToJsonElement) as? JsonArray
        } catch (_: SerializationException) {
            null
        }
        return stored.orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.let(::tidy)?.ifEmpty { null } }
            .distinctBy { it.lowercase() }
            .take(MAX)
    }

    private fun key(userId: String) = stringPreferencesKey("searches.$userId")

    private companion object {
        const val MAX = 10
        val SPACES = Regex("\\s+")

        fun tidy(text: String) = text.trim().replace(SPACES, " ").take(MAX_SEARCH)
    }
}
