package com.shofast.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.shofast.app.data.local.QueueDao
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.worker.PreDownloadScheduler
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

/**
 * Receives ExactAlarm broadcasts for scheduled ShoFast queue items.
 *
 * Strictly verifies that the triggered item belongs to the currently paired `currentDeviceId`,
 * has status `ready`, and has a valid staged MP4 before starting [AutopilotForegroundService].
 */
@AndroidEntryPoint
class ExactAlarmReceiver : BroadcastReceiver() {

    @Inject
    lateinit var queueDao: QueueDao

    @Inject
    lateinit var securePrefs: SecurePrefsManager

    @Inject
    lateinit var mediaStoreHelper: MediaStoreHelper

    @Inject
    lateinit var preDownloadScheduler: PreDownloadScheduler

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_EXECUTE_QUEUE_ITEM) return
        val queueId = intent.getStringExtra(EXTRA_QUEUE_ID)?.trim()
        if (queueId.isNullOrEmpty()) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                handleAlarmTrigger(
                    context = appContext,
                    queueId = queueId,
                    serviceStarter = { ctx, qId, source ->
                        AutopilotForegroundService.startForQueueItem(ctx, qId, source)
                    },
                )
            } catch (_: Exception) {
                // Never crash receiver process
            } finally {
                pendingResult.finish()
            }
        }
    }

    internal suspend fun handleAlarmTrigger(
        context: Context,
        queueId: String,
        serviceStarter: (Context, String, String) -> Unit,
    ): AlarmTriggerDecision {
        val currentDeviceId = securePrefs.getDeviceId()?.takeIf { it.isNotBlank() }
            ?: return AlarmTriggerDecision.IGNORED_NOT_PAIRED

        val item = queueDao.getQueueWithProducts(queueId)?.item
            ?: return AlarmTriggerDecision.IGNORED_NOT_FOUND

        if (item.targetDeviceId != currentDeviceId) {
            return AlarmTriggerDecision.IGNORED_WRONG_DEVICE
        }

        if (item.status != "ready") {
            if (item.status == "scheduled") {
                preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
                    queueId = item.id,
                    expedited = true,
                    reason = "alarm_item_not_downloaded",
                )
                return AlarmTriggerDecision.ENQUEUED_MISSING_DOWNLOAD
            }
            return AlarmTriggerDecision.IGNORED_INVALID_STATUS
        }

        val localPath = item.localFilePath?.trim().orEmpty()
        val localFile = if (localPath.isNotEmpty()) File(localPath) else null
        val hasValidMp4 = localFile != null &&
            mediaStoreHelper.isInsideAppSandbox(localFile) &&
            localFile.exists() &&
            localFile.isFile &&
            localFile.length() > 0L

        if (!hasValidMp4) {
            preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
                queueId = item.id,
                expedited = true,
                reason = "alarm_missing_mp4_file",
            )
            return AlarmTriggerDecision.ENQUEUED_MISSING_DOWNLOAD
        }

        serviceStarter(context, item.id, "exact_alarm")
        return AlarmTriggerDecision.STARTED_FOREGROUND_SERVICE
    }

    enum class AlarmTriggerDecision {
        STARTED_FOREGROUND_SERVICE,
        ENQUEUED_MISSING_DOWNLOAD,
        IGNORED_NOT_PAIRED,
        IGNORED_NOT_FOUND,
        IGNORED_WRONG_DEVICE,
        IGNORED_INVALID_STATUS,
    }

    companion object {
        const val ACTION_EXECUTE_QUEUE_ITEM = "com.shofast.app.action.EXECUTE_QUEUE_ITEM"
        const val EXTRA_QUEUE_ID = "extra_queue_id"
    }
}
