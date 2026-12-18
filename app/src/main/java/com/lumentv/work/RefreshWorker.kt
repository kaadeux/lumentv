package com.lumentv.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkManager
import androidx.work.WorkerParameters

/**
 * The hourly background reload of versions before 2.6.57, now cancelled: it could reload a list in the middle of an
 * episode. Kept so a run still queued on an updated device finds its class, does nothing and is cancelled.
 */
class RefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = Result.success()

    companion object {
        private const val NAME = "auto-refresh"

        fun cancel(context: Context) { WorkManager.getInstance(context).cancelUniqueWork(NAME) }
    }
}
