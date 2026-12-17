package com.shofast.app.domain.autopilot

import android.app.KeyguardManager
import android.content.Context
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.service.UserPresentReceiver
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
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

    data class AbortedItemNoLongerEligible(
        val latestStatus: String?,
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
    private val repository: ShoFastRepository,
    private val exactAlarmScheduler: ExactAlarmScheduler,
    private val transientRetryCoordinator: TransientRetryCoordinator,
    private val clockProvider: () -> Instant,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        notificationHelper: AutopilotNotificationHelper,
        repository: ShoFastRepository,
        exactAlarmScheduler: ExactAlarmScheduler,
        transientRetryCoordinator: TransientRetryCoordinator,
    ) : this(
        unlockMonitor = AndroidKeyguardUnlockMonitor(context),
        notificationHelper = notificationHelper,
        repository = repository,
        exactAlarmScheduler = exactAlarmScheduler,
        transientRetryCoordinator = transientRetryCoordinator,
        clockProvider = { Instant.now() },
    )

    fun isKeyguardLocked(): Boolean = unlockMonitor.isKeyguardLocked()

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
        val outcome = transientRetryCoordinator.handleTransientFailure(
            item = item,
            stepName = STEP_SCREEN_LOCKED_TIMEOUT,
            reason = "Layar terkunci melebihi 10 menit",
            scheduleAlarm = { queueId, triggerAtMs ->
                exactAlarmScheduler.scheduleExactAlarm(queueId, triggerAtMs)
            },
            cancelAlarm = { queueId ->
                exactAlarmScheduler.cancelAlarm(queueId)
            },
            errorNotificationTitle = "Gagal Memposting Video #${item.sequenceNumber}",
            errorNotificationMessage = "Layar terkunci melebihi 10 menit (batas retry tercapai). Cek tab Gagal di ShoFast.",
        )

        return when (outcome) {
            is TransientRetryOutcome.RetryScheduled -> KeyguardGateResult.TimedOutRetryScheduled(
                nextRetryAt = outcome.nextRetryAt,
                retryCount = outcome.retryCount,
                autoRetryMax = outcome.autoRetryMax,
            )

            is TransientRetryOutcome.MaxRetriesExceededFailed -> KeyguardGateResult.TimedOutMaxRetriesExceeded(
                retryCount = outcome.retryCount,
                autoRetryMax = outcome.autoRetryMax,
            )

            is TransientRetryOutcome.SkippedAlreadyTerminal -> KeyguardGateResult.AbortedItemNoLongerEligible(
                latestStatus = outcome.latestStatus,
            )
        }
    }

    companion object {
        const val DEFAULT_GRACE_WINDOW_MS = 10L * 60L * 1000L // 10 minutes
        const val DEFAULT_AUTO_RETRY_MAX = TransientRetryCoordinator.DEFAULT_AUTO_RETRY_MAX
        const val RETRY_BASE_DELAY_SECONDS = TransientRetryCoordinator.RETRY_BASE_DELAY_SECONDS
        const val RETRY_JITTER_MIN_SECONDS = TransientRetryCoordinator.RETRY_JITTER_MIN_SECONDS
        const val RETRY_JITTER_MAX_SECONDS = TransientRetryCoordinator.RETRY_JITTER_MAX_SECONDS

        const val STEP_KEYGUARD_UNLOCKED = "KEYGUARD_UNLOCKED"
        const val STEP_SCREEN_LOCKED_TIMEOUT = "SCREEN_LOCKED_TIMEOUT"

        internal fun computeRetryJitterSeconds(rng: Random): Long =
            TransientRetryCoordinator.computeRetryJitterSeconds(rng)
    }
}
