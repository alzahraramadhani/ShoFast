package com.shofast.app.domain.autopilot

import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.DndAppsPreferences
import com.shofast.app.data.local.QueueDao
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.worker.PreDownloadScheduler
import java.security.SecureRandom
import java.time.Instant
import java.util.Random
import javax.inject.Inject
import javax.inject.Singleton

sealed interface DndAppGateResult {
    data object Clear : DndAppGateResult

    data class ClearedAfterWait(
        val blockedPackage: String,
        val blockedAppLabel: String,
        val waitedMs: Long,
    ) : DndAppGateResult

    data class DeferredUntilClosed(
        val blockedPackage: String,
        val blockedAppLabel: String,
        val nextCheckAt: Instant,
    ) : DndAppGateResult

    data class AbortedItemNoLongerEligible(
        val latestStatus: String?,
    ) : DndAppGateResult
}

/**
 * Checks whether any user-selected "Aplikasi Jangan Ganggu" (Do Not Disturb app) is currently
 * active in the foreground before scheduled autopilot wakes/interrupts the screen.
 *
 * - Manual runs (`triggerSource == "manual"`) always bypass the gate cleanly.
 * - Missing Usage Access permission fails open with a one-time warning log so scheduled uploads
 *   are never silently stranded.
 * - While a DND app is open, pauses cleanly up to [maxWatchWindowMs] (default 10 minutes),
 *   polling every [pollIntervalMs] (3s) + [settleCheckDelayMs] (1.5s) debounce before resuming.
 * - If still open after the watch window, defers the item offline-first (`+2m + 10..30s` jitter)
 *   keeping `status == "ready"`, preserving the staged MP4, and zero `retryCount` penalty.
 */
