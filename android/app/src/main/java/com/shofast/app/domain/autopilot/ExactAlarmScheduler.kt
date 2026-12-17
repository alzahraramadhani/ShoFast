package com.shofast.app.domain.autopilot

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.DeviceSettingsDao
import com.shofast.app.data.local.QueueDao
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.worker.PreDownloadScheduler
import com.shofast.app.data.worker.QueueAlarmReconciler
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import com.shofast.app.service.AutopilotForegroundService
import com.shofast.app.service.ExactAlarmReceiver
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.util.zip.CRC32
import javax.inject.Inject
import javax.inject.Singleton

data class AlarmReconcileReport(
    val recoveredStuckCount: Int = 0,
    val immediateTriggeredCount: Int = 0,
    val overdueRescheduledCount: Int = 0,
    val futureAlarmsArmedCount: Int = 0,
    val canceledStaleAlarmsCount: Int = 0,
    val missingMediaPreDownloadTriggeredCount: Int = 0,
    val exactPermissionMissing: Boolean = false,
)

/**
 * Platform adapter over Android [AlarmManager] so scheduling, cancellation, and API 31+
 * `canScheduleExactAlarms()` fallback behavior are fully unit-testable.
 */
interface ExactAlarmPlatformAdapter {
    fun scheduleExact(queueId: String, triggerAtMillis: Long): Boolean
    fun cancel(queueId: String)
}

internal class AndroidExactAlarmPlatformAdapter(
    private val context: Context,
) : ExactAlarmPlatformAdapter {

    private val alarmManager: AlarmManager?
        get() = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    override fun scheduleExact(queueId: String, triggerAtMillis: Long): Boolean {
        val manager = alarmManager ?: return false
        val pi = buildAlarmPendingIntent(context, queueId, createIfMissing = true) ?: return false

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (manager.canScheduleExactAlarms()) {
                try {
                    manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
                    true
                } catch (_: SecurityException) {
                    manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
                    false
                }
            } else {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
                false
            }
        } else {
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
            true
        }
    }

    override fun cancel(queueId: String) {
        val manager = alarmManager ?: return
        val existing = buildAlarmPendingIntent(context, queueId, createIfMissing = false) ?: return
        manager.cancel(existing)
        existing.cancel()
    }

    companion object {
        fun requestCodeFor(queueId: String): Int {
            val crc = CRC32().apply { update(queueId.toByteArray(Charsets.UTF_8)) }.value
            return (crc and 0x7FFFFFFFL).toInt()
        }

        fun buildAlarmPendingIntent(
            context: Context,
            queueId: String,
            createIfMissing: Boolean,
        ): PendingIntent? {
            val intent = Intent(context, ExactAlarmReceiver::class.java).apply {
                action = ExactAlarmReceiver.ACTION_EXECUTE_QUEUE_ITEM
                data = Uri.parse("shofast://alarm/$queueId")
                putExtra(ExactAlarmReceiver.EXTRA_QUEUE_ID, queueId)
            }
            val flags = if (createIfMissing) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            }
            return PendingIntent.getBroadcast(
                context,
                requestCodeFor(queueId),
                intent,
                flags,
            )
        }
    }
}

/**
 * Registers, cancels, and reconciles Android `ExactAlarm`s for the active paired device from Room.
 *
 * Enforces Anti-Bot Rule #3 on overdue alarms (reboot / late pre-download):
 * - Executes immediately ONLY if `is_immediate == true` OR it is a single non-immediate item
 *   overdue `<= 15 minutes` AND inside the device's active WIB posting window.
 * - If overdue `> 15 minutes`, outside the active WIB window, or multiple non-immediate overdue
 *   items accumulated, auto-reschedules each via [LocalRandomRescheduler] (`>= 45m` cooldown)
 *   preserving staged MP4s so the phone never fires a suspicious burst of uploads.
 */
