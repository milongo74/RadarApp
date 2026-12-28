package com.radarapp.data.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.radarapp.RadarApplication
import java.util.concurrent.TimeUnit

class RadarAutoUpdateWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? RadarApplication ?: return Result.failure()
        val settings = app.settingsRepository.getCurrent()
        if (!settings.autoUpdateEnabled) return Result.success()

        // Skip if already synced recently within interval
        val intervalMs = TimeUnit.DAYS.toMillis(settings.autoUpdateIntervalDays.toLong().coerceAtLeast(1L))
        val lastSyncMs = app.radarRepository.getLastSyncEpochMs() ?: 0L
        val elapsedMs = System.currentTimeMillis() - lastSyncMs
        if (lastSyncMs > 0L && elapsedMs < intervalMs - TimeUnit.HOURS.toMillis(2)) {
            return Result.success()
        }

        val outcome = app.radarRepository.updateFromOnlineSources(onProgress = {})
        return if (outcome.isSuccess) {
            Result.success()
        } else {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }
}

object RadarSyncScheduler {
    private const val PERIODIC_WORK_NAME = "radar_auto_update_periodic"
    private const val IMMEDIATE_WORK_NAME = "radar_auto_update_if_due"

    /**
     * Configures periodic background sync with WorkManager and, if the database is already
     * older than [intervalDays], enqueues an immediate background sync as soon as network is available.
     * Ideal for car head units that stay powered off between drives.
     */
    suspend fun configureAndCheckIfDue(context: Context) {
        val app = context.applicationContext as? RadarApplication ?: return
        val settings = app.settingsRepository.getCurrent()
        val workManager = WorkManager.getInstance(app)

        if (!settings.autoUpdateEnabled) {
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
            workManager.cancelUniqueWork(IMMEDIATE_WORK_NAME)
            return
        }

        val networkType = if (settings.autoUpdateWifiOnly) {
            NetworkType.UNMETERED
        } else {
            NetworkType.CONNECTED
        }

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(networkType)
            .build()

        val intervalDays = settings.autoUpdateIntervalDays.toLong().coerceIn(1L, 30L)
        val periodicRequest = PeriodicWorkRequestBuilder<RadarAutoUpdateWorker>(
            intervalDays,
            TimeUnit.DAYS
        )
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()

        workManager.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            periodicRequest
        )

        // Opportunistic trigger when car powers on and DB is overdue
        val lastSyncMs = app.radarRepository.getLastSyncEpochMs() ?: 0L
        val intervalMs = TimeUnit.DAYS.toMillis(intervalDays)
        val isOverdue = lastSyncMs == 0L || (System.currentTimeMillis() - lastSyncMs) >= intervalMs
        if (isOverdue) {
            val oneTimeRequest = OneTimeWorkRequestBuilder<RadarAutoUpdateWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
                .build()
            workManager.enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                oneTimeRequest
            )
        }
    }
}
