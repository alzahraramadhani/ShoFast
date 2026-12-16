package com.shofast.app.domain.autopilot

import android.content.Context
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.worker.PreDownloadScheduler
import com.shofast.app.domain.permissions.DevicePermissionChecker
import com.shofast.app.domain.permissions.ShoFastPermissionType
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Phase 6 bridge wiring UI manual triggers, immediate posts, and cleanup hooks to
 * [PreDownloadScheduler] and [MediaStoreHelper] while preserving Phase 5 permission
 * parity (`ACCESSIBILITY + OVERLAY`) and device isolation.
 */
@Singleton
class Phase6AutopilotActionBridge @Inject constructor(
    private val permissionChecker: DevicePermissionChecker,
    private val securePrefs: SecurePrefsManager,
    private val preDownloadScheduler: PreDownloadScheduler,
    private val mediaStoreHelper: MediaStoreHelper,
) : AutopilotActionBridge {

    override fun requestManualExecution(
        context: Context,
        item: QueueEntity,
        fileExistsChecker: (String) -> Boolean,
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
            preDownloadScheduler.enqueueImmediateSyncAndPreDownload(
                queueId = item.id,
                expedited = true,
                reason = "manual_missing_mp4",
            )
            return AutopilotLaunchResult.PendingLocalMedia(
                message = "Video #${item.sequenceNumber} belum ada di staging lokal HP. " +
                    "Unduhan prioritas tinggi sedang dijalankan — coba jalankan kembali setelah status Siap.",
            )
        }

        return AutopilotLaunchResult.ReadyStub(
            message = "Izin & file lokal Video #${item.sequenceNumber} siap. " +
                "Overlay hitung mundur 10 detik & Autopilot Shopee Video akan terhubung di Fase 7.",
        )
    }

    override fun notifyImmediatePostPersisted(
        context: Context,
        item: QueueEntity,
        fileExistsChecker: (String) -> Boolean,
    ): AutopilotLaunchResult {
        val currentDeviceId = securePrefs.getDeviceId()
        if (currentDeviceId.isNullOrBlank() || item.targetDeviceId == currentDeviceId) {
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

        val check = requestManualExecution(context, item, fileExistsChecker)
        return when (check) {
            is AutopilotLaunchResult.ReadyStub -> AutopilotLaunchResult.ReadyStub(
                message = "Video #${item.sequenceNumber} disimpan (Posting Langsung). " +
                    "Eksekusi Overlay 10 detik & Accessibility akan terhubung di Fase 7.",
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

    override fun cancelAlarmAndCleanupLocalFiles(
        context: Context,
        queueId: String,
        localFilePath: String?,
        localThumbnailPath: String?,
    ) {
        mediaStoreHelper.deletePublishedAndStagingFiles(
            queueId = queueId,
            localFilePath = localFilePath,
            localThumbnailPath = localThumbnailPath,
            deleteThumbnail = true,
        )
    }
}
