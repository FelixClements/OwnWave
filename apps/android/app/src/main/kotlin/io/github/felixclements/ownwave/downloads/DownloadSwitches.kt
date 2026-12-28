package io.github.felixclements.ownwave.downloads

import io.github.felixclements.ownwave.api.models.Quality
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.data.Answer
import io.github.felixclements.ownwave.playback.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Where a download is that the user has just asked for, until [Downloads] has it. */
sealed interface Step {
    /** Its songs are read, all of them. */
    data object Reading : Step

    /** It is large, or there is too little space: the user decides. */
    class Asks(val listing: Listing, val estimate: SizeEstimate, val room: Long) : Step
    data class Failed(val why: Why) : Step
}

enum class Why { NO_ANSWER, GONE, EMPTY, TOO_OLD }

/**
 * The switches of all pages, for one session. They outlive the page: reading a long list takes a while.
 * For one thread, the main one.
 */
class DownloadSwitches(
    private val session: Session,
    private val scope: CoroutineScope,
    private val downloads: Downloads,
    private val lists: ListServer,
    private val quality: () -> Quality,
    private val chosen: suspend () -> Chosen,
) {
    private val reader = ListReader(lists)
    private val jobs = HashMap<String, Job>()

    private val _steps = MutableStateFlow(emptyMap<String, Step>())

    /** By [DownloadList.keyOf]. */
    val steps: StateFlow<Map<String, Step>> = _steps.asStateFlow()

    private val _started = MutableStateFlow(0)

    /** How many downloads were begun. */
    val started: StateFlow<Int> = _started.asStateFlow()

    fun turnOn(source: Source) {
        val key = DownloadList.keyOf(source)
        if (_steps.value[key].let { it == Step.Reading || it is Step.Asks }) return
        step(key, Step.Reading)
        jobs[key] = scope.launch {
            val listing = read(source)
            val songs = listing.value?.songs.orEmpty().filter { !it.banned }
            step(
                key,
                when {
                    listing.value == null -> Step.Failed(listing.answer.why())
                    songs.isEmpty() -> Step.Failed(Why.EMPTY)
                    else -> {
                        val estimate = SizeEstimate.of(songs, downloads.state.value.shelf, quality())
                        val room = downloads.room()
                        if (estimate.isLarge(room)) Step.Asks(listing.value, estimate, room) else null.also { begin(listing.value) }
                    }
                },
            )
        }
    }

    private suspend fun read(source: Source): Said<Listing> {
        val supported = downloads.isSupported(session)
        if (supported != Answer.Done) return Said(if (supported is Answer.Refused) TOO_OLD else supported)
        return if (source.isStation) reader.station(session, source, downloads.stationSize, chosen()) else reader.read(session, source)
    }

    private suspend fun begin(listing: Listing) {
        if (downloads.change(session) { put(listing.source, listing.songs, listing.mark) }) _started.update { it + 1 }
    }

    /** The answer to [Step.Asks]. */
    fun answer(key: String, yes: Boolean) {
        val asked = _steps.value[key] as? Step.Asks ?: return
        if (!yes) return step(key, null)
        step(key, Step.Reading)
        jobs[key] = scope.launch {
            begin(asked.listing)
            step(key, null)
        }
    }

    fun turnOff(source: Source) {
        val key = DownloadList.keyOf(source)
        jobs.remove(key)?.cancel()
        step(key, null)
        scope.launch { downloads.change(session) { remove(source) } }
    }

    /** A page that opens anew does not show why it did not work before. */
    fun forget(source: Source) {
        val key = DownloadList.keyOf(source)
        if (_steps.value[key] is Step.Failed) step(key, null)
    }

    fun end() = scope.cancel()

    private fun step(key: String, step: Step?) = _steps.update { if (step == null) it - key else it + (key to step) }

    private fun Answer.why() = when {
        this === TOO_OLD -> Why.TOO_OLD
        this is Answer.Refused -> Why.GONE
        else -> Why.NO_ANSWER
    }

    private companion object {
        val TOO_OLD = Answer.Refused(0)
    }
}
