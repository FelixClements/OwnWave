package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.Home
import io.github.felixclements.ownwave.api.models.HomeItem
import io.github.felixclements.ownwave.api.models.Station
import io.github.felixclements.ownwave.reach.NotAsked
import java.time.LocalDate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HomeState(
    /** What the page shows. Null until there was an answer. */
    val shown: Home? = null,
    /** What the server said last. */
    val fresh: Home? = null,
    /** Why the last request failed. Without a connection nothing fails. */
    val error: String? = null,
    val isAsking: Boolean = false,
    /** The stations that the user has of artists, by the artist: a station to try that was started is one of these. */
    val made: Map<String, Station> = emptyMap(),
)

/**
 * The Home of one session: for the page, and its daily stations for the car and for voice (ADR 0015). It is
 * in memory only, and ends with the session, so nobody sees the Home of somebody else.
 *
 * While the user is at the page no card moves, comes or goes: a newer answer only changes what the cards
 * say. Its order comes when they left the page alone for a while, at the next visit, or when they pull.
 * What they delete goes at once.
 *
 * Plain Kotlin, for one thread, the main one.
 */
class HomeFeed(
    private val scope: CoroutineScope,
    /** False while there is no connection. */
    private val canAsk: () -> Boolean,
    private val read: suspend () -> Result<Home>,
    /** For a server from before it had a Home, see [homeOf]. */
    private val readOlder: suspend () -> Result<Home>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow(HomeState())
    val state: StateFlow<HomeState> = _state.asStateFlow()

    private var asking: Deferred<Boolean>? = null
    private var later: Job? = null
    private var askedAt = NEVER

    /** Something changed since it was asked for, or the last request failed. */
    private var isStale = true

    /** The server has no Home, and is not asked for it before then. */
    private var noHomeUntil = NEVER

    /** Deleted ones, by type and id: an answer that was on its way can still have them. */
    private val gone = HashSet<Pair<String, String?>>()

    // Whether the user is at the page.
    private var isFront = false
    private var isOpen = false
    private var openedAt = NEVER
    private var touchedAt = NEVER

    /** The user pulled, and has not got the answer yet. */
    private var isPulled = false

    /** A screen reader is on, or the focus of a keyboard is on the page: nobody can tell when they look elsewhere. */
    var isExploring = false

    private fun since(at: Long) = if (at == NEVER) Long.MAX_VALUE else (now() - at).let { if (it < 0) Long.MAX_VALUE else it }
    private val isOld get() = _state.value.fresh == null || since(askedAt) >= OLD_MS
    private val isHeld get() = !isOpen || since(touchedAt) < HANDS_ON_MS || (isExploring && since(openedAt) >= ARRIVAL_MS)

    // --- The page --------------------------------------------------------------------------------

    /** The app is in front, or no longer. In the background nothing is asked: music plays there for hours. */
    fun front(isFront: Boolean) {
        this.isFront = isFront
        if (!isFront) later?.cancel() else if (isStale) changed()
    }

    /** The page shows. Not [isNew]: the user comes back to where they were, and finds it as it was. */
    fun open(isNew: Boolean) {
        isOpen = true
        openedAt = now()
        touchedAt = if (isNew) NEVER else openedAt
        if (isNew) _state.update { it.copy(shown = it.fresh) }
        if (isStale || isOld) refresh()
    }

    fun close() {
        isOpen = false
    }

    /** The user did something on the page. */
    fun touched() {
        touchedAt = now()
    }

    /** Now and then while the page shows. */
    fun tick() {
        if (!isHeld) _state.update { if (it.shown === it.fresh) it else it.copy(shown = it.fresh) }
        if (since(askedAt) >= OPEN_MS) refresh()
    }

    /** The server can be asked again. */
    fun back() {
        if (isOpen && (isStale || isOld)) refresh()
    }

    /** The user wants the newest, and gets its order too. Done when it is there, or could not be had. */
    fun pull(): Deferred<Boolean> {
        isPulled = true
        // It may have been updated.
        noHomeUntil = NEVER
        return refresh()
    }

    // --- What the user did -----------------------------------------------------------------------

    /** Something that can change Home reached the server. Many at once are one request. */
    fun changed() {
        isStale = true
        // Nobody has looked at it yet.
        if (!isFront || _state.value.fresh == null) return
        later?.cancel()
        later = scope.launch {
            delay(CHANGED_MS)
            asking?.takeIf { it.isActive }?.join()
            if (isStale) refresh()
        }
    }

    /** A new or changed station. */
    fun stationSaved(station: Station) {
        cards { if (it.type == HomeItems.STATION && it.id == station.id) it.copy(title = station.name, station = station) else it }
        station.artist?.let { artist -> _state.update { it.copy(made = it.made + (artist.id to station)) } }
        changed()
    }

    fun stationDeleted(id: String) {
        _state.update { state -> state.copy(made = state.made.filterValues { it.id != id }) }
        deleted(setOf(HomeItems.STATION to id))
    }

    /** The user has the playlists with these [ids]. One can have another name now. */
    fun playlistsAre(ids: Set<String>) {
        val there = listOfNotNull(_state.value.shown, _state.value.fresh).flatMap { home -> home.sections.flatMap { it.items } }
        deleted(there.filter { it.type == HomeItems.PERSONAL_PLAYLIST && it.id !in ids }.map { it.type to it.id })
    }

    private fun deleted(what: Collection<Pair<String, String?>>) {
        gone += what
        _state.update { it.copy(shown = it.shown?.withoutGone(), fresh = it.fresh?.withoutGone()) }
        changed()
    }

    private fun Home.withoutGone() = if (gone.isEmpty()) this else without { (it.type to it.id) in gone }

    private fun cards(change: (HomeItem) -> HomeItem) {
        fun Home.with() = copy(sections = sections.map { it.copy(items = it.items.map(change)) })
        _state.update { it.copy(shown = it.shown?.with(), fresh = it.fresh?.with()) }
    }

    // --- The daily stations ----------------------------------------------------------------------

    /** The daily stations of today, in the order of the server. Null: not known yet. */
    fun daily(): List<HomeItem>? = _state.value.fresh?.let(::dailyOf)

    /** The day of a daily station, for the address of its cover: that is another one tomorrow. */
    fun dayOf(stationId: String): LocalDate? = daily()?.find { it.id == stationId }?.madeForYou?.date

    /** Asks when nothing is known, or it is old. What the user played since does not change the daily stations. Says whether they are known now. */
    suspend fun ready(): Boolean = if (isOld) refresh().await() else true

    // --- Asking ----------------------------------------------------------------------------------

    /** Asks now, or waits for the answer that is on its way. Says whether that worked. */
    private fun refresh(): Deferred<Boolean> {
        asking?.takeIf { it.isActive }?.let { return it }
        if (!canAsk()) return CompletableDeferred(false)
        isStale = false
        askedAt = now()
        _state.update { it.copy(isAsking = true) }
        return scope.async {
            val answer = ask()
            _state.update { it.copy(isAsking = false) }
            answer.onSuccess(::take).onFailure { e ->
                isStale = true
                if (e.cause !is NotAsked) _state.update { it.copy(error = e.message ?: "Something went wrong.") }
            }
            answer.isSuccess
        }.also { asking = it }
    }

    private suspend fun ask(): Result<Home> {
        if (noHomeUntil != NEVER && now() < noHomeUntil) return readOlder()
        val answer = read()
        if ((answer.exceptionOrNull() as? ApiException)?.code != 404) return answer
        // It is not asked again right away: the edge proxy bans an address that gets many of these.
        noHomeUntil = now() + NO_HOME_MS
        return readOlder()
    }

    private fun take(answer: Home) {
        val home = answer.withoutGone()
        _state.update {
            val before = it.shown
            val stays = isHeld && !isPulled && before != null && sectionsOf(before).isNotEmpty()
            it.copy(fresh = home, shown = if (stays) inPlace(before!!, home) else home, error = null)
        }
        isPulled = false
    }

    fun end() = scope.cancel()

    companion object {
        private const val NEVER = Long.MIN_VALUE

        /** Nothing on the page moves this long after the user did something on it. */
        const val HANDS_ON_MS = 60_000L

        /** Whoever comes to the page with a screen reader gets the answer to that. */
        private const val ARRIVAL_MS = 3_000L

        /** After a change: a few likes in a row, or a play and what came of it, are one request. */
        const val CHANGED_MS = 5_000L

        /** Another device can have changed it since. */
        const val OLD_MS = 5 * 60_000L

        /** While the page stays open. */
        const val OPEN_MS = 3_600_000L
        const val NO_HOME_MS = 24 * 3_600_000L
    }
}
