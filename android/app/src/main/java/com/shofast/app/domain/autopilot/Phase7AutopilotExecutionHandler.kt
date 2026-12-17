package com.shofast.app.domain.autopilot

import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.worker.PreDownloadScheduler
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import com.shofast.app.service.AutopilotForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.time.Instant
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Phase 7 [AutopilotExecutionHandler] orchestrating:
 * 1. 10-second Floating Countdown Overlay (`[Tunda 5 Menit]`, `[Batal]`, `[Jalan Sekarang]`)
 * 2. Offline-first `[Tunda 5 Menit]` (`+5m + 15..45s SecureRandom jitter`) + `ExactAlarmScheduler`
 * 3. Offline-first `[Batal]` auto-reschedule (`rescheduleLocallyOnOverlayCancel`) + `ExactAlarmScheduler`
 *    while preserving staged MP4 (only deleting any JIT MediaStore copy) + best-effort sync
 * 4. Mini Floating HUD (`1/7`..`7/7` + emergency red `[STOP]`) while running [AutopilotStateMachineRunner]
 * 5. Emergency `[STOP]` mid-upload: immediately cancels execution job, releases WakeLock,
 *    deletes JIT MediaStore copy inside `NonCancellable`, preserves staging MP4, reverts status
 *    to `ready` (`is_immediate = 0`), cancels stale alarms, and logs `USER_ABORTED_STOP`.
 */
