package io.github.felixclements.ownwave.reach

import io.github.felixclements.ownwave.data.Pauses
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Why the server is not asked. The first one that is true counts. */
enum class Why(val text: String) {
    NO_NETWORK("There is no connection."),

    /** The server ended the session. That is not offline, but nothing can be asked until the user signs in. */
    SIGNED_OUT("Your sign-in has ended. Sign in again."),

    /** The switch in the settings. */
    ONLY_DOWNLOADS("\"Only downloads\" is on."),

    /** There is a network, and no answer of OwnWave comes through it. */
    SERVER_AWAY("The server cannot be reached."),

    /** The same, and the server is in the home network, for which Android 17 wants a permission that is missing ([LocalNetwork]). */
    NOT_ALLOWED("The app is not allowed on your home network."),
    ;

    val isOffline get() = this != SIGNED_OUT

    /** No answer comes, and it can come back by itself. */
    val isNoAnswer get() = this == SERVER_AWAY || this == NOT_ALLOWED
}

/** A request that was not sent, or was cut off, because of [why]. */
class NotAsked(val why: Why) : IOException(why.text)

/**
 * The one place that knows whether the server can be asked (ADR 0014). The pages, the player, the search
 * and a car all go by [why], and [ReachInterceptor] keeps to it for every request.
 *
 * One failure says nothing. After it, or when an answer takes long, [probe] asks the server something
 * small: twice when that fails quickly, once when it hangs. While the server is away the same question
 * finds out when it is back, less and less often, and only while somebody uses the app ([watch]).
 */
