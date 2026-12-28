package io.github.felixclements.ownwave.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Something that is on or off for the user, as they left it. */
data class Change<out T>(val item: T, val on: Boolean)

/** What a list shows of the items that are on, with changes that are not in it yet. New ones come first. */
fun <T> applied(list: List<T>, changes: Collection<Change<T>>, idOf: (T) -> String): List<T> {
    if (changes.isEmpty()) return list
    val off = changes.filterNot { it.on }.mapTo(HashSet()) { idOf(it.item) }
    val there = list.mapTo(HashSet(), idOf)
    val added = changes.filter { it.on && idOf(it.item) !in there }.map { it.item }
    return added.reversed() + list.filter { idOf(it) !in off }
}

/**
 * What the user turns on and off: the releases they save, or the artists they follow, as in
 * apps/web/src/lib/switches.ts. A change shows at once. For each item there is one request at a time,
 * so none overtakes another, and only what the user wants by then is asked next: however often they
 * press, it ends where they left it. Used from the main thread, which [scope] runs on.
 */
class Switches<T>(
    private val scope: CoroutineScope,
    private val idOf: (T) -> String,
    private val send: suspend (item: T, on: Boolean) -> Result<Unit>,
    /** The server has done it. The change shows until this is over: then what is loaded has to have it. */
    private val done: suspend (item: T, on: Boolean) -> Unit,
    /** It has not, and what was before shows again. */
    private val failed: (item: T, on: Boolean, error: Throwable) -> Unit,
) {
    private val _waiting = MutableStateFlow<Map<String, Change<T>>>(emptyMap())

    /** The changes that the server has not answered yet, by id. */
    val waiting: StateFlow<Map<String, Change<T>>> = _waiting.asStateFlow()
    private var ended = false

    fun set(item: T, on: Boolean) {
        if (ended) return
        val id = idOf(item)
        val runs = id in _waiting.value
        _waiting.update { it + (id to Change(item, on)) }
        if (!runs) scope.launch { run(id) }
    }

    /** The user is gone: nothing more is sent, and nobody hears of what was. [scope] ends with it. */
    fun end() {
        ended = true
        _waiting.value = emptyMap()
    }

    private suspend fun run(id: String) {
        while (true) {
            val (item, on) = _waiting.value[id] ?: return
            val sent = send(item, on)
            if (ended) return
            if (sent.isSuccess) done(item, on)
            val wanted = _waiting.value[id] ?: return
            // The user wants something else by now. After a failure too: the server may have done it all the same.
            if (wanted.on != on) continue
            _waiting.update { it - id }
            sent.onFailure { failed(item, on, it) }
            return
        }
    }
}
