package com.wscanplus.android.service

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
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.wscanplus.android.core.AppPreferences
import com.wscanplus.android.core.UpdateChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * UpdateCheckScheduler – manages OS-level periodic GitHub release update checks via [JobScheduler]
 * with zero extra dependencies and zero restricted permissions.
 */
object UpdateCheckScheduler {
    private const val TAG = "UpdateCheckScheduler"
    const val JOB_ID = 4102

    /**
     * Synchronizes the OS periodic [JobScheduler] job with current user preferences
     * (auto-update toggle + selected timeframe).
     */
    fun syncSchedule(context: Context): Boolean {
        val appContext = context.applicationContext
        val scheduler = try {
            appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
        } catch (_: Exception) {
            null
        } ?: return false

        val autoEnabled = AppPreferences.isFeatureEnabled(
            appContext,
            AppPreferences.KEY_FEATURE_AUTO_UPDATE,
            default = true
        )
        val interval = AppPreferences.getUpdateCheckInterval(appContext)

        if (!autoEnabled || interval == AppPreferences.UpdateCheckInterval.MANUAL || interval.intervalMs <= 0L) {
            scheduler.cancel(JOB_ID)
            Log.i(TAG, "Periodic update checks disabled (autoEnabled=$autoEnabled, interval=${interval.displayName})")
            return false
        }

        val periodMs = maxOf(interval.intervalMs, JobInfo.getMinPeriodMillis())
        val flexMs = maxOf(periodMs / 4L, JobInfo.getMinFlexMillis())

        val jobInfo = JobInfo.Builder(
            JOB_ID,
            ComponentName(appContext, UpdateCheckJobService::class.java)
        )
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(periodMs, flexMs)
            .build()

        val result = scheduler.schedule(jobInfo)
        val scheduled = result == JobScheduler.RESULT_SUCCESS
        Log.i(
            TAG,
            "Periodic update job schedule=${if (scheduled) "OK" else "FAILED"} interval=${interval.displayName}"
        )
        return scheduled
    }
}

/**
 * UpdateCheckJobService – periodic background [JobService] that queries GitHub Releases for the
 * user's selected release channel and posts a notification linking to the verified release page.
 */
class UpdateCheckJobService : JobService() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        activeJob = scope.launch {
            try {
                val result = UpdateChecker.check(applicationContext)
                if (result.status == UpdateChecker.UpdateStatus.UPDATE_AVAILABLE &&
                    !result.latestVersion.isNullOrBlank()
                ) {
                    val lastNotified = AppPreferences.getLastNotifiedUpdateTag(applicationContext)
                    if (lastNotified != result.latestVersion) {
                        notifyUpdateAvailable(result)
                        AppPreferences.setLastNotifiedUpdateTag(applicationContext, result.latestVersion)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Background update check failed: ${e.message}")
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        activeJob?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notifyUpdateAvailable(result: UpdateChecker.UpdateResult) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }

        val safeUrl = UpdateChecker.sanitizeGitHubUrl(result.apkDownloadUrl ?: result.releaseUrl)
            ?: return

        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "App Updates",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Notifications when a new wscan+ GitHub release is available"
        }
        nm.createNotificationChannel(channel)

        val openIntent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val channelBadge = (result.matchedChannel ?: result.selectedChannel).displayName
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("wscan+ v${result.latestVersion} available ($channelBadge)")
            .setContentText("Tap to open GitHub release for ${result.repository}")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        nm.notify(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val TAG = "UpdateCheckJobService"
        private const val CHANNEL_ID = "wscanplus_updates"
        private const val NOTIFICATION_ID = 1042
    }
}
