package io.github.felixclements.ownwave.outbox

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import io.github.felixclements.ownwave.container
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Android starts the app with this when it is gone and something waits in the [Outbox]. */
class OutboxJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running = scope.launch {
            val left = container.outbox.flush()
            jobFinished(params, left && params.jobId == JobWaker.SEND)
        }
        return true
    }

    /** The connection is gone, or Android wants to stop: later again. */
    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return params.jobId == JobWaker.SEND
    }
}

/**
 * Wakes the app with JobScheduler, which waits for a connection, puts work together to save the battery,
 * and still knows a job after the phone was restarted. When the server cannot be reached all the same,
 * the next tries are 5, 10, 20 minutes later and so on, and then every 5 hours, the longest Android allows.
 */
class JobWaker(context: Context) : Waker {
    private val scheduler = context.getSystemService(JobScheduler::class.java)
    private val service = ComponentName(context, OutboxJob::class.java)

    private sealed interface Plan {
        data object Send : Plan
        data class Clean(val atMs: Long) : Plan
        data object None : Plan
    }

    private var plan: Plan? = null

    override fun send() = to(Plan.Send) {
        scheduler.cancel(CLEAN)
        // One that is there has its pauses already.
        if (scheduler.getPendingJob(SEND) == null) {
            schedule(
                JobInfo.Builder(SEND, service)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    // The app sends it itself while it is there.
                    .setMinimumLatency(60_000)
                    .setBackoffCriteria(5 * 60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL),
            )
        }
    }

    override fun clean(atMs: Long) = to(Plan.Clean(atMs)) {
        scheduler.cancel(SEND)
        schedule(JobInfo.Builder(CLEAN, service).setMinimumLatency((atMs - System.currentTimeMillis()).coerceAtLeast(60_000)))
    }

    override fun none() = to(Plan.None) {
        scheduler.cancel(SEND)
        scheduler.cancel(CLEAN)
    }

    @Synchronized
    private fun to(next: Plan, act: () -> Unit) {
        if (next == plan) return
        plan = next
        act()
    }

    private fun schedule(job: JobInfo.Builder) {
        scheduler.schedule(job.setPersisted(true).build())
    }

    companion object {
        const val SEND = 201
        const val CLEAN = 202
    }
}
