package io.github.felixclements.ownwave.downloads

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.felixclements.ownwave.MainActivity
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.container
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Android runs the downloads with this, also when the app is gone. It holds the phone awake meanwhile. */
class DownloadJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var running: Job? = null
    private lateinit var notices: DownloadNotices

    override fun onStartJob(params: JobParameters): Boolean {
        notices = DownloadNotices(this)
        val downloads = container.downloads
        // Android ends the app if one that the user began shows none within seconds.
        if (isByUser(params)) show(params, downloads.progress.value)
        running = scope.launch {
            val shows = launch {
                combine(downloads.progress, downloads.state) { progress, state -> progress.takeIf { state.status == DownloadStatus.RUNNING } }
                    .distinctUntilChanged().conflate().collect {
                        if (it != null) show(params, it)
                        delay(SHOW_EVERY_MS)
                    }
            }
            val again = downloads.run()
            shows.cancel()
            notices.done()
            jobFinished(params, again)
            // Android forgets a job that is over a moment later, and one like it that is asked for before that with it.
            delay(FORGOTTEN_MS)
            downloads.ended(again)
        }
        return true
    }

    @ChecksSdkIntAtLeast(api = 34)
    private fun isByUser(params: JobParameters) = Build.VERSION.SDK_INT >= 34 && params.isUserInitiatedJob

    @Synchronized
    private fun show(params: JobParameters, progress: DownloadProgress) {
        val notification = notices.progress(progress)
        if (isByUser(params)) {
            setNotification(params, DownloadNotices.PROGRESS, notification, JOB_END_NOTIFICATION_POLICY_REMOVE)
        } else {
            notices.show(DownloadNotices.PROGRESS, notification)
        }
    }

    /** The network is gone, or Android wants to stop: later again, from where it was. */
    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        notices.done()
        container.downloads.ended(again = true)
        return true
    }

    private companion object {
        const val SHOW_EVERY_MS = 1_000L
        const val FORGOTTEN_MS = 1_000L
    }
}

/**
 * Asks Android for a [DownloadJob]. From Android 14 on that is a transfer the user began, when the app is
 * on the screen: it has no limit of some minutes, and goes on in Doze and with a battery saver. Otherwise
 * it is a job like that of the outbox, with the same pauses.
 */
class DownloadJobs(context: Context) : DownloadWaker {
    private val scheduler = context.getSystemService(JobScheduler::class.java)
    private val service = ComponentName(context, DownloadJob::class.java)

    /** 0 for now, or the time. */
    private var planned: Long? = null

    @Synchronized
    override fun now(wifiOnly: Boolean, again: Boolean) {
        if (planned == 0L && !again) return
        planned = 0
        scheduler.cancel(LATER)
        val there = scheduler.getPendingJob(NOW)
        // One that is there has its pauses already.
        if (there != null && !again) return
        if (Build.VERSION.SDK_INT >= 34) {
            if (scheduler.schedule(job(NOW, wifiOnly).setUserInitiated(true).build()) == JobScheduler.RESULT_SUCCESS) return
            // The app is not on the screen. A transfer that began there is worth more than a new job.
            if (there?.isUserInitiated == true) return
        }
        scheduler.schedule(job(NOW, wifiOnly).build())
    }

    @Synchronized
    override fun at(atMs: Long, wifiOnly: Boolean) {
        if (planned == atMs) return
        planned = atMs
        scheduler.cancel(NOW)
        scheduler.schedule(job(LATER, wifiOnly).setMinimumLatency((atMs - System.currentTimeMillis()).coerceAtLeast(0)).build())
    }

    @Synchronized
    override fun none() {
        if (planned == NEVER) return
        planned = NEVER
        scheduler.cancel(NOW)
        scheduler.cancel(LATER)
    }

    private fun job(id: Int, wifiOnly: Boolean) = JobInfo.Builder(id, service)
        .setRequiredNetworkType(if (wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_NOT_ROAMING)
        .setBackoffCriteria(5 * 60_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
        .setPersisted(true)

    companion object {
        const val NOW = 203
        const val LATER = 204
        private const val NEVER = -1L
    }
}

/** What the notifications say. Without the permission Android shows none, and downloads all the same. */
class DownloadNotices(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.downloads), NotificationManager.IMPORTANCE_LOW))
    }

    fun progress(progress: DownloadProgress): Notification = notification(
        if (progress.total == 0) context.getString(R.string.downloads_running) else context.getString(R.string.downloads_progress, progress.done, progress.total),
    )
        .setProgress(progress.total, progress.done, progress.total == 0)
        .setOngoing(true)
        .addAction(0, context.getString(R.string.downloads_pause), PendingIntent.getBroadcast(context, 0, Intent(context, PauseDownloads::class.java), PendingIntent.FLAG_IMMUTABLE))
        .build()

    fun tell(notice: DownloadNotice) {
        val (title, text) = when (notice) {
            DownloadNotice.FULL -> R.string.downloads_full_title to R.string.downloads_full
            DownloadNotice.LOST -> R.string.downloads_lost_title to R.string.downloads_lost
        }
        val said = context.getString(text)
        show(NOTICE, notification(context.getString(title)).setContentText(said).setStyle(NotificationCompat.BigTextStyle().bigText(said)).setAutoCancel(true).build())
    }

    private fun notification(title: String) = NotificationCompat.Builder(context, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle(title)
        .setSilent(true)
        .setContentIntent(PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE))

    fun show(id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) manager.notify(id, notification)
    }

    fun done() = manager.cancel(PROGRESS)

    companion object {
        const val PROGRESS = 203
        private const val NOTICE = 204
        private const val CHANNEL = "downloads"
    }
}

/** "Pause" in the notification. */
class PauseDownloads : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = context.container.downloads.pause()
}
