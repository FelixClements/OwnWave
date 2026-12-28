package io.github.felixclements.ownwave.data

import io.github.felixclements.ownwave.api.models.CheckDownloadsRequest
import io.github.felixclements.ownwave.api.models.FeedbackRequest
import io.github.felixclements.ownwave.api.models.HideTrackRequest
import io.github.felixclements.ownwave.api.models.Listen
import io.github.felixclements.ownwave.api.models.QueueTrack
import io.github.felixclements.ownwave.api.models.RecordListensRequest
import io.github.felixclements.ownwave.api.models.RecordPlayRequest
import io.github.felixclements.ownwave.api.models.SimilarSongsRequest
import io.github.felixclements.ownwave.auth.Session
import io.github.felixclements.ownwave.outbox.Entry
import io.github.felixclements.ownwave.outbox.Report
import io.github.felixclements.ownwave.outbox.Sender
import kotlinx.serialization.SerializationException
import retrofit2.Response
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Station queues, and the requests of the outbox. Nothing here retries: bursts of 4xx responses get the
 * phone's IP banned by CrowdSec, and the outbox knows when to send again.
 */
class PlaybackRepository(private val apis: ApiFactory) : Sender {

    /** Up to 200 tracks, in the order the station wants them played. */
    suspend fun queue(session: Session, stationId: String): Result<List<QueueTrack>> = call {
        apis.forServer(session.server).stations.getQueue(UUID.fromString(stationId))
    }.map { it.queue }

    /** Songs to go on with after these ones ([like], the latest last), without those of [leaveOut]. None is an answer too. */
    suspend fun similarSongs(session: Session, like: List<String>, leaveOut: List<String>): Result<List<QueueTrack>> = call {
        apis.forServer(session.server).stations.similarSongs(SimilarSongsRequest(like, leaveOut))
    }.map { it.songs }

    // --- For the outbox, which alone sends these ---------------------------------------------------

    override suspend fun send(session: Session, entries: List<Entry>): Answer = when (val report = entries.first().report) {
        is Report.Switch -> when (report.what) {
            Report.What.LIKE -> feedback(session, report, FeedbackRequest.Feedback.LIKE)
            Report.What.BAN -> feedback(session, report, FeedbackRequest.Feedback.BAN)
            Report.What.HIDE -> hide(session, report)
        }
        is Report.Play -> recordPlay(session, report, entries.first().id, entries.first().at)
        is Report.Heard -> recordListens(session, entries.mapNotNull { (it.report as? Report.Heard)?.listen })
    }

    /** A server from before this path does not read the id and the time of a play either. */
    override suspend fun knowsLatePlays(session: Session): Answer =
        report(session) { playback.checkDownloads(CheckDownloadsRequest(emptyList())) }

    /** [at] is when it counted, by the clock of the phone. */
    private suspend fun recordPlay(session: Session, play: Report.Play, id: String, at: Long) = report(session) {
        playback.recordPlay(
            UUID.fromString(play.trackId),
            RecordPlayRequest(stationId = play.stationId ?: "", id = id, playedAt = Instant.ofEpochMilli(at).atOffset(ZoneOffset.UTC)),
        )
    }

    private suspend fun recordListens(session: Session, listens: List<Listen>) =
        report(session) { playback.recordListens(RecordListensRequest(listens)) }

    /** Banned for good: the server never queues the song again. */
    private suspend fun feedback(session: Session, switch: Report.Switch, kind: FeedbackRequest.Feedback) = report(session) {
        val id = UUID.fromString(switch.trackId)
        if (switch.on) playback.recordFeedback(id, FeedbackRequest(kind)) else feedback.deleteFeedback(id, FeedbackRequest(kind))
    }

    /** Off one station: its queue never has the song again. Other stations still play it. */
    private suspend fun hide(session: Session, switch: Report.Switch) = report(session) {
        val station = UUID.fromString(switch.stationId)
        val track = UUID.fromString(switch.trackId).toString()
        if (switch.on) stations.hideTrack(station, HideTrackRequest(trackId = track)) else stations.unhideTrack(station, track)
    }

    private suspend fun report(session: Session, request: suspend ApiFactory.Reports.() -> Response<*>): Answer {
        val reports = apis.reports(session)
        reports.by.reached = false
        return try {
            val response = reports.request()
            answerOf(response.code(), response.headers())
        } catch (_: IOException) {
            Answer.None(reports.by.reached)
        } catch (_: SerializationException) {
            // A page, where OwnWave sends JSON.
            Answer.None(reached = false)
        } catch (_: IllegalArgumentException) {
            // Not a UUID: never sent, as the server would refuse it.
            Answer.Refused(400)
        }
    }

    private inline fun <T : Any> call(block: () -> Response<T>): Result<T?> = try {
        val response = block()
        // A 204 has no body: Retrofit gives null for Response<Unit>.
        if (response.isSuccessful) Result.success(response.body()) else Result.failure(ApiException("HTTP ${response.code()}", response.code()))
    } catch (e: IOException) {
        Result.failure(e)
    } catch (e: SerializationException) {
        Result.failure(e)
    } catch (e: IllegalArgumentException) {
        // Not a UUID: never sent.
        Result.failure(e)
    }

    private fun <T : Any> Result<T?>.map(transform: (T) -> List<QueueTrack>): Result<List<QueueTrack>> =
        fold(
            onSuccess = { body -> body?.let { Result.success(transform(it)) } ?: Result.failure(IOException("Empty body")) },
            onFailure = { Result.failure(it) },
        )
}
