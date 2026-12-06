package com.androidharness.app.companion

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.androidharness.app.HarnessApp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/**
 * P18 step 2 — the slow periodic sweep: one think cycle every 4 hours,
 * network CONNECTED only, best-effort (Android may defer it while idle).
 * Never retries: a failed cycle is already audited by the think loop,
 * and retrying would only spend more quota. Scheduled when the master
 * toggle turns ON, cancelled when it turns OFF.
 */
class CompanionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? HarnessApp ?: return Result.failure()
        try {
            app.container.companionThinkLoop.think(CompanionSignal.SWEEP)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Already audited by the think loop; a sweep never fails the work.
        }
        return Result.success()
    }

    companion object {
        const val WORK_NAME = "companion-think"

        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<CompanionWorker>(4, TimeUnit.HOURS)
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .build()
                    )
                    .build()
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}
