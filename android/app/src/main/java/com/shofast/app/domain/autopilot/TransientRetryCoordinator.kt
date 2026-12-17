package com.shofast.app.domain.autopilot

import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.DeviceSettingsDao
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.repository.ShoFastRepository
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.time.Instant
import java.util.Random
import javax.inject.Inject
import javax.inject.Singleton

sealed interface TransientRetryOutcome {
    data class RetryScheduled(
        val nextRetryAt: Instant,
        val retryCount: Int,
        val autoRetryMax: Int,
    ) : TransientRetryOutcome

    data class MaxRetriesExceededFailed(
        val retryCount: Int,
        val autoRetryMax: Int,
    ) : TransientRetryOutcome

    data class SkippedAlreadyTerminal(
        val latestStatus: String?,
    ) : TransientRetryOutcome
}

/**
 * Unified transient auto-retry coordinator (`Docs/05` Section 7 & Micro-Step 7.5) shared by:
 * 1. `AutopilotStateMachine` transient failures (watchdogs >25s, network hiccups, unknown popups)
 * 2. `KeyguardPromptManager` (`SCREEN_LOCKED_TIMEOUT`)
 * 3. Crash Recovery (`processing` items stuck `> 5m` detected on boot or cold startup)
 *
 * Guarantees:
 * - Always clears `is_immediate = 0` so crashed/failed items never loop immediately.
 * - Always sweeps/deletes any orphan JIT `MediaStore` copy while strictly preserving the
 *   app-private staging MP4.
 * - Schedules `+5m + SecureRandom jitter (20..90s)` while `retryCount < autoRetryMax` (default 2).
 * - Marks `failed` + cancels alarms + posts high-priority error notification once `retryCount >= autoRetryMax`
 *   to prevent infinite crash/retry loops.
 */
@Singleton
class TransientRetryCoordinator internal constructor(
    private val deviceSettingsDao: DeviceSettingsDao,
    private val repository: ShoFastRepository,
    private val mediaStoreHelper: MediaStoreHelper,
    private val notificationHelper: AutopilotNotificationHelper,
    private val clockProvider: () -> Instant,
    private val random: Random,
) {

    @Inject
    constructor(
        deviceSettingsDao: DeviceSettingsDao,
        repository: ShoFastRepository,
        mediaStoreHelper: MediaStoreHelper,
        notificationHelper: AutopilotNotificationHelper,
    ) : this(
        deviceSettingsDao = deviceSettingsDao,
        repository = repository,
        mediaStoreHelper = mediaStoreHelper,
        notificationHelper = notificationHelper,
        clockProvider = { Instant.now() },
        random = SecureRandom(),
    )

    suspend fun handleTransientFailure(
        item: QueueEntity,
        stepName: String,
        reason: String,
        scheduleAlarm: (queueId: String, triggerAtMs: Long) -> Unit,
        cancelAlarm: (queueId: String) -> Unit,
        redactedNodeDump: String? = null,
        errorNotificationTitle: String = "Gagal Memposting Video #${item.sequenceNumber}",
        errorNotificationMessage: String = "$reason Batas auto-retry tercapai. Cek tab Gagal di ShoFast.",
    ): TransientRetryOutcome = withContext(NonCancellable) {
        // Sweep any orphan JIT MediaStore copy; strictly preserve app-private staging MP4
        runCatching { mediaStoreHelper.deletePublishedMediaOnly(item.id) }

        // Guard against stale snapshots (e.g., item completed, cancelled, or deleted during a 10m keyguard wait)
        val latestItem = runCatching { repository.getQueueItemWithProducts(item.id)?.item }.getOrNull()
        if (latestItem == null || latestItem.status in TERMINAL_STATUSES) {
            runCatching { cancelAlarm(item.id) }
            return@withContext TransientRetryOutcome.SkippedAlreadyTerminal(latestStatus = latestItem?.status)
        }

        val effectiveRetryCount = maxOf(item.retryCount, latestItem.retryCount)
        val settings = runCatching { deviceSettingsDao.getSettings(latestItem.targetDeviceId) }.getOrNull()
        val autoRetryMax = (settings?.autoRetryMax ?: DEFAULT_AUTO_RETRY_MAX).coerceIn(0, MAX_AUTO_RETRY_CAP)
        val now = clockProvider()

        if (effectiveRetryCount < autoRetryMax) {
            val nextRetryCount = effectiveRetryCount + 1
            val jitterSeconds = computeRetryJitterSeconds(random)
            val nextRetryAt = now.plusSeconds(RETRY_BASE_DELAY_SECONDS + jitterSeconds)
            val nextRetryUtc = CanonicalTimestamp.formatUtc(nextRetryAt)

            repository.scheduleTransientRetryOfflineFirst(
                queueId = latestItem.id,
                newScheduledAtUtc = nextRetryUtc,
                newRetryCount = nextRetryCount,
                errorMessage = "$stepName: $reason (auto-retry $nextRetryCount/$autoRetryMax).",
            )
            scheduleAlarm(latestItem.id, nextRetryAt.toEpochMilli())

            runCatching {
                repository.recordLocalLogOfflineFirst(
                    stepName = stepName,
                    status = "warning",
                    message = "Video #${latestItem.sequenceNumber}: $reason — auto-retry $nextRetryCount/$autoRetryMax " +
                        "dijadwalkan +5 menit (+${jitterSeconds}d jitter).",
                    queueItemId = latestItem.id,
                    debugNodeDump = redactedNodeDump,
                )
            }

            TransientRetryOutcome.RetryScheduled(
                nextRetryAt = nextRetryAt,
                retryCount = nextRetryCount,
                autoRetryMax = autoRetryMax,
            )
        } else {
            val failReason = "$stepName: $reason (batas auto-retry $autoRetryMax tercapai)."
            repository.updateQueueStatusOfflineFirst(
                queueId = latestItem.id,
                newStatus = "failed",
                errorMessage = failReason,
            )
            cancelAlarm(latestItem.id)

            runCatching {
                repository.recordLocalLogOfflineFirst(
                    stepName = stepName,
                    status = "error",
                    message = "Video #${latestItem.sequenceNumber} gagal setelah batas auto-retry ($autoRetryMax): $reason",
                    queueItemId = latestItem.id,
                    debugNodeDump = redactedNodeDump,
                )
            }

            notificationHelper.showAutopilotErrorNotification(
                sequenceNumber = latestItem.sequenceNumber,
                title = errorNotificationTitle,
                message = errorNotificationMessage,
            )

            TransientRetryOutcome.MaxRetriesExceededFailed(
                retryCount = effectiveRetryCount,
                autoRetryMax = autoRetryMax,
            )
        }
    }

    companion object {
        const val DEFAULT_AUTO_RETRY_MAX = 2
        const val MAX_AUTO_RETRY_CAP = 5
        const val RETRY_BASE_DELAY_SECONDS = 5L * 60L // 5 minutes
        const val RETRY_JITTER_MIN_SECONDS = 20L
        const val RETRY_JITTER_MAX_SECONDS = 90L
        private val TERMINAL_STATUSES = setOf("completed", "cancelled")

        internal fun computeRetryJitterSeconds(rng: Random): Long {
            val span = (RETRY_JITTER_MAX_SECONDS - RETRY_JITTER_MIN_SECONDS + 1L).toInt()
            return RETRY_JITTER_MIN_SECONDS + rng.nextInt(span).toLong()
        }
    }
}
