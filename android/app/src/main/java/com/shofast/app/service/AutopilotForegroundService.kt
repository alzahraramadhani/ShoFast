package com.shofast.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.shofast.app.data.local.QueueDao
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.worker.PreDownloadScheduler
import com.shofast.app.domain.autopilot.AutopilotExecutionHandler
import com.shofast.app.domain.autopilot.AutopilotNotificationHelper
import com.shofast.app.domain.autopilot.KeyguardGateResult
import com.shofast.app.domain.autopilot.KeyguardPromptManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject

/**
 * Android 14+ (`foregroundServiceType="specialUse"`) ForegroundService that validates
 * the target queue item, holds a bounded `PARTIAL_WAKE_LOCK`, and delegates execution
 * to [AutopilotExecutionHandler] (extended with Daily Phone Keyguard flow in Micro-Step 6.4).
 */
@AndroidEntryPoint
class AutopilotForegroundService : Service() {

    @Inject
    lateinit var queueDao: QueueDao

    @Inject
    lateinit var securePrefs: SecurePrefsManager

    @Inject
    lateinit var mediaStoreHelper: MediaStoreHelper

    @Inject
    lateinit var preDownloadScheduler: PreDownloadScheduler

    @Inject
    lateinit var notificationHelper: AutopilotNotificationHelper

    @Inject
    lateinit var keyguardPromptManager: KeyguardPromptManager

    @Inject
    lateinit var executionHandler: AutopilotExecutionHandler

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must enter foreground immediately on Android 8-15 to avoid ForegroundServiceDidNotStartInTimeException
        val initialNotif = notificationHelper.buildForegroundServiceNotification(
            sequenceNumber = null,
            statusText = "Memvalidasi jadwal posting ShoFast...",
        )
        startForegroundCompat(initialNotif)

        val queueId = intent?.getStringExtra(EXTRA_QUEUE_ID)?.trim()
        val triggerSource = intent?.getStringExtra(EXTRA_TRIGGER_SOURCE)?.trim()
            ?.takeIf { it.isNotEmpty() } ?: "exact_alarm"

        if (queueId.isNullOrEmpty()) {
            stopServiceCleanly(startId)
            return START_NOT_STICKY
        }

        if (!activeQueueIdRef.compareAndSet(null, queueId)) {
            // Another queue item is currently running; do not interrupt it
            return START_NOT_STICKY
        }

        serviceScope.launch {
            try {
                acquirePartialWakeLock()
                processQueueItem(queueId, triggerSource)
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                // Swallow unexpected errors cleanly after releasing resources
            } finally {
                activeQueueIdRef.compareAndSet(queueId, null)
                releaseWakeLockSafely()
                stopServiceCleanly(startId)
            }
        }

        return START_NOT_STICKY
    }

    internal suspend fun processQueueItem(
        queueId: String,
        triggerSource: String,
    ): Boolean {
        val currentDeviceId = securePrefs.getDeviceId()?.takeIf { it.isNotBlank() } ?: return false
        val itemWithProducts = queueDao.getQueueWithProducts(queueId) ?: return false
        val item = itemWithProducts.item

        // Strict device ownership & status validation (Anti-Bot + Multi-Device Isolation)
        if (item.targetDeviceId != currentDeviceId) return false
        if (item.status != "ready") {
            if (item.status == "scheduled") {
                preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
                    queueId = item.id,
                    expedited = true,
                    reason = "fgs_status_scheduled",
                )
            }
            return false
        }

        val localPath = item.localFilePath?.trim().orEmpty()
        val localFile = if (localPath.isNotEmpty()) File(localPath) else null
        val validMp4 = localFile != null &&
            mediaStoreHelper.isInsideAppSandbox(localFile) &&
            localFile.exists() &&
            localFile.isFile &&
            localFile.length() > 0L

        if (!validMp4) {
            preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
                queueId = item.id,
                expedited = true,
                reason = "fgs_missing_local_mp4",
            )
            return false
        }

        // Update foreground notification with the actual Video #N sequence number
        val updatedNotif = notificationHelper.buildForegroundServiceNotification(
            sequenceNumber = item.sequenceNumber,
            statusText = "Menyiapkan eksekusi Video #${item.sequenceNumber}...",
        )
        runCatching { startForegroundCompat(updatedNotif) }

        // Daily Phone Keyguard Flow (Micro-Step 6.4): wait up to 10m if screen is locked
        return when (keyguardPromptManager.awaitUnlockOrHandleTimeout(item)) {
            is KeyguardGateResult.AlreadyUnlocked,
            is KeyguardGateResult.UnlockedWithinGraceWindow,
            -> {
                executionHandler.onReadyToExecute(
                    itemWithProducts = itemWithProducts,
                    triggerSource = triggerSource,
                )
                true
            }

            is KeyguardGateResult.TimedOutRetryScheduled,
            is KeyguardGateResult.TimedOutMaxRetriesExceeded,
            -> false
        }
    }

    private fun startForegroundCompat(notification: android.app.Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                AutopilotNotificationHelper.NOTIFICATION_ID_FGS,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(AutopilotNotificationHelper.NOTIFICATION_ID_FGS, notification)
        }
    }

    private fun acquirePartialWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
        wakeLock = lock
    }

    private fun releaseWakeLockSafely() {
        val lock = wakeLock
        wakeLock = null
        runCatching {
            if (lock != null && lock.isHeld) {
                lock.release()
            }
        }
    }

    private fun stopServiceCleanly(startId: Int) {
        runCatching {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        stopSelf(startId)
    }

    override fun onDestroy() {
        activeQueueIdRef.set(null)
        serviceScope.cancel()
        releaseWakeLockSafely()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_QUEUE_ID = "extra_queue_id"
        const val EXTRA_TRIGGER_SOURCE = "extra_trigger_source"
        private const val WAKE_LOCK_TAG = "ShoFast:AutopilotWakeLock"
        private const val WAKE_LOCK_TIMEOUT_MS = 12L * 60L * 1000L // 12 minutes safety cap

        private val activeQueueIdRef = AtomicReference<String?>(null)

        fun currentActiveQueueId(): String? = activeQueueIdRef.get()

        fun buildStartIntent(
            context: Context,
            queueId: String,
            triggerSource: String = "exact_alarm",
        ): Intent = Intent(context, AutopilotForegroundService::class.java).apply {
            putExtra(EXTRA_QUEUE_ID, queueId)
            putExtra(EXTRA_TRIGGER_SOURCE, triggerSource)
        }

        fun startForQueueItem(
            context: Context,
            queueId: String,
            triggerSource: String = "exact_alarm",
        ) {
            val intent = buildStartIntent(context, queueId, triggerSource)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