class Reach(
    private val scope: CoroutineScope,
    /** Names the network that is there, or null without one. */
    private val network: StateFlow<Long?>,
    /** Null until it was read. */
    private val onlyDownloads: StateFlow<Boolean?>,
    private val isExpired: StateFlow<Boolean>,
    private val pauses: Pauses = Pauses(FIRST_PAUSE_MS, MOST_PAUSE_MS),
    private val now: () -> Long = System::nanoTime.let { nanos -> { nanos() / 1_000_000 } },
    /** Whether it is the phone that keeps the app from a server that did not answer. */
    private val isKept: suspend () -> Boolean = { false },
    /** Whether the server answers. It gives up by itself after a few seconds. */
    private val probe: suspend () -> Boolean,
) {
    /** What the connection says: [Why.NO_NETWORK], [Why.SERVER_AWAY], [Why.NOT_ALLOWED], or null. */
    private val link = MutableStateFlow(Why.NO_NETWORK.takeIf { network.value == null })

    private val watchers = MutableStateFlow(emptySet<Any>())
    private val hurries = MutableStateFlow(0)
    private val lock = Any()
    private var checking: Job? = null
    private var checkedAt = Long.MIN_VALUE / 2

    /** The server has just not answered on this network, after so many [hurries]: it is not asked again right away. */
    private var justAsked: Pair<Long?, Int>? = null
    @Volatile private var backAt = Long.MIN_VALUE / 2

    /** It has come and gone within a short time. */
    @Volatile private var isShaky = false
    private val waiting = HashSet<Waiting>()

    /** Null: it can be asked. */
    val why: StateFlow<Why?> = combine(link, isExpired, onlyDownloads, ::first).stateIn(scope, SharingStarted.Eagerly, current)

    /** As [why], also in the moment of a change. */
    val current: Why? get() = first(link.value, isExpired.value, onlyDownloads.value)

    private fun first(link: Why?, isExpired: Boolean, only: Boolean?): Why? = when {
        link == Why.NO_NETWORK -> link
        isExpired -> Why.SIGNED_OUT
        only == true -> Why.ONLY_DOWNLOADS
        else -> link
    }

    private data class Now(val network: Long?, val isBack: Boolean, val isUsed: Boolean, val isAsked: Boolean, val hurries: Int)

    init {
        scope.launch {
            val asks = combine(isExpired, onlyDownloads) { expired, only -> !expired && only == false }
            combine(network, link, watchers, asks, hurries) { net, link, users, asks, hurries -> Now(net, link == null, users.isNotEmpty(), asks, hurries) }
                .distinctUntilChanged()
                .collectLatest { follow(it) }
        }
        scope.launch { why.collect { if (it != null) cutOff() } }
    }

    private suspend fun follow(now: Now) {
        if (now.network == null) {
            // Android takes a moment from one network to the next.
            delay(LOST_MS)
            return leave(Why.NO_NETWORK)
        }
        if (now.isBack) return
        if (!now.isUsed) {
            // The next one who asks finds out.
            if (link.value == Why.NO_NETWORK) link.value = null
            return
        }
        if (!now.isAsked) {
            if (link.value == Why.NO_NETWORK) link.value = Why.SERVER_AWAY
            return
        }
        pauses.reset()
        val isKnown = synchronized(lock) { justAsked.also { justAsked = null } } == now.network to now.hurries
        if (isKnown) delay(pauses.next())
        while (true) {
            if (probe()) {
                if (isShaky) {
                    delay(CALM_MS)
                    if (!probe()) continue
                }
                backAt = this.now()
                link.value = null
                return
            }
            link.value = noAnswerWhy()
            delay(pauses.next())
        }
    }

    private suspend fun noAnswerWhy() = if (isKept()) Why.NOT_ALLOWED else Why.SERVER_AWAY

    private fun leave(why: Why) {
        if (link.value == null) isShaky = now() - backAt < SHAKY_MS
        link.value = why
    }

    /** Whether [who] uses the app now: a page, the player, a car. */
    fun watch(who: Any, isUsed: Boolean) = watchers.update { if (isUsed) it + who else it - who }

    /** The user wants it now. */
    fun hurry() = hurries.update { it + 1 }

    /** The server answered something that went out all the same, such as a like. */
    fun answered() {
        if (link.value?.isNoAnswer == true) hurry()
    }

    /** A request failed without an answer of OwnWave. [isWaitedFor] is false for what the phone sends by itself. */
    fun noAnswer(isWaitedFor: Boolean = true) {
        if (isWaitedFor || watchers.value.isNotEmpty()) check()
    }

    private fun check(): Unit = synchronized(lock) {
        if (current != null || checking?.isActive == true) return
        checking = scope.launch {
            val isThere = isThere()
            synchronized(lock) {
                checkedAt = now()
                justAsked = (network.value to hurries.value).takeUnless { isThere }
            }
            if (!isThere) leave(if (network.value == null) Why.NO_NETWORK else noAnswerWhy())
        }
    }

    private suspend fun isThere(): Boolean {
        val since = now()
        if (probe()) return true
        if (now() - since >= HANGS_MS) return false
        delay(AGAIN_MS)
        return probe()
    }

    /** What is true after a request that failed: it waits until that is known. */
    suspend fun verdict(): Why? {
        withTimeoutOrNull(VERDICT_MS) {
            if (network.value == null) link.first { it != null }
            synchronized(lock) { checking }?.join()
        }
        return current
    }

    /** Waits until it is known whether anything may go out. */
    suspend fun ready() {
        onlyDownloads.first { it != null }
    }

    /** A request that waits for its answer, until it is closed. */
    inner class Waiting internal constructor(internal val cancel: (() -> Unit)?) : AutoCloseable {
        /** What nobody waits for can take long: a server makes the file of a download first. */
        private val slow = if (cancel == null) null else scope.launch {
            delay(SLOW_MS)
            if (isActive && now() - synchronized(lock) { checkedAt } > SURE_MS) check()
        }

        override fun close() {
            slow?.cancel()
            synchronized(waiting) { waiting -= this }
        }
    }

    /** [cancel] is called when it turns out that nothing will come. Not for what the phone sends by itself: that has its own patience. */
    fun waiting(isWaitedFor: Boolean, cancel: () -> Unit) = Waiting(cancel.takeIf { isWaitedFor }).also { synchronized(waiting) { waiting += it } }

    private fun cutOff() = synchronized(waiting) { waiting.toList() }.forEach { it.cancel?.invoke() }

    companion object {
        /** Android says for so long that there is no network when it goes from one to the next. */
        private const val LOST_MS = 1_000L

        /** An answer that takes longer is looked into. */
        private const val SLOW_MS = 2_000L

        /** For so long after a look nobody looks again because of a slow answer. */
        private const val SURE_MS = 10_000L
        private const val AGAIN_MS = 1_000L

        /** The probe gives up after this, and one that took nearly that long is not repeated. */
        const val PROBE_MS = 3_000L
        private const val HANGS_MS = 2_000L
        private const val VERDICT_MS = 8_000L

        /** When it went away again within [SHAKY_MS], it has to last for [CALM_MS] before it counts. */
        private const val SHAKY_MS = 30_000L
        private const val CALM_MS = 5_000L
        private const val FIRST_PAUSE_MS = 10_000L
        private const val MOST_PAUSE_MS = 60_000L
    }
}
