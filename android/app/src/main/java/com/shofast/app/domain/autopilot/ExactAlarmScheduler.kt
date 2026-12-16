package com.shofast.app.domain.autopilot

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.DeviceSettingsDao
import com.shofast.app.data.local.QueueDao
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.repository.ShoFastRepository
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
) : QueueAlarmReconciler {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        queueDao: QueueDao,
        deviceSettingsDao: DeviceSettingsDao,
        repository: ShoFastRepository,
        securePrefs: SecurePrefsManager,
        mediaStoreHelper: MediaStoreHelper,
        preDownloadScheduler: PreDownloadScheduler,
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
    )

    fun scheduleExactAlarm(queueId: String, triggerAtMillis: Long): Boolean =
        alarmPlatform.scheduleExact(queueId, triggerAtMillis)

    fun cancelAlarm(queueId: String) {
        alarmPlatform.cancel(queueId)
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

        // 3. Gather all schedulable items STRICTLY owned by currentDeviceId
        val items = queueDao.getSchedulableItemsForDevice(currentDeviceId)
            .filter { it.targetDeviceId == currentDeviceId }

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

        val immediateOverdue = overdueItems.filter { it.first.isImmediate }
        val nonImmediateOverdue = overdueItems.filterNot { it.first.isImmediate }

        // 4a. Immediate overdue items (user explicitly toggled Posting Langsung) execute right away
        for ((item, _) in immediateOverdue) {
            if (hasValidLocalVideoFile(item)) {
                val armedExact = alarmPlatform.scheduleExact(
                    item.id,
                    now.toEpochMilli() + IMMEDIATE_TRIGGER_LEAD_MS,
                )
                if (!armedExact) exactMissing = true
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
        // Execute immediately ONLY when single overdue item <= 15m overdue AND within active WIB window.
        val canRunSingleOverdueNow = nonImmediateOverdue.size == 1 &&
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
                val newSlotWib = runCatching {
                    repository.rescheduleLocallyOnOverlayCancel(
                        queueId = item.id,
                        nowWib = nowWib,
                    )
                }.getOrNull()

                if (newSlotWib != null) {
                    val armedExact = alarmPlatform.scheduleExact(
                        item.id,
                        newSlotWib.toInstant().toEpochMilli(),
                    )
                    if (!armedExact) exactMissing = true
                    rescheduledCount++

                    runCatching {
                        repository.recordLocalLogOfflineFirst(
                            stepName = STEP_OVERDUE_AUTO_RESCHEDULED,
                            status = "info",
                            message = "Jadwal Video #${item.sequenceNumber} terlewat ($reason) — dijadwalkan ulang acak aman (cooldown >= 45m) ke ${newSlotWib.toLocalDate()} ${newSlotWib.toLocalTime()} WIB.",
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
            futureCount++
        }

        return AlarmReconcileReport(
            recoveredStuckCount = recoveredCount,
            immediateTriggeredCount = immediateCount,
            overdueRescheduledCount = rescheduledCount,
            futureAlarmsArmedCount = futureCount,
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
            val restoredStatus = if (hasValidLocalVideoFile(item)) "ready" else "scheduled"
            queueDao.updateLocalStatusOnly(
                queueId = item.id,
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

    companion object {
        val MAX_IMMEDIATE_OVERDUE_DURATION: Duration = Duration.ofMinutes(15)
        val STUCK_PROCESSING_THRESHOLD: Duration = Duration.ofMinutes(5)
        const val IMMEDIATE_TRIGGER_LEAD_MS = 2_000L
        const val STEP_OVERDUE_AUTO_RESCHEDULED = "OVERDUE_AUTO_RESCHEDULED"
        const val STEP_CRASH_RECOVERY = "CRASH_RECOVERY"
    }
}