@Singleton
class ExactAlarmScheduler internal constructor(
    private val queueDao: QueueDao,
    private val deviceSettingsDao: DeviceSettingsDao,
    private val repository: ShoFastRepository,
    private val securePrefs: SecurePrefsManager,
    private val mediaStoreHelper: MediaStoreHelper,
    private val preDownloadScheduler: PreDownloadScheduler,
    private val alarmPlatform: ExactAlarmPlatformAdapter,
    private val clockProvider: () -> Instant,
    private val activeQueueIdProvider: () -> String?,
    private val armedAlarmsPrefs: SharedPreferences? = null,
    private val transientRetryCoordinator: TransientRetryCoordinator? = null,
) : QueueAlarmReconciler {

    private val armedLock = Any()
    private val inMemoryArmedIds = LinkedHashSet<String>()

    @Inject
    constructor(
        @ApplicationContext context: Context,
        queueDao: QueueDao,
        deviceSettingsDao: DeviceSettingsDao,
        repository: ShoFastRepository,
        securePrefs: SecurePrefsManager,
        mediaStoreHelper: MediaStoreHelper,
        preDownloadScheduler: PreDownloadScheduler,
        transientRetryCoordinator: TransientRetryCoordinator,
    ) : this(
        queueDao = queueDao,
        deviceSettingsDao = deviceSettingsDao,
        repository = repository,
        securePrefs = securePrefs,
        mediaStoreHelper = mediaStoreHelper,
        preDownloadScheduler = preDownloadScheduler,
        alarmPlatform = AndroidExactAlarmPlatformAdapter(context),
        clockProvider = { Instant.now() },
        activeQueueIdProvider = { AutopilotForegroundService.currentActiveQueueId() },
        armedAlarmsPrefs = context.getSharedPreferences(ARMED_ALARMS_PREFS_NAME, Context.MODE_PRIVATE),
        transientRetryCoordinator = transientRetryCoordinator,
    )

    fun scheduleExactAlarm(queueId: String, triggerAtMillis: Long): Boolean {
        val exact = alarmPlatform.scheduleExact(queueId, triggerAtMillis)
        recordArmedId(queueId)
        return exact
    }

    fun cancelAlarm(queueId: String) {
        alarmPlatform.cancel(queueId)
        removeArmedId(queueId)
    }

    override suspend fun reconcileAlarmsForCurrentDevice(reason: String) {
        reconcileWithReport(reason)
    }

    suspend fun reconcileWithReport(reason: String = "reconcile"): AlarmReconcileReport {
        if (!securePrefs.isPaired()) return AlarmReconcileReport()
        val currentDeviceId = securePrefs.getDeviceId()?.takeIf { it.isNotBlank() }
            ?: return AlarmReconcileReport()

        val now = clockProvider()
        val nowWib = now.atZone(LocalRandomRescheduler.WIB_ZONE)

        // 1. Process crash recovery: restore items stuck in 'processing' > 5 minutes when FGS inactive
        val recoveredCount = recoverStuckProcessingItems(currentDeviceId, now)

        // 2. Load device active WIB window (fallback 09:00-17:00 WIB)
        val settings = deviceSettingsDao.getSettings(currentDeviceId)
        val windowStart = parseLocalTimeOrDefault(settings?.windowStartTime, LocalTime.of(9, 0))
        val windowEnd = parseLocalTimeOrDefault(settings?.windowEndTime, LocalTime.of(17, 0))
        val nowLocalTime = nowWib.toLocalTime()
        val withinActiveWindow = !nowLocalTime.isBefore(windowStart) && !nowLocalTime.isAfter(windowEnd)

        // 3. Gather all schedulable items STRICTLY owned by currentDeviceId,
        //    excluding any item currently executing in AutopilotForegroundService.
        val activeQueueId = activeQueueIdProvider()?.takeIf { it.isNotBlank() }
        val items = queueDao.getSchedulableItemsForDevice(currentDeviceId)
            .filter { it.targetDeviceId == currentDeviceId && it.id != activeQueueId }

        val overdueItems = mutableListOf<Pair<QueueEntity, Instant>>()
        val futureItems = mutableListOf<Pair<QueueEntity, Instant>>()

        for (item in items) {
            val scheduledInstant = CanonicalTimestamp.parseInstantOrNull(item.scheduledAt) ?: continue
            if (!scheduledInstant.isAfter(now)) {
                overdueItems.add(item to scheduledInstant)
            } else {
                futureItems.add(item to scheduledInstant)
            }
        }

        var immediateCount = 0
        var rescheduledCount = 0
        var futureCount = 0
        var missingMediaTriggered = 0
        var exactMissing = false
        val newlyArmedIds = LinkedHashSet<String>()

        val immediateOverdue = overdueItems.filter { it.first.isImmediate }
        val nonImmediateOverdue = overdueItems.filterNot { it.first.isImmediate }

        // 4a. Immediate overdue items (user explicitly toggled Posting Langsung) execute right away,
        // staggered slightly so multiple immediate items never collide on the same millisecond.
        immediateOverdue.forEachIndexed { idx, (item, _) ->
            if (hasValidLocalVideoFile(item)) {
                val triggerAtMs = now.toEpochMilli() + IMMEDIATE_TRIGGER_LEAD_MS + (idx * IMMEDIATE_STAGGER_MS)
                val armedExact = alarmPlatform.scheduleExact(item.id, triggerAtMs)
                if (!armedExact) exactMissing = true
                newlyArmedIds.add(item.id)
                immediateCount++
            } else {
                preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
                    queueId = item.id,
                    expedited = true,
                    reason = "overdue_immediate_missing_mp4",
                )
                missingMediaTriggered++
            }
        }

        // 4b. Non-immediate overdue items follow Anti-Bot Rule #3:
        // Execute immediately ONLY when no immediate item is already firing AND there is a single
        // overdue item <= 15m late AND we are inside the device's active WIB posting window.
        val canRunSingleOverdueNow = immediateOverdue.isEmpty() &&
            nonImmediateOverdue.size == 1 &&
            withinActiveWindow &&
            Duration.between(nonImmediateOverdue.first().second, now) <= MAX_IMMEDIATE_OVERDUE_DURATION

        if (canRunSingleOverdueNow) {
            val item = nonImmediateOverdue.first().first
            if (hasValidLocalVideoFile(item)) {
                val armedExact = alarmPlatform.scheduleExact(
                    item.id,
                    now.toEpochMilli() + IMMEDIATE_TRIGGER_LEAD_MS,
                )
                if (!armedExact) exactMissing = true
                newlyArmedIds.add(item.id)
                immediateCount++
            } else {
                preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
                    queueId = item.id,
                    expedited = true,
                    reason = "overdue_within_15m_missing_mp4",
                )
                missingMediaTriggered++
            }
        } else {
            for ((item, _) in nonImmediateOverdue) {
                alarmPlatform.cancel(item.id)
                val rescheduleResult = runCatching {
                    repository.rescheduleLocallyOnOverlayCancel(
                        queueId = item.id,
                        nowWib = nowWib,
                    )
                }
                val newSlotWib = rescheduleResult.getOrNull()

                if (newSlotWib != null) {
                    val armedExact = alarmPlatform.scheduleExact(
                        item.id,
                        newSlotWib.toInstant().toEpochMilli(),
                    )
                    if (!armedExact) exactMissing = true
                    newlyArmedIds.add(item.id)
                    rescheduledCount++

                    runCatching {
                        repository.recordLocalLogOfflineFirst(
                            stepName = STEP_OVERDUE_AUTO_RESCHEDULED,
                            status = "info",
                            message = "Jadwal Video #${item.sequenceNumber} terlewat ($reason) — dijadwalkan ulang acak aman (cooldown >= 45m) ke ${newSlotWib.toLocalDate()} ${newSlotWib.toLocalTime()} WIB.",
                            queueItemId = item.id,
                        )
                    }
                } else {
                    val errText = LogRedactor.redact(
                        rescheduleResult.exceptionOrNull()?.message ?: "Parameter jadwal tidak valid.",
                    )
                    runCatching {
                        repository.recordLocalLogOfflineFirst(
                            stepName = STEP_OVERDUE_RESCHEDULE_FAILED,
                            status = "warning",
                            message = "Gagal menjadwalkan ulang otomatis Video #${item.sequenceNumber}: $errText",
                            queueItemId = item.id,
                        )
                    }
                }
            }
        }

        // 5. Arm ExactAlarms for all future items belonging to currentDeviceId
        for ((item, scheduledInstant) in futureItems) {
            val armedExact = alarmPlatform.scheduleExact(item.id, scheduledInstant.toEpochMilli())
            if (!armedExact) exactMissing = true
            newlyArmedIds.add(item.id)
            futureCount++
        }

        // 6. Cancel stale alarms for items that were deleted, completed, cancelled, failed, or reassigned
        //    (never cancel an item actively executing right now).
        val previouslyArmed = getTrackedArmedIds()
        var canceledStaleCount = 0
        for (staleId in previouslyArmed) {
            if (staleId !in newlyArmedIds && staleId != activeQueueId) {
                alarmPlatform.cancel(staleId)
                canceledStaleCount++
            }
        }
        if (activeQueueId != null && activeQueueId in previouslyArmed) {
            newlyArmedIds.add(activeQueueId)
        }
        replaceTrackedArmedIds(newlyArmedIds)

        return AlarmReconcileReport(
            recoveredStuckCount = recoveredCount,
            immediateTriggeredCount = immediateCount,
            overdueRescheduledCount = rescheduledCount,
            futureAlarmsArmedCount = futureCount,
            canceledStaleAlarmsCount = canceledStaleCount,
            missingMediaPreDownloadTriggeredCount = missingMediaTriggered,
            exactPermissionMissing = exactMissing,
        )
    }

    private suspend fun recoverStuckProcessingItems(
        currentDeviceId: String,
        now: Instant,
    ): Int {
        val staleBefore = CanonicalTimestamp.formatUtc(now.minus(STUCK_PROCESSING_THRESHOLD))
        val stuckItems = queueDao.getStuckProcessingItemsForDevice(currentDeviceId, staleBefore)
        val activeId = activeQueueIdProvider()
        var recovered = 0

        for (item in stuckItems) {
            if (item.id == activeId) continue

            // Always sweep orphan JIT MediaStore copy before retrying or failing
            runCatching { mediaStoreHelper.deletePublishedMediaOnly(item.id) }

            val coordinator = transientRetryCoordinator
            if (coordinator != null) {
                // Unified Crash Recovery via TransientRetryCoordinator:
                // clears is_immediate=0, retries +5m + jitter up to autoRetryMax, then marks failed
                coordinator.handleTransientFailure(
                    item = item,
                    stepName = STEP_CRASH_RECOVERY,
                    reason = "Pemulihan crash: Video #${item.sequenceNumber} terjebak di status processing >5 menit tanpa layanan aktif.",
                    scheduleAlarm = { qId, triggerMs -> scheduleExactAlarm(qId, triggerMs) },
                    cancelAlarm = { qId -> cancelAlarm(qId) },
                    errorNotificationTitle = "Crash Berulang pada Video #${item.sequenceNumber}",
                    errorNotificationMessage = "Video #${item.sequenceNumber} terjebak di processing >5 menit dan batas auto-retry tercapai. Cek tab Gagal.",
                )
            } else {
                // Fallback for legacy unit tests instantiated without TransientRetryCoordinator
                val restoredStatus = if (hasValidLocalVideoFile(item)) "ready" else "scheduled"
                queueDao.updateScheduleLocally(
                    queueId = item.id,
                    newScheduledAt = item.scheduledAt,
                    status = restoredStatus,
                    updatedAt = CanonicalTimestamp.formatUtc(now),
                )
                runCatching {
                    repository.recordLocalLogOfflineFirst(
                        stepName = STEP_CRASH_RECOVERY,
                        status = "warning",
                        message = "Pemulihan crash: Video #${item.sequenceNumber} terjebak di status processing >5 menit dan dikembalikan ke '$restoredStatus'.",
                        queueItemId = item.id,
                    )
                }
            }
            recovered++
        }
        return recovered
    }

    private fun hasValidLocalVideoFile(item: QueueEntity): Boolean {
        val rawPath = item.localFilePath?.trim().orEmpty()
        if (rawPath.isEmpty()) return false
        val file = File(rawPath)
        return mediaStoreHelper.isInsideAppSandbox(file) && file.exists() && file.isFile && file.length() > 0L
    }

    private fun parseLocalTimeOrDefault(raw: String?, fallback: LocalTime): LocalTime {
        if (raw.isNullOrBlank()) return fallback
        return try {
            LocalTime.parse(raw)
        } catch (_: Exception) {
            fallback
        }
    }

    private fun getTrackedArmedIds(): Set<String> = synchronized(armedLock) {
        if (armedAlarmsPrefs != null) {
            armedAlarmsPrefs.getStringSet(PREF_KEY_ARMED_IDS, emptySet())?.toSet().orEmpty()
        } else {
            inMemoryArmedIds.toSet()
        }
    }

    private fun recordArmedId(queueId: String) = synchronized(armedLock) {
        if (armedAlarmsPrefs != null) {
            val updated = armedAlarmsPrefs.getStringSet(PREF_KEY_ARMED_IDS, emptySet())?.toMutableSet()
                ?: mutableSetOf()
            updated.add(queueId)
            armedAlarmsPrefs.edit().putStringSet(PREF_KEY_ARMED_IDS, updated).apply()
        } else {
            inMemoryArmedIds.add(queueId)
        }
    }

    private fun removeArmedId(queueId: String) = synchronized(armedLock) {
        if (armedAlarmsPrefs != null) {
            val updated = armedAlarmsPrefs.getStringSet(PREF_KEY_ARMED_IDS, emptySet())?.toMutableSet()
                ?: mutableSetOf()
            if (updated.remove(queueId)) {
                armedAlarmsPrefs.edit().putStringSet(PREF_KEY_ARMED_IDS, updated).apply()
            }
        } else {
            inMemoryArmedIds.remove(queueId)
        }
    }

    private fun replaceTrackedArmedIds(newIds: Set<String>) = synchronized(armedLock) {
        if (armedAlarmsPrefs != null) {
            armedAlarmsPrefs.edit().putStringSet(PREF_KEY_ARMED_IDS, HashSet(newIds)).apply()
        } else {
            inMemoryArmedIds.clear()
            inMemoryArmedIds.addAll(newIds)
        }
    }

    companion object {
        const val ARMED_ALARMS_PREFS_NAME = "shofast_armed_alarms_prefs"
        private const val PREF_KEY_ARMED_IDS = "armed_queue_ids"
        val MAX_IMMEDIATE_OVERDUE_DURATION: Duration = Duration.ofMinutes(15)
        val STUCK_PROCESSING_THRESHOLD: Duration = Duration.ofMinutes(5)
        const val IMMEDIATE_TRIGGER_LEAD_MS = 2_000L
        const val IMMEDIATE_STAGGER_MS = 5_000L
        const val STEP_OVERDUE_AUTO_RESCHEDULED = "OVERDUE_AUTO_RESCHEDULED"
        const val STEP_OVERDUE_RESCHEDULE_FAILED = "OVERDUE_RESCHEDULE_FAILED"
        const val STEP_CRASH_RECOVERY = "CRASH_RECOVERY"
    }
}
