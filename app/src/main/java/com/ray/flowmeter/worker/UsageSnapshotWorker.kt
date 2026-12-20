package com.ray.flowmeter.worker

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ray.flowmeter.data.UsageSnapshotRecorder
import java.util.concurrent.TimeUnit

// Persists completed usage days into Room so per-app history survives beyond Android's 90-day window.
class UsageSnapshotWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        return try {
            UsageSnapshotRecorder.snapshotMissingDays(applicationContext)
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

object UsageSnapshotScheduler {
    private const val PERIODIC_WORK_NAME = "usage_history_snapshot_periodic"
    private const val BACKFILL_WORK_NAME = "usage_history_snapshot_backfill"

    fun schedule(context: Context) {
        val workManager = WorkManager.getInstance(context)

        val periodicRequest = PeriodicWorkRequestBuilder<UsageSnapshotWorker>(24, TimeUnit.HOURS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        workManager.enqueueUniquePeriodicWork(PERIODIC_WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, periodicRequest)

        // Also snapshot on app open (fills any missed days immediately instead of waiting for the daily run).
        val backfillRequest = OneTimeWorkRequestBuilder<UsageSnapshotWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        workManager.enqueueUniqueWork(BACKFILL_WORK_NAME, ExistingWorkPolicy.KEEP, backfillRequest)
    }
}
