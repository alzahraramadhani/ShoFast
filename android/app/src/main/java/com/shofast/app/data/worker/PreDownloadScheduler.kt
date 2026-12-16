package com.shofast.app.data.worker

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Schedules immediate one-shot and 15-minute periodic background sync + eager pre-download work.
 */
interface PreDownloadScheduler {
    fun enqueueImmediateSyncAndPreDownload(
        queueId: String? = null,
        expedited: Boolean = false,
        reason: String = "local_action",
    )

    fun ensurePeriodicSyncScheduled()

    fun cancelAllWork()
}

object NoOpPreDownloadScheduler : PreDownloadScheduler {
    override fun enqueueImmediateSyncAndPreDownload(
        queueId: String?,
        expedited: Boolean,
        reason: String,
    ) {
        // Intentional no-op for unit tests
    }

    override fun ensurePeriodicSyncScheduled() {
        // Intentional no-op for unit tests
    }

    override fun cancelAllWork() {
        // Intentional no-op for unit tests
    }
}

/**
 * Callback hook invoked after sync/pre-download completes so ExactAlarms are reconciled immediately.
 * Bound to a no-op stub in Micro-Step 6.2 and to `ExactAlarmScheduler` in Micro-Step 6.3.
 */
interface QueueAlarmReconciler {
    suspend fun reconcileAlarmsForCurrentDevice(reason: String = "sync")
}

@Singleton
class NoOpQueueAlarmReconciler @Inject constructor() : QueueAlarmReconciler {
    override suspend fun reconcileAlarmsForCurrentDevice(reason: String) {
        // Bound to ExactAlarmScheduler in Micro-Step 6.3
    }
}

@Singleton
class WorkManagerPreDownloadScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
) : PreDownloadScheduler {

    private fun workManagerOrNull(): WorkManager? =
        runCatching { WorkManager.getInstance(context) }.getOrNull()

    override fun enqueueImmediateSyncAndPreDownload(
        queueId: String?,
        expedited: Boolean,
        reason: String,
    ) {
        val workManager = workManagerOrNull() ?: return
        val inputData = Data.Builder()
            .putString(VideoPreDownloadWorker.KEY_TRIGGER_REASON, reason)
            .apply {
                if (!queueId.isNullOrBlank()) {
                    putString(VideoPreDownloadWorker.KEY_TARGET_QUEUE_ID, queueId)
                }
            }
            .build()

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val builder = OneTimeWorkRequestBuilder<VideoPreDownloadWorker>()
            .setConstraints(constraints)
            .setInputData(inputData)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                INITIAL_BACKOFF_SECONDS,
                TimeUnit.SECONDS,
            )
            .addTag(TAG_PRE_DOWNLOAD)

        if (expedited) {
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        }

        val uniqueName = if (!queueId.isNullOrBlank()) {
            "$UNIQUE_URGENT_WORK_PREFIX$queueId"
        } else {
            UNIQUE_IMMEDIATE_WORK_NAME
        }

        workManager.enqueueUniqueWork(
            uniqueName,
            ExistingWorkPolicy.REPLACE,
            builder.build(),
        )
    }

    override fun ensurePeriodicSyncScheduled() {
        val workManager = workManagerOrNull() ?: return
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val inputData = Data.Builder()
            .putString(VideoPreDownloadWorker.KEY_TRIGGER_REASON, "periodic_15m")
            .build()

        val periodicRequest = PeriodicWorkRequestBuilder<VideoPreDownloadWorker>(
            PERIODIC_SYNC_INTERVAL_MINUTES,
            TimeUnit.MINUTES,
        )
            .setConstraints(constraints)
            .setInputData(inputData)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                INITIAL_BACKOFF_SECONDS,
                TimeUnit.SECONDS,
            )
            .addTag(TAG_PRE_DOWNLOAD)
            .build()

        workManager.enqueueUniquePeriodicWork(
            UNIQUE_PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            periodicRequest,
        )
    }

    override fun cancelAllWork() {
        val workManager = workManagerOrNull() ?: return
        workManager.cancelAllWorkByTag(TAG_PRE_DOWNLOAD)
    }

    companion object {
        const val TAG_PRE_DOWNLOAD = "shofast_eager_predownload"
        const val UNIQUE_IMMEDIATE_WORK_NAME = "shofast_predownload_immediate"
        const val UNIQUE_URGENT_WORK_PREFIX = "shofast_predownload_urgent_"
        const val UNIQUE_PERIODIC_WORK_NAME = "shofast_periodic_sync_predownload"
        const val PERIODIC_SYNC_INTERVAL_MINUTES = 15L
        private const val INITIAL_BACKOFF_SECONDS = 15L
    }
}
