package com.splitmate.app.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.splitmate.app.MainActivity
import com.splitmate.app.R
import com.splitmate.app.data.SplitMateRoomDatabase
import com.splitmate.app.data.cloud.CloudServices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Whether a SplitMate screen exists / is visible in this process (set by MainActivity). */
object AppUiState {
    @Volatile
    var onScreen: Boolean = false

    @Volatile
    var alive: Boolean = false
}

/** Step 5: shows trip notifications. One per trip; a new one for the same trip replaces the old. */
object TripNotifier {
    const val CHANNEL_ID = "trip_updates"
    const val EXTRA_OPEN_GROUP_ID = "com.splitmate.OPEN_GROUP_ID"

    fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Trip updates", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "New expenses, payments and invites in your trips"
                }
            )
        }
    }

    /** Returns how many notifications were shown (0 when the permission is missing). */
    fun post(context: Context, notifications: List<TripNotification>): Int {
        if (notifications.isEmpty() || !canPost(context)) return 0
        ensureChannel(context)
        val manager = NotificationManagerCompat.from(context)
        var shown = 0
        for (n in notifications) {
            val open = Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_GROUP_ID, n.groupId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pending = PendingIntent.getActivity(
                context,
                n.groupId.hashCode(),
                open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_trip_update)
                .setContentTitle(n.title)
                .setContentText(n.lines.firstOrNull().orEmpty())
                .setStyle(NotificationCompat.BigTextStyle().bigText(n.text))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_SOCIAL)
                .build()
            try {
                manager.notify(n.groupId.hashCode(), notification)
                shown++
            } catch (_: SecurityException) {
                // Permission was withdrawn between the check and the post.
            }
        }
        return shown
    }
}

/** Runs one background check from any entry point (the job, or a test). */
object TripUpdates {
    suspend fun runCheck(context: Context): Int {
        val app = context.applicationContext
        val dao = SplitMateRoomDatabase.getInstance(app).dao()
        val checker = TripUpdateChecker(
            context = app,
            dao = dao,
            store = TripNotificationStore(app),
            uid = runCatching { CloudServices.auth(app).session.value?.uid }.getOrNull(),
            gateway = runCatching { CloudServices.ledger(app) }.getOrNull(),
            isAppOnScreen = { AppUiState.onScreen },
            hasLiveUi = { AppUiState.alive }
        )
        return TripNotifier.post(app, checker.run())
    }

    suspend fun markAllSeen(context: Context) {
        val app = context.applicationContext
        TripUpdateChecker.markAllSeen(app, SplitMateRoomDatabase.getInstance(app).dao(), TripNotificationStore(app))
    }
}

/** The periodic job: about every 15 minutes, only with a network connection, kept across reboots. */
class TripUpdateJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        running = scope.launch {
            try {
                withTimeoutOrNull(RUN_BUDGET_MS) { TripUpdates.runCheck(applicationContext) }
            } catch (_: Throwable) {
                // A failed check is simply retried at the next period.
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        running?.cancel()
        return false
    }

    companion object {
        private const val RUN_BUDGET_MS = 8L * 60L * 1000L
    }
}

object TripUpdateScheduler {
    private const val JOB_ID = 42_005
    const val PERIOD_MS: Long = 15L * 60L * 1000L

    fun ensureScheduled(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, TripUpdateJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(PERIOD_MS)
            .setPersisted(true)
            .build()
        runCatching { scheduler.schedule(job) }
    }
}