@Singleton
class Phase7AutopilotExecutionHandler internal constructor(
    private val overlayManager: OverlayCountdownManager,
    private val stateMachineRunner: AutopilotStateMachineRunner,
    private val repository: ShoFastRepository,
    private val mediaStoreHelper: MediaStoreHelper,
    private val exactAlarmScheduler: ExactAlarmScheduler,
    private val preDownloadScheduler: PreDownloadScheduler,
    private val notificationHelper: AutopilotNotificationHelper,
    private val clockProvider: () -> Instant,
    private val random: Random,
    private val wakeLockReleaser: () -> Unit,
    private val countdownSeconds: Int = OverlayCountdownManager.DEFAULT_COUNTDOWN_SECONDS,
    private val countdownTickMs: Long = OverlayCountdownManager.DEFAULT_TICK_INTERVAL_MS,
    private val transientRetryCoordinator: TransientRetryCoordinator? = null,
) : AutopilotExecutionHandler {

    @Inject
    constructor(
        overlayManager: OverlayCountdownManager,
        stateMachineRunner: AutopilotStateMachineRunner,
        repository: ShoFastRepository,
        mediaStoreHelper: MediaStoreHelper,
        exactAlarmScheduler: ExactAlarmScheduler,
        preDownloadScheduler: PreDownloadScheduler,
        notificationHelper: AutopilotNotificationHelper,
        transientRetryCoordinator: TransientRetryCoordinator,
    ) : this(
        overlayManager = overlayManager,
        stateMachineRunner = stateMachineRunner,
        repository = repository,
        mediaStoreHelper = mediaStoreHelper,
        exactAlarmScheduler = exactAlarmScheduler,
        preDownloadScheduler = preDownloadScheduler,
        notificationHelper = notificationHelper,
        clockProvider = { Instant.now() },
        random = SecureRandom(),
        wakeLockReleaser = { AutopilotForegroundService.releaseActiveWakeLockNow() },
        transientRetryCoordinator = transientRetryCoordinator,
    )

    override suspend fun onReadyToExecute(
        itemWithProducts: QueueItemWithProducts,
        triggerSource: String,
    ) {
        val item = itemWithProducts.item

        val decision = overlayManager.awaitCountdownDecision(
            sequenceNumber = item.sequenceNumber,
            videoTitle = item.videoTitle,
            countdownSeconds = countdownSeconds,
            tickIntervalMs = countdownTickMs,
        )

        when (decision) {
            is OverlayCountdownDecision.Snooze5Minutes -> {
                handleOverlaySnooze(item)
            }

            is OverlayCountdownDecision.CancelAutoReschedule -> {
                handleOverlayCancelAutoReschedule(item)
            }

            is OverlayCountdownDecision.PermissionMissing -> {
                handleOverlayPermissionMissing(item)
            }

            is OverlayCountdownDecision.ProceedNow -> {
                executeWithMiniHudAndStopGuard(itemWithProducts)
            }
        }
    }

    private suspend fun handleOverlaySnooze(item: QueueEntity) {
        val now = clockProvider()
        val jitterSec = computeSnoozeJitterSeconds(random)
        val nextAt = now.plusSeconds(SNOOZE_BASE_DELAY_SECONDS + jitterSec)
        val nextAtUtc = CanonicalTimestamp.formatUtc(nextAt)

        // Ensure no stray JIT MediaStore copy remains; staging MP4 stays strictly intact
        runCatching { mediaStoreHelper.deletePublishedMediaOnly(item.id) }

        repository.snoozeQueueItemOfflineFirst(
            queueId = item.id,
            newScheduledAtUtc = nextAtUtc,
        )
        exactAlarmScheduler.scheduleExactAlarm(item.id, nextAt.toEpochMilli())

        runCatching {
            repository.recordLocalLogOfflineFirst(
                stepName = STEP_OVERLAY_SNOOZE_5M,
                status = "info",
                message = "Video #${item.sequenceNumber} ditunda 5 menit (+${jitterSec}d jitter) oleh pengguna via Overlay.",
                queueItemId = item.id,
            )
        }
        triggerBestEffortSync(item.id, reason = "overlay_snooze_5m")
    }

    private suspend fun handleOverlayCancelAutoReschedule(item: QueueEntity) {
        val nowWib = clockProvider().atZone(LocalRandomRescheduler.WIB_ZONE)

        // CRITICAL: Never delete app-private staging MP4 on [Batal] — only remove JIT MediaStore copy if any
        runCatching { mediaStoreHelper.deletePublishedMediaOnly(item.id) }

        val newSlotWib = repository.rescheduleLocallyOnOverlayCancel(
            queueId = item.id,
            nowWib = nowWib,
        )
        exactAlarmScheduler.scheduleExactAlarm(item.id, newSlotWib.toInstant().toEpochMilli())

        runCatching {
            repository.recordLocalLogOfflineFirst(
                stepName = STEP_OVERLAY_CANCEL_RESCHEDULED,
                status = "info",
                message = "Video #${item.sequenceNumber} dibatalkan via Overlay dan dijadwalkan ulang acak ke " +
                    "${newSlotWib.toLocalDate()} ${newSlotWib.toLocalTime()} WIB (file staging dipertahankan).",
                queueItemId = item.id,
            )
        }
        triggerBestEffortSync(item.id, reason = "overlay_batal_reschedule")
    }

    private suspend fun handleOverlayPermissionMissing(item: QueueEntity) {
        runCatching {
            repository.recordLocalLogOfflineFirst(
                stepName = STEP_OVERLAY_PERMISSION_MISSING,
                status = "warning",
                message = "Izin Tampil di Atas Aplikasi (Overlay) tidak aktif saat menjalankan Video #${item.sequenceNumber}.",
                queueItemId = item.id,
            )
        }
        notificationHelper.showAutopilotErrorNotification(
            sequenceNumber = item.sequenceNumber,
            title = "Izin Overlay Diperlukan",
            message = "Aktifkan izin 'Tampil di Atas Aplikasi' untuk menjalankan Video #${item.sequenceNumber}.",
        )
    }

    private suspend fun executeWithMiniHudAndStopGuard(itemWithProducts: QueueItemWithProducts) {
        val item = itemWithProducts.item
        val stopTriggered = AtomicBoolean(false)

        // Keep status='processing' strictly local-only in Room during active execution
        repository.markProcessingLocalOnly(item.id)

        try {
            coroutineScope {
                val executionJobRef = AtomicReference<Deferred<StateMachineExecutionResult>?>(null)

                val hudShown = overlayManager.showMiniHud(
                    sequenceNumber = item.sequenceNumber,
                    initialStep = 1,
                    totalSteps = OverlayCountdownManager.TOTAL_AUTOPILOT_STEPS,
                    initialLabel = "Menyiapkan Shopee...",
                    onEmergencyStop = {
                        if (stopTriggered.compareAndSet(false, true)) {
                            executionJobRef.get()?.cancel(CancellationException(STOP_CANCELLATION_REASON))
                        }
                    },
                )

                if (!hudShown) {
                    // Overlay revoked right after countdown; still allow controlled execution or abort safely
                    handleOverlayPermissionMissing(item)
                    repository.revertItemAfterEmergencyStopLocal(item.id)
                    return@coroutineScope
                }

                val executionJob = async {
                    stateMachineRunner.executeUpload(
                        itemWithProducts = itemWithProducts,
                        onStepProgress = { step, total, label ->
                            overlayManager.updateMiniHudProgress(
                                step = step,
                                totalSteps = total,
                                label = label,
                            )
                        },
                    )
                }
                executionJobRef.set(executionJob)

                // Close race window if [STOP] was tapped right before executionJobRef was assigned
                if (stopTriggered.get()) {
                    executionJob.cancel(CancellationException(STOP_CANCELLATION_REASON))
                }

                val result = try {
                    executionJob.await()
                } catch (ex: CancellationException) {
                    if (stopTriggered.get()) {
                        handleEmergencyStopCleanup(item)
                        return@coroutineScope
                    }
                    throw ex
                }

                // Never revert an item that already confirmed upload & marked completed in STATE_7
                if (stopTriggered.get() && result !is StateMachineExecutionResult.Completed) {
                    handleEmergencyStopCleanup(item)
                    return@coroutineScope
                }

                when (result) {
                    is StateMachineExecutionResult.Completed -> {
                        // STATE_7 already marked completed, deleted MediaStore + staging MP4, and logged success
                    }

                    is StateMachineExecutionResult.HandoffPending -> {
                        // Keeps item ready & preserves staged MP4 cleanly
                        repository.revertItemAfterEmergencyStopLocal(item.id)
                    }

                    is StateMachineExecutionResult.ZeroProductsAborted -> {
                        handleZeroProductsAborted(item, result.message)
                    }

                    is StateMachineExecutionResult.CaptchaOrLoginAborted -> {
                        handleCaptchaOrLoginInstantAbort(
                            item = item,
                            keywordMatched = result.keywordMatched,
                            redactedDump = result.redactedNodeDump,
                        )
                    }

                    is StateMachineExecutionResult.TransientFailure -> {
                        handleTransientStateMachineFailure(item, result)
                    }
                }
            }
        } catch (ex: CancellationException) {
            if (stopTriggered.get()) {
                handleEmergencyStopCleanup(item)
            } else {
                withContext(NonCancellable) {
                    overlayManager.dismiss()
                }
                throw ex
            }
        } finally {
            withContext(NonCancellable) {
                overlayManager.dismiss()
            }
        }
    }

    private suspend fun handleCaptchaOrLoginInstantAbort(
        item: QueueEntity,
        keywordMatched: String,
        redactedDump: String?,
    ) {
        withContext(NonCancellable) {
            val errorMessage = "CAPTCHA_OR_LOGIN_DETECTED: Terdeteksi '$keywordMatched' di layar Shopee — " +
                "otomasi dihentikan seketika tanpa auto-retry."
            runCatching { wakeLockReleaser() }
            // Delete JIT MediaStore copy ONLY — preserve staging MP4
            runCatching { mediaStoreHelper.deletePublishedMediaOnly(item.id) }
            runCatching {
                repository.updateQueueStatusOfflineFirst(
                    queueId = item.id,
                    newStatus = "failed",
                    errorMessage = errorMessage,
                )
            }
            runCatching { exactAlarmScheduler.cancelAlarm(item.id) }
            runCatching {
                repository.recordLocalLogOfflineFirst(
                    stepName = STEP_CAPTCHA_LOGIN_ABORT,
                    status = "error",
                    message = errorMessage,
                    queueItemId = item.id,
                    debugNodeDump = redactedDump,
                )
            }
            runCatching {
                notificationHelper.showCaptchaOrLoginAlertNotification(
                    sequenceNumber = item.sequenceNumber,
                    keywordMatched = keywordMatched,
                )
            }
            triggerBestEffortSync(item.id, reason = "captcha_login_abort")
        }
    }

    private suspend fun handleTransientStateMachineFailure(
        item: QueueEntity,
        failure: StateMachineExecutionResult.TransientFailure,
    ) {
        withContext(NonCancellable) {
            val coordinator = transientRetryCoordinator
            if (coordinator != null) {
                coordinator.handleTransientFailure(
                    item = item,
                    stepName = failure.stepName,
                    reason = failure.reason,
                    scheduleAlarm = { qId, triggerMs -> exactAlarmScheduler.scheduleExactAlarm(qId, triggerMs) },
                    cancelAlarm = { qId -> exactAlarmScheduler.cancelAlarm(qId) },
                    redactedNodeDump = failure.redactedNodeDump,
                )
            } else {
                runCatching { mediaStoreHelper.deletePublishedMediaOnly(item.id) }
                runCatching { repository.revertItemAfterEmergencyStopLocal(item.id) }
                runCatching {
                    repository.recordLocalLogOfflineFirst(
                        stepName = failure.stepName,
                        status = "warning",
                        message = failure.reason,
                        queueItemId = item.id,
                        debugNodeDump = failure.redactedNodeDump,
                    )
                }
            }
            triggerBestEffortSync(item.id, reason = "transient_retry")
        }
    }

    private suspend fun handleZeroProductsAborted(item: QueueEntity, message: String) {
        handleZeroRetryHardFailure(
            item = item,
            stepName = STEP_ZERO_PRODUCTS_ABORTED,
            errorMessage = "ZERO_PRODUCTS_ATTACHED: $message",
            notifTitle = "Upload Video #${item.sequenceNumber} Dibatalkan (0 Produk)",
            notifMessage = "0 produk berhasil disematkan. Perbaiki tautan produk di Studio (file video tetap tersimpan).",
            redactedDump = null,
        )
    }

    private suspend fun handleZeroRetryHardFailure(
        item: QueueEntity,
        stepName: String,
        errorMessage: String,
        notifTitle: String,
        notifMessage: String,
        redactedDump: String?,
    ) {
        withContext(NonCancellable) {
            // Delete JIT MediaStore copy ONLY — preserve app-private staging MP4 so user can fix links in Studio
            runCatching { mediaStoreHelper.deletePublishedMediaOnly(item.id) }
            runCatching {
                repository.updateQueueStatusOfflineFirst(
                    queueId = item.id,
                    newStatus = "failed",
                    errorMessage = errorMessage,
                )
            }
            runCatching { exactAlarmScheduler.cancelAlarm(item.id) }
            runCatching {
                repository.recordLocalLogOfflineFirst(
                    stepName = stepName,
                    status = "error",
                    message = errorMessage,
                    queueItemId = item.id,
                    debugNodeDump = redactedDump,
                )
            }
            runCatching {
                notificationHelper.showAutopilotErrorNotification(
                    sequenceNumber = item.sequenceNumber,
                    title = notifTitle,
                    message = notifMessage,
                )
            }
            triggerBestEffortSync(item.id, reason = stepName.lowercase())
        }
    }

    private suspend fun handleEmergencyStopCleanup(item: QueueEntity) {
        withContext(NonCancellable) {
            // 1. Dismiss Mini HUD immediately
            runCatching { overlayManager.dismiss() }
            // 2. Release WakeLock immediately
            runCatching { wakeLockReleaser() }
            // Guard against [STOP] arriving at the exact STATE_7 completion boundary:
            // never revert or log USER_ABORTED_STOP if STATE_7 already persisted 'completed'.
            val latestStatus = runCatching { repository.getQueueItemWithProducts(item.id)?.item?.status }.getOrNull()
            if (latestStatus == "completed") {
                return@withContext
            }
            // 3. Delete JIT MediaStore copy ONLY — strictly preserve app-private staging MP4!
            runCatching { mediaStoreHelper.deletePublishedMediaOnly(item.id) }
            // 4. Revert local Room status to ready with is_immediate = 0 (guarded by status='processing')
            runCatching { repository.revertItemAfterEmergencyStopLocal(item.id) }
            // 5. Cancel any stale exact alarms for this item
            runCatching { exactAlarmScheduler.cancelAlarm(item.id) }
            // 6. Log USER_ABORTED_STOP offline-first
            runCatching {
                repository.recordLocalLogOfflineFirst(
                    stepName = STEP_USER_ABORTED_STOP,
                    status = "warning",
                    message = "Pengguna menekan tombol darurat [STOP] saat memproses Video #${item.sequenceNumber}. " +
                        "Otomasi dihentikan, salinan MediaStore dibersihkan, dan MP4 staging dipertahankan.",
                    queueItemId = item.id,
                )
            }
        }
    }

    private fun triggerBestEffortSync(queueId: String, reason: String) {
        runCatching {
            preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
                queueId = queueId,
                expedited = false,
                reason = reason,
            )
        }
    }

    companion object {
        const val SNOOZE_BASE_DELAY_SECONDS = 5L * 60L // 5 minutes
        const val SNOOZE_JITTER_MIN_SECONDS = 15L
        const val SNOOZE_JITTER_MAX_SECONDS = 45L

        const val STEP_OVERLAY_SNOOZE_5M = "OVERLAY_SNOOZE_5M"
        const val STEP_OVERLAY_CANCEL_RESCHEDULED = "OVERLAY_CANCEL_RESCHEDULED"
        const val STEP_OVERLAY_PERMISSION_MISSING = "OVERLAY_PERMISSION_MISSING"
        const val STEP_USER_ABORTED_STOP = "USER_ABORTED_STOP"
        const val STEP_ZERO_PRODUCTS_ABORTED = "STATE_5_ZERO_PRODUCTS_ABORTED"
        const val STEP_CAPTCHA_LOGIN_ABORT = "CAPTCHA_LOGIN_ABORT"
        private const val STOP_CANCELLATION_REASON = "USER_ABORTED_STOP"

        internal fun computeSnoozeJitterSeconds(rng: Random): Long {
            val span = (SNOOZE_JITTER_MAX_SECONDS - SNOOZE_JITTER_MIN_SECONDS + 1L).toInt()
            return SNOOZE_JITTER_MIN_SECONDS + rng.nextInt(span).toLong()
        }
    }
}
