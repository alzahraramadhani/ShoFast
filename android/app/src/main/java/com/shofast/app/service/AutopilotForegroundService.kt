package com.shofast.app.service

import android.app.Notification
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
import com.shofast.app.domain.autopilot.DndAppGateManager
import com.shofast.app.domain.autopilot.DndAppGateResult
import com.shofast.app.domain.autopilot.KeyguardGateResult
import com.shofast.app.domain.autopilot.KeyguardPromptManager
import com.shofast.app.ui.wake.AndroidWakeScreenController
import com.shofast.app.ui.wake.WakeScreenController
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

    @Inject
    lateinit var dndAppGateManager: DndAppGateManager

    internal var wakeScreenControllerOverride: WakeScreenController? = null

    private fun resolveWakeScreenController(): WakeScreenController =
        wakeScreenControllerOverride ?: AndroidWakeScreenController(this)

    private fun resolveDndAppGateManager(): DndAppGateManager? =
        if (::dndAppGateManager.isInitialized) dndAppGateManager else null

    private fun updateForegroundNotification(sequenceNumber: Long, statusText: String) {
        val updatedNotif = notificationHelper.buildForegroundServiceNotification(
            sequenceNumber = sequenceNumber,
            statusText = statusText,
        )
        lastForegroundNotification = updatedNotif
        runCatching { startForegroundCompat(updatedNotif) }
    }

    private data class QueuedExecution(
        val queueId: String,
        val triggerSource: String,
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queueLock = Any()
    private val pendingQueue = ArrayDeque<QueuedExecution>()
    private var runnerJob: Job? = null
    private var latestStartId: Int = -1

    @Volatile
    private var lastForegroundNotification: Notification? = null

    @Volatile
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must enter foreground immediately on Android 8-15 to avoid ForegroundServiceDidNotStartInTimeException.
        // Reuse the active item's notification if already running so arriving intents never clobber it.
        val foregroundNotif = lastForegroundNotification
            ?: notificationHelper.buildForegroundServiceNotification(
                sequenceNumber = null,
                statusText = "Memvalidasi jadwal posting ShoFast...",
            ).also { lastForegroundNotification = it }
        startForegroundCompat(foregroundNotif)

        val queueId = intent?.getStringExtra(EXTRA_QUEUE_ID)?.trim()
        val triggerSource = intent?.getStringExtra(EXTRA_TRIGGER_SOURCE)?.trim()
            ?.takeIf { it.isNotEmpty() } ?: "exact_alarm"

        var shouldStopImmediately = false
        var stopId = startId
        synchronized(queueLock) {
            latestStartId = startId
            if (queueId.isNullOrEmpty()) {
                if (runnerJob?.isActive != true && pendingQueue.isEmpty()) {
                    shouldStopImmediately = true
                    stopId = latestStartId
                }
            } else {
                val alreadyActiveOrQueued = activeQueueIdRef.get() == queueId ||
                    pendingQueue.any { it.queueId == queueId }
                if (!alreadyActiveOrQueued) {
                    pendingQueue.addLast(QueuedExecution(queueId, triggerSource))
                }
                if (runnerJob?.isActive != true) {
                    runnerJob = launchQueueDrainLoop()
                }
            }
        }

        if (shouldStopImmediately) {
            lastForegroundNotification = null
            stopServiceCleanly(stopId)
        }

        return START_NOT_STICKY
    }

    private fun launchQueueDrainLoop(): Job = serviceScope.launch {
        try {
            while (true) {
                val next: QueuedExecution?
                var stopIdToFinish = -1
                synchronized(queueLock) {
                    next = pendingQueue.removeFirstOrNull()
                    if (next == null) {
                        activeQueueIdRef.set(null)
                        lastForegroundNotification = null
                        stopIdToFinish = latestStartId
                        runnerJob = null
                    } else {
                        activeQueueIdRef.set(next.queueId)
                    }
                }

                if (next == null) {
                    releaseWakeLockSafely()
                    if (stopIdToFinish >= 0) {
                        stopServiceCleanly(stopIdToFinish)
                    }
                    break
                }

                try {
                    acquirePartialWakeLock()
                    processQueueItem(next.queueId, next.triggerSource)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (_: Exception) {
                    // Swallow unexpected errors cleanly and proceed to any queued items
                } finally {
                    activeQueueIdRef.compareAndSet(next.queueId, null)
                }
            }
        } finally {
            activeQueueIdRef.set(null)
            releaseWakeLockSafely()
        }
    }

    internal suspend fun awaitQueueDrainForTest() {
        while (true) {
            val job = synchronized(queueLock) { runnerJob } ?: break
            job.join()
        }
    }

    internal suspend fun processQueueItem(
        queueId: String,
        triggerSource: String,
    ): Boolean {
        val currentDeviceId = securePrefs.getDeviceId()?.takeIf { it.isNotBlank() } ?: return false
        var itemWithProducts = queueDao.getQueueWithProducts(queueId) ?: return false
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
        updateForegroundNotification(
            sequenceNumber = item.sequenceNumber,
            statusText = "Menyiapkan eksekusi Video #${item.sequenceNumber}...",
        )

        // Pre-wake Do-Not-Disturb App Gate: if unlocked & user is using a DND app (Banking/Maps/Camera/Game),
        // wait/defer WITHOUT launching WakeActivity or interrupting the user's screen.
        val dndGate = resolveDndAppGateManager()?.takeIf { it.shouldCheckGate(triggerSource) }
        if (dndGate != null && !keyguardPromptManager.isKeyguardLocked()) {
            val preWakeDndResult = dndGate.awaitDndAppClosedOrDefer(
                item = itemWithProducts.item,
                triggerSource = triggerSource,
                onWaitingStatusUpdate = { statusText ->
                    updateForegroundNotification(itemWithProducts.item.sequenceNumber, statusText)
                },
            )
            when (preWakeDndResult) {
                is DndAppGateResult.DeferredUntilClosed,
                is DndAppGateResult.AbortedItemNoLongerEligible,
                -> return false

                is DndAppGateResult.ClearedAfterWait -> {
                    itemWithProducts = queueDao.getQueueWithProducts(queueId) ?: return false
                    if (itemWithProducts.item.status != "ready") return false
                    updateForegroundNotification(
                        sequenceNumber = itemWithProducts.item.sequenceNumber,
                        statusText = "Menyiapkan eksekusi Video #${itemWithProducts.item.sequenceNumber}...",
                    )
                }

                is DndAppGateResult.Clear -> Unit
            }
        }

        // Wake lock-screen cleanly (API 26/27+ compat, no USE_FULL_SCREEN_INTENT) BEFORE
        // KeyguardPromptManager posts the high-priority unlock notification, and auto-finish
        // WakeActivity immediately once unlocked (Overlay takes over FLAG_KEEP_SCREEN_ON).
        val wakeController = resolveWakeScreenController()
        wakeController.wakeLockScreen()

        // Daily Phone Keyguard Flow (Micro-Step 6.4): wait up to 10m if screen is locked
        val gateResult = try {
            keyguardPromptManager.awaitUnlockOrHandleTimeout(itemWithProducts.item)
        } finally {
            wakeController.dismissWakeActivity()
        }

        return when (gateResult) {
            is KeyguardGateResult.AlreadyUnlocked,
            is KeyguardGateResult.UnlockedWithinGraceWindow,
            -> {
                if (gateResult is KeyguardGateResult.UnlockedWithinGraceWindow && dndGate != null) {
                    val postUnlockDndResult = dndGate.awaitDndAppClosedOrDefer(
                        item = itemWithProducts.item,
                        triggerSource = triggerSource,
                        onWaitingStatusUpdate = { statusText ->
                            updateForegroundNotification(itemWithProducts.item.sequenceNumber, statusText)
                        },
                    )
                    when (postUnlockDndResult) {
                        is DndAppGateResult.DeferredUntilClosed,
                        is DndAppGateResult.AbortedItemNoLongerEligible,
                        -> return false

                        is DndAppGateResult.ClearedAfterWait -> {
                            itemWithProducts = queueDao.getQueueWithProducts(queueId) ?: return false
                            if (itemWithProducts.item.status != "ready") return false
                        }

                        is DndAppGateResult.Clear -> Unit
                    }
                }
                executionHandler.onReadyToExecute(
                    itemWithProducts = itemWithProducts,
                    triggerSource = triggerSource,
                )
                true
            }

            is KeyguardGateResult.TimedOutRetryScheduled,
            is KeyguardGateResult.TimedOutMaxRetriesExceeded,
            is KeyguardGateResult.AbortedItemNoLongerEligible,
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
        activeWakeLockReleaserRef.set { releaseWakeLockSafely() }
    }

    private fun releaseWakeLockSafely() {
        activeWakeLockReleaserRef.set(null)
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
        synchronized(queueLock) {
            pendingQueue.clear()
            runnerJob = null
        }
        activeQueueIdRef.set(null)
        lastForegroundNotification = null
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
        private val activeWakeLockReleaserRef = AtomicReference<(() -> Unit)?>(null)

        fun currentActiveQueueId(): String? = activeQueueIdRef.get()

        fun releaseActiveWakeLockNow() {
            activeWakeLockReleaserRef.getAndSet(null)?.invoke()
        }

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
