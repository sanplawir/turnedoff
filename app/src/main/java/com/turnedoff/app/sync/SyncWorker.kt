package com.turnedoff.app.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.turnedoff.app.TurnedOffApp
import com.turnedoff.app.update.AppUpdateChecker
import java.util.concurrent.TimeUnit

class PeriodicNewsSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? TurnedOffApp ?: return Result.failure()
        return try {
            val stats = app.syncRepository.syncAllEnabledFeedsAndQueue()

            // Piggyback a lightweight HTTPS update manifest check while already online
            runCatching {
                val update = app.updateChecker.checkForUpdate().getOrNull()
                if (update != null && AppUpdateChecker.shouldNotifyForVersion(
                        update.versionCode,
                        app.preferences.getLastNotifiedUpdateVersionCode()
                    )
                ) {
                    NotificationHelper.notifyAppUpdateAvailable(app, update)
                    app.preferences.setLastNotifiedUpdateVersionCode(update.versionCode)
                }
                app.preferences.setLastUpdateCheckTimestamp(System.currentTimeMillis())
            }

            if (stats.feedsAttempted > 0 && stats.feedsSucceeded == 0 && stats.queuedAnswered == 0) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (_: Throwable) {
            Result.retry()
        }
    }
}

class QueueFlushWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? TurnedOffApp ?: return Result.failure()
        return try {
            app.syncRepository.flushQueuedQueries()
            Result.success()
        } catch (_: Throwable) {
            Result.retry()
        }
    }
}

object SyncScheduler {
    private const val PERIODIC_WORK_NAME = "turnedoff_periodic_news_sync"
    private const val QUEUE_FLUSH_WORK_NAME = "turnedoff_queue_flush"

    fun schedulePeriodicSync(context: Context, intervalHours: Int, wifiOnly: Boolean) {
        val wm = WorkManager.getInstance(context.applicationContext)
        if (intervalHours <= 0) {
            wm.cancelUniqueWork(PERIODIC_WORK_NAME)
            return
        }

        val networkType = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .setRequiresBatteryNotLow(true)
            .build()

        val request = PeriodicWorkRequestBuilder<PeriodicNewsSyncWorker>(
            intervalHours.toLong().coerceAtLeast(1L),
            TimeUnit.HOURS
        )
            .setConstraints(constraints)
            .build()

        wm.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }

    fun enqueueQueueFlushWhenOnline(context: Context, wifiOnly: Boolean) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .build()

        val request = OneTimeWorkRequestBuilder<QueueFlushWorker>()
            .setConstraints(constraints)
            .build()

        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            QUEUE_FLUSH_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }
}