@Singleton
class DndAppGateManager internal constructor(
    private val dndAppsPreferences: DndAppsPreferences,
    private val foregroundAppDetector: ForegroundAppDetector,
    private val queueDao: QueueDao,
    private val repository: ShoFastRepository,
    private val exactAlarmScheduler: ExactAlarmScheduler,
    private val preDownloadScheduler: PreDownloadScheduler,
    private val clockProvider: () -> Instant,
    private val random: Random,
    private val delayer: suspend (Long) -> Unit,
) {

    @Inject
    constructor(
        dndAppsPreferences: DndAppsPreferences,
        foregroundAppDetector: ForegroundAppDetector,
        queueDao: QueueDao,
        repository: ShoFastRepository,
        exactAlarmScheduler: ExactAlarmScheduler,
        preDownloadScheduler: PreDownloadScheduler,
    ) : this(
        dndAppsPreferences = dndAppsPreferences,
        foregroundAppDetector = foregroundAppDetector,
        queueDao = queueDao,
        repository = repository,
        exactAlarmScheduler = exactAlarmScheduler,
        preDownloadScheduler = preDownloadScheduler,
        clockProvider = { Instant.now() },
        random = SecureRandom(),
        delayer = { ms -> kotlinx.coroutines.delay(ms) },
    )

    fun shouldCheckGate(triggerSource: String): Boolean =
        triggerSource != "manual" && dndAppsPreferences.getDndPackages().isNotEmpty()

    suspend fun awaitDndAppClosedOrDefer(
        item: QueueEntity,
        triggerSource: String,
        onWaitingStatusUpdate: (String) -> Unit = {},
        maxWatchWindowMs: Long = DEFAULT_MAX_WATCH_WINDOW_MS,
        pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
        settleCheckDelayMs: Long = DEFAULT_SETTLE_CHECK_MS,
    ): DndAppGateResult {
        if (triggerSource == "manual") {
            return DndAppGateResult.Clear
        }

        val initialDndPackages = dndAppsPreferences.getDndPackages()
        if (initialDndPackages.isEmpty()) {
            return DndAppGateResult.Clear
        }

        if (!foregroundAppDetector.hasUsageStatsPermission()) {
            runCatching {
                repository.recordLocalLogOfflineFirst(
                    stepName = STEP_DND_PERMISSION_MISSING,
                    status = "warning",
                    message = "Izin Akses Penggunaan (Usage Access) belum aktif — pengecekan Aplikasi Jangan Ganggu dilewati untuk Video #${item.sequenceNumber}.",
                    queueItemId = item.id,
                )
            }
            return DndAppGateResult.Clear
        }

        val initialPkg = foregroundAppDetector.detectForegroundPackage()
        if (initialPkg == null || initialPkg !in initialDndPackages) {
            return DndAppGateResult.Clear
        }

        var activePkg: String = initialPkg
        var activeLabel = foregroundAppDetector.resolveAppLabel(activePkg)
        onWaitingStatusUpdate("Menunda Video #${item.sequenceNumber} — menunggu $activeLabel ditutup...")
        runCatching {
            repository.recordLocalLogOfflineFirst(
                stepName = STEP_DND_APP_WAITING,
                status = "info",
                message = "Video #${item.sequenceNumber} ditahan sementara karena $activeLabel ($activePkg) sedang dibuka.",
                queueItemId = item.id,
            )
        }

        val waitStartMs = clockProvider().toEpochMilli()
        var elapsedMs = 0L

        while (true) {
            val clockDelta = (clockProvider().toEpochMilli() - waitStartMs).coerceAtLeast(0L)
            if (maxOf(elapsedMs, clockDelta) >= maxWatchWindowMs) {
                break
            }

            delayer(pollIntervalMs)
            elapsedMs += pollIntervalMs

            val latestStatus = queueDao.getQueueWithProducts(item.id)?.item?.status
            if (latestStatus != "ready") {
                return DndAppGateResult.AbortedItemNoLongerEligible(latestStatus)
            }

            val currentDnd = dndAppsPreferences.getDndPackages()
            val currentPkg = foregroundAppDetector.detectForegroundPackage()

            if (currentPkg != null && currentPkg in currentDnd) {
                if (currentPkg != activePkg) {
                    activePkg = currentPkg
                    activeLabel = foregroundAppDetector.resolveAppLabel(currentPkg)
                    onWaitingStatusUpdate("Menunda Video #${item.sequenceNumber} — menunggu $activeLabel ditutup...")
                }
            } else {
                if (settleCheckDelayMs > 0L) {
                    delayer(settleCheckDelayMs)
                    elapsedMs += settleCheckDelayMs
                }

                val settleStatus = queueDao.getQueueWithProducts(item.id)?.item?.status
                if (settleStatus != "ready") {
                    return DndAppGateResult.AbortedItemNoLongerEligible(settleStatus)
                }

                val confirmPkg = foregroundAppDetector.detectForegroundPackage()
                val confirmDnd = dndAppsPreferences.getDndPackages()
                if (confirmPkg != null && confirmPkg in confirmDnd) {
                    if (confirmPkg != activePkg) {
                        activePkg = confirmPkg
                        activeLabel = foregroundAppDetector.resolveAppLabel(confirmPkg)
                        onWaitingStatusUpdate("Menunda Video #${item.sequenceNumber} — menunggu $activeLabel ditutup...")
                    }
                } else {
                    val finalClockDelta = (clockProvider().toEpochMilli() - waitStartMs).coerceAtLeast(0L)
                    val waitedMs = maxOf(elapsedMs, finalClockDelta)
                    runCatching {
                        repository.recordLocalLogOfflineFirst(
                            stepName = STEP_DND_APP_RESUMED,
                            status = "info",
                            message = "$activeLabel ditutup — melanjutkan eksekusi Video #${item.sequenceNumber}.",
                            queueItemId = item.id,
                        )
                    }
                    return DndAppGateResult.ClearedAfterWait(
                        blockedPackage = activePkg,
                        blockedAppLabel = activeLabel,
                        waitedMs = waitedMs,
                    )
                }
            }
        }

        val finalStatus = queueDao.getQueueWithProducts(item.id)?.item?.status
        if (finalStatus != "ready") {
            return DndAppGateResult.AbortedItemNoLongerEligible(finalStatus)
        }

        val jitterSec = computeDeferJitterSeconds(random)
        val nextAt = clockProvider().plusSeconds(DEFER_RECHECK_BASE_SECONDS + jitterSec)
        val nextAtUtc = CanonicalTimestamp.formatUtc(nextAt)

        repository.snoozeQueueItemOfflineFirst(
            queueId = item.id,
            newScheduledAtUtc = nextAtUtc,
        )
        exactAlarmScheduler.scheduleExactAlarm(item.id, nextAt.toEpochMilli())

        runCatching {
            repository.recordLocalLogOfflineFirst(
                stepName = STEP_DND_APP_DEFERRED,
                status = "info",
                message = "Video #${item.sequenceNumber} dijadwalkan ulang +2m (+${jitterSec}d jitter) karena $activeLabel masih dibuka.",
                queueItemId = item.id,
            )
        }
        runCatching {
            preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
                queueId = item.id,
                expedited = false,
                reason = "dnd_app_deferred",
            )
        }

        return DndAppGateResult.DeferredUntilClosed(
            blockedPackage = activePkg,
            blockedAppLabel = activeLabel,
            nextCheckAt = nextAt,
        )
    }

    companion object {
        const val DEFAULT_MAX_WATCH_WINDOW_MS = 10L * 60L * 1000L
        const val DEFAULT_POLL_INTERVAL_MS = 3_000L
        const val DEFAULT_SETTLE_CHECK_MS = 1_500L
        const val DEFER_RECHECK_BASE_SECONDS = 120L
        const val DEFER_JITTER_MIN_SECONDS = 10L
        const val DEFER_JITTER_MAX_SECONDS = 30L

        const val STEP_DND_PERMISSION_MISSING = "DND_USAGE_PERMISSION_MISSING"
        const val STEP_DND_APP_WAITING = "DND_APP_WAITING"
        const val STEP_DND_APP_RESUMED = "DND_APP_RESUMED"
        const val STEP_DND_APP_DEFERRED = "DND_APP_DEFERRED"

        internal fun computeDeferJitterSeconds(rng: Random): Long {
            val span = (DEFER_JITTER_MAX_SECONDS - DEFER_JITTER_MIN_SECONDS + 1L).toInt()
            return DEFER_JITTER_MIN_SECONDS + rng.nextInt(span).toLong()
        }
    }
}
