package com.shofast.app.domain.autopilot

import android.content.Context
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.worker.PreDownloadScheduler
import com.shofast.app.domain.permissions.DevicePermissionChecker
import com.shofast.app.domain.permissions.ShoFastPermissionType
import com.shofast.app.service.AutopilotForegroundService
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Phase 6 bridge wiring UI manual triggers, immediate posts, alarm cancellation, and
 * staging/MediaStore cleanup hooks to [PreDownloadScheduler], [MediaStoreHelper],
 * [ExactAlarmScheduler], and [AutopilotForegroundService] while preserving Phase 5
 * permission parity (`ACCESSIBILITY + OVERLAY`) and device isolation.
 */
@Singleton
class Phase6AutopilotActionBridge internal constructor(
    private val permissionChecker: DevicePermissionChecker,
    private val securePrefs: SecurePrefsManager,
    private val preDownloadScheduler: PreDownloadScheduler,
    private val mediaStoreHelper: MediaStoreHelper,
    private val alarmScheduler: (String, Long) -> Unit = { _, _ -> },
    private val alarmCanceler: (String) -> Unit = {},
    private val serviceStarter: (Context, String, String) -> Unit = { _, _, _ -> },
) : AutopilotActionBridge {

    @Inject
    constructor(
        permissionChecker: DevicePermissionChecker,
        securePrefs: SecurePrefsManager,
        preDownloadScheduler: PreDownloadScheduler,
        mediaStoreHelper: MediaStoreHelper,
        exactAlarmScheduler: ExactAlarmScheduler,
    ) : this(
        permissionChecker = permissionChecker,
        securePrefs = securePrefs,
        preDownloadScheduler = preDownloadScheduler,
        mediaStoreHelper = mediaStoreHelper,
        alarmScheduler = { queueId, triggerAtMs ->
            exactAlarmScheduler.scheduleExactAlarm(queueId, triggerAtMs)
        },
        alarmCanceler = { queueId -> exactAlarmScheduler.cancelAlarm(queueId) },
        serviceStarter = { ctx, qId, source ->
            AutopilotForegroundService.startForQueueItem(ctx, qId, source)
        },
    )

    override fun requestManualExecution(
        context: Context,
        item: QueueEntity,
        fileExistsChecker: (String) -> Boolean,
    ): AutopilotLaunchResult = requestManualExecutionInternal(
        context = context,
        item = item,
        fileExistsChecker = fileExistsChecker,
        enqueueOnMissingMedia = true,
    )

    private fun requestManualExecutionInternal(
        context: Context,
        item: QueueEntity,
        fileExistsChecker: (String) -> Boolean,
        enqueueOnMissingMedia: Boolean,
    ): AutopilotLaunchResult {
        val currentDeviceId = securePrefs.getDeviceId()
        if (!currentDeviceId.isNullOrBlank() && item.targetDeviceId != currentDeviceId) {
            return AutopilotLaunchResult.WrongDevice(
                message = "Video #${item.sequenceNumber} dijadwalkan untuk perangkat lain. " +
                    "Jalankan manual hanya tersedia pada HP target yang sesuai.",
            )
        }

        val permissionReport = permissionChecker.inspect(context)
        val requiredNow = listOf(
            ShoFastPermissionType.ACCESSIBILITY,
            ShoFastPermissionType.OVERLAY,
        )
        val missingRequired = requiredNow.filter { it in permissionReport.missingTypes }
        if (missingRequired.isNotEmpty()) {
            val names = missingRequired.joinToString(" & ") { it.title }
            return AutopilotLaunchResult.MissingPermissions(
                missing = missingRequired,
                message = "Aktifkan izin $names terlebih dahulu sebelum menjalankan Autopilot.",
            )
        }

        val localPath = item.localFilePath?.trim()
        val hasLocalMp4 = !localPath.isNullOrBlank() && fileExistsChecker(localPath)
        if (!hasLocalMp4) {
            if (enqueueOnMissingMedia) {
                preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
                    queueId = item.id,
                    expedited = true,
                    reason = "manual_missing_mp4",
                )
            }
            return AutopilotLaunchResult.PendingLocalMedia(
                message = "Video #${item.sequenceNumber} belum ada di staging lokal HP. " +
                    "Unduhan prioritas tinggi sedang dijalankan — coba jalankan kembali setelah status Siap.",
            )
        }

        runCatching {
            serviceStarter(context, item.id, "manual")
        }

        return AutopilotLaunchResult.ReadyStub(
            message = "Video #${item.sequenceNumber} siap — Overlay & Accessibility terhubung di Fase 7.",
        )
    }

    override fun notifyImmediatePostPersisted(
        context: Context,
        item: QueueEntity,
        fileExistsChecker: (String) -> Boolean,
    ): AutopilotLaunchResult {
        val currentDeviceId = securePrefs.getDeviceId()
        val ownedByCurrent = currentDeviceId.isNullOrBlank() || item.targetDeviceId == currentDeviceId
        if (ownedByCurrent) {
            preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
                queueId = item.id,
                expedited = true,
                reason = "immediate_post_created",
            )
        } else {
            preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
                reason = "immediate_post_other_device",
            )
        }

        val check = requestManualExecutionInternal(
            context = context,
            item = item,
            fileExistsChecker = fileExistsChecker,
            enqueueOnMissingMedia = false,
        )
        return when (check) {
            is AutopilotLaunchResult.ReadyStub -> AutopilotLaunchResult.ReadyStub(
                message = "Video #${item.sequenceNumber} disimpan (Posting Langsung) dan siap — " +
                    "Overlay & Accessibility terhubung di Fase 7.",
            )

            is AutopilotLaunchResult.PendingLocalMedia -> AutopilotLaunchResult.PendingLocalMedia(
                message = "Video #${item.sequenceNumber} disimpan (Posting Langsung). " +
                    "Pre-download prioritas tinggi sedang berjalan di latar belakang.",
            )

            is AutopilotLaunchResult.MissingPermissions -> AutopilotLaunchResult.MissingPermissions(
                missing = check.missing,
                message = "Video #${item.sequenceNumber} tersimpan (Posting Langsung), namun izin " +
                    "${check.missing.joinToString(" & ") { it.title }} belum aktif.",
            )

            is AutopilotLaunchResult.WrongDevice -> AutopilotLaunchResult.WrongDevice(
                message = "Video #${item.sequenceNumber} disimpan (Posting Langsung) untuk perangkat target lain.",
            )
        }
    }

    override fun triggerSyncAndPreDownload(
        queueId: String?,
        expedited: Boolean,
        reason: String,
    ) {
        preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
            queueId = queueId,
            expedited = expedited,
            reason = reason,
        )
    }

    override fun scheduleExactAlarm(
        queueId: String,
        triggerAtMillis: Long,
    ) {
        alarmScheduler(queueId, triggerAtMillis)
    }

    override fun cancelScheduledAlarm(
        context: Context,
        queueId: String,
    ) {
        alarmCanceler(queueId)
    }

    override fun cancelAlarmAndCleanupLocalFiles(
        context: Context,
        queueId: String,
        localFilePath: String?,
        localThumbnailPath: String?,
    ) {
        cancelScheduledAlarm(context, queueId)
        mediaStoreHelper.deletePublishedAndStagingFiles(
            queueId = queueId,
            localFilePath = localFilePath,
            localThumbnailPath = localThumbnailPath,
            deleteThumbnail = true,
        )
    }
}
