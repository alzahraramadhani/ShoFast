package com.shofast.app.domain.autopilot

import android.app.KeyguardManager
import android.content.Context
import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.DeviceSettingsDao
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.service.UserPresentReceiver
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.time.Instant
import java.util.Random
import javax.inject.Inject
import javax.inject.Singleton

sealed interface KeyguardGateResult {
    data object AlreadyUnlocked : KeyguardGateResult

    data class UnlockedWithinGraceWindow(
        val waitedMs: Long,
    ) : KeyguardGateResult

    data class TimedOutRetryScheduled(
        val nextRetryAt: Instant,
        val retryCount: Int,
        val autoRetryMax: Int,
    ) : KeyguardGateResult

    data class TimedOutMaxRetriesExceeded(
        val retryCount: Int,
        val autoRetryMax: Int,
    ) : KeyguardGateResult
}

/**
 * Abstraction over Android [KeyguardManager] and dynamic [UserPresentReceiver] registration
 * so unit tests can deterministically exercise locked/unlocked, race-window unlock, and timeout paths.
 */
interface KeyguardUnlockMonitor {
    fun isKeyguardLocked(): Boolean

    suspend fun awaitUserPresent(graceWindowMs: Long): Boolean
}

internal class AndroidKeyguardUnlockMonitor(
    private val context: Context,
) : KeyguardUnlockMonitor {

    override fun isKeyguardLocked(): Boolean {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return km.isKeyguardLocked
    }

    override suspend fun awaitUserPresent(graceWindowMs: Long): Boolean {
        val unlocked = CompletableDeferred<Unit>()
        val receiver = UserPresentReceiver {
            unlocked.complete(Unit)
        }
        UserPresentReceiver.register(context, receiver)
        try {
            // Close the race window if the user unlocked right before registerReceiver completed
            if (!isKeyguardLocked()) {
                return true
            }
            return withTimeoutOrNull(graceWindowMs) {
                unlocked.await()
                true
            } ?: !isKeyguardLocked()
        } finally {
            UserPresentReceiver.unregisterSafely(context, receiver)
        }
    }
}

/**
 * Implements the Daily Phone Keyguard Flow (Docs/05 Section 4 & Section 7):
 *
 * - Never attempts to bypass lock screen or store user PIN/biometric credentials.
 * - If unlocked (`!isKeyguardLocked`), immediately proceeds to execution/Overlay.
 * - If locked (`isKeyguardLocked`), posts an `IMPORTANCE_HIGH` + `VISIBILITY_PUBLIC` lock-screen
 *   notification (*"Waktunya Posting Video #N — Buka kunci layar untuk memulai"*) and waits up
 *   to 10 minutes for `Intent.ACTION_USER_PRESENT`.
 * - If the 10-minute grace window expires (`SCREEN_LOCKED_TIMEOUT`):
 *   - When `retryCount < autoRetryMax` (from `DeviceSettingsEntity`, default 2): schedules an
 *     auto-retry `+5m + SecureRandom jitter (20–90s)` offline-first via Room + `ExactAlarmScheduler`
 *     + warning log.
 *   - When `retryCount >= autoRetryMax`: marks item `failed` (preserving staged MP4 for manual
 *     Retry in tab `Gagal`), records an unread `error` log (incrementing the error badge), and
 *     posts a high-priority error notification.
 */
