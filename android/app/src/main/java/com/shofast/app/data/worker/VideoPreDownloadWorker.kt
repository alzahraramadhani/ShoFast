package com.shofast.app.data.worker

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.shofast.app.domain.autopilot.AutopilotNotificationHelper
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException

/**
 * WorkManager worker performing background offline-mutation replay, queue delta sync,
 * per-device eager MP4 + thumbnail pre-download with SHA-256 verification, and alarm reconciliation.
 *
 * Enforces [VideoPreDownloadCoordinator.MAX_WORK_RETRY_ATTEMPTS] (5 attempts): if exhausted,
 * keeps items in `scheduled` status with a warning log and returns `Result.success()` so the
 * next periodic/event sync cycle retries cleanly.
 */
@HiltWorker
class VideoPreDownloadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val coordinator: VideoPreDownloadCoordinator,
    private val notificationHelper: AutopilotNotificationHelper,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notification = notificationHelper.buildPreDownloadNotification()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                AutopilotNotificationHelper.NOTIFICATION_ID_PRE_DOWNLOAD_FGS,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(
                AutopilotNotificationHelper.NOTIFICATION_ID_PRE_DOWNLOAD_FGS,
                notification,
            )
        }
    }

    override suspend fun doWork(): Result {
        val targetQueueId = inputData.getString(KEY_TARGET_QUEUE_ID)?.takeIf { it.isNotBlank() }
        val triggerReason = inputData.getString(KEY_TRIGGER_REASON).orEmpty().ifBlank { "worker" }

        return try {
            when (
                coordinator.runSyncAndPreDownload(
                    targetQueueId = targetQueueId,
                    attemptNumber = runAttemptCount,
                    maxAttempts = VideoPreDownloadCoordinator.MAX_WORK_RETRY_ATTEMPTS,
                    triggerReason = triggerReason,
                )
            ) {
                is PreDownloadRunOutcome.Completed -> Result.success()
                is PreDownloadRunOutcome.RetryNeeded -> Result.retry()
                is PreDownloadRunOutcome.RetriesExhausted -> Result.success()
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: Exception) {
            if (runAttemptCount + 1 >= VideoPreDownloadCoordinator.MAX_WORK_RETRY_ATTEMPTS) {
                Result.success()
            } else {
                Result.retry()
            }
        }
    }

    companion object {
        const val KEY_TARGET_QUEUE_ID = "target_queue_id"
        const val KEY_TRIGGER_REASON = "trigger_reason"
    }
}