@Singleton
class KeyguardPromptManager internal constructor(
    private val unlockMonitor: KeyguardUnlockMonitor,
    private val notificationHelper: AutopilotNotificationHelper,
    private val deviceSettingsDao: DeviceSettingsDao,
    private val repository: ShoFastRepository,
    private val exactAlarmScheduler: ExactAlarmScheduler,
    private val clockProvider: () -> Instant,
    private val random: Random,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        notificationHelper: AutopilotNotificationHelper,
        deviceSettingsDao: DeviceSettingsDao,
        repository: ShoFastRepository,
        exactAlarmScheduler: ExactAlarmScheduler,
    ) : this(
        unlockMonitor = AndroidKeyguardUnlockMonitor(context),
        notificationHelper = notificationHelper,
        deviceSettingsDao = deviceSettingsDao,
        repository = repository,
        exactAlarmScheduler = exactAlarmScheduler,
        clockProvider = { Instant.now() },
        random = SecureRandom(),
    )

    suspend fun awaitUnlockOrHandleTimeout(
        item: QueueEntity,
        graceWindowMs: Long = DEFAULT_GRACE_WINDOW_MS,
    ): KeyguardGateResult {
        if (!unlockMonitor.isKeyguardLocked()) {
            return KeyguardGateResult.AlreadyUnlocked
        }

        val waitStartMs = clockProvider().toEpochMilli()
        notificationHelper.showKeyguardUnlockPromptNotification(item.sequenceNumber)

        val unlocked = try {
            unlockMonitor.awaitUserPresent(graceWindowMs)
        } finally {
            notificationHelper.cancelKeyguardUnlockPromptNotification()
        }

        if (unlocked) {
            val waitedMs = (clockProvider().toEpochMilli() - waitStartMs).coerceAtLeast(0L)
            runCatching {
                repository.recordLocalLogOfflineFirst(
                    stepName = STEP_KEYGUARD_UNLOCKED,
                    status = "info",
                    message = "Layar dibuka oleh pengguna — melanjutkan eksekusi Video #${item.sequenceNumber}.",
                    queueItemId = item.id,
                )
            }
            return KeyguardGateResult.UnlockedWithinGraceWindow(waitedMs = waitedMs)
        }

        return handleScreenLockedTimeout(item)
    }

    private suspend fun handleScreenLockedTimeout(item: QueueEntity): KeyguardGateResult {
        val settings = deviceSettingsDao.getSettings(item.targetDeviceId)
        val autoRetryMax = (settings?.autoRetryMax ?: DEFAULT_AUTO_RETRY_MAX).coerceAtLeast(0)
        val now = clockProvider()

        return if (item.retryCount < autoRetryMax) {
            val nextRetryCount = item.retryCount + 1
            val jitterSeconds = computeRetryJitterSeconds(random)
            val nextRetryAt = now.plusSeconds(RETRY_BASE_DELAY_SECONDS + jitterSeconds)
            val nextRetryUtc = CanonicalTimestamp.formatUtc(nextRetryAt)

            repository.scheduleTransientRetryOfflineFirst(
                queueId = item.id,
                newScheduledAtUtc = nextRetryUtc,
                newRetryCount = nextRetryCount,
                errorMessage = "SCREEN_LOCKED_TIMEOUT: Layar terkunci >10 menit (auto-retry $nextRetryCount/$autoRetryMax).",
            )
            exactAlarmScheduler.scheduleExactAlarm(item.id, nextRetryAt.toEpochMilli())

            runCatching {
                repository.recordLocalLogOfflineFirst(
                    stepName = STEP_SCREEN_LOCKED_TIMEOUT,
                    status = "warning",
                    message = "Layar tetap terkunci >10 menit untuk Video #${item.sequenceNumber}. " +
                        "Auto-retry $nextRetryCount/$autoRetryMax dijadwalkan dalam ~5 menit (+${jitterSeconds}d jitter).",
                    queueItemId = item.id,
                )
            }

            KeyguardGateResult.TimedOutRetryScheduled(
                nextRetryAt = nextRetryAt,
                retryCount = nextRetryCount,
                autoRetryMax = autoRetryMax,
            )
        } else {
            val failReason = "SCREEN_LOCKED_TIMEOUT: Layar terkunci melebihi 10 menit " +
                "(batas auto-retry $autoRetryMax tercapai)."
            repository.updateQueueStatusOfflineFirst(
                queueId = item.id,
                newStatus = "failed",
                errorMessage = failReason,
            )
            exactAlarmScheduler.cancelAlarm(item.id)

            runCatching {
                repository.recordLocalLogOfflineFirst(
                    stepName = STEP_SCREEN_LOCKED_TIMEOUT,
                    status = "error",
                    message = "Video #${item.sequenceNumber} gagal dijalankan karena layar terkunci >10 menit " +
                        "dan batas auto-retry ($autoRetryMax) telah habis. Buka tab Gagal untuk menjalankan ulang.",
                    queueItemId = item.id,
                )
            }

            notificationHelper.showAutopilotErrorNotification(
                sequenceNumber = item.sequenceNumber,
                title = "Gagal Memposting Video #${item.sequenceNumber}",
                message = "Layar terkunci melebihi 10 menit (batas retry tercapai). Cek tab Gagal di ShoFast.",
            )

            KeyguardGateResult.TimedOutMaxRetriesExceeded(
                retryCount = item.retryCount,
                autoRetryMax = autoRetryMax,
            )
        }
    }

    companion object {
        const val DEFAULT_GRACE_WINDOW_MS = 10L * 60L * 1000L // 10 minutes
        const val DEFAULT_AUTO_RETRY_MAX = 2
        const val RETRY_BASE_DELAY_SECONDS = 5L * 60L // 5 minutes
        const val RETRY_JITTER_MIN_SECONDS = 20L
        const val RETRY_JITTER_MAX_SECONDS = 90L

        const val STEP_KEYGUARD_UNLOCKED = "KEYGUARD_UNLOCKED"
        const val STEP_SCREEN_LOCKED_TIMEOUT = "SCREEN_LOCKED_TIMEOUT"

        internal fun computeRetryJitterSeconds(rng: Random): Long {
            val span = (RETRY_JITTER_MAX_SECONDS - RETRY_JITTER_MIN_SECONDS + 1L).toInt()
            return RETRY_JITTER_MIN_SECONDS + rng.nextInt(span).toLong()
        }
    }
}
