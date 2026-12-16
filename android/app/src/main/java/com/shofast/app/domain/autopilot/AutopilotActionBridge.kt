package com.shofast.app.domain.autopilot

import android.content.Context
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.domain.permissions.DevicePermissionChecker
import com.shofast.app.domain.permissions.ShoFastPermissionType
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

sealed interface AutopilotLaunchResult {
    data class ReadyStub(val message: String) : AutopilotLaunchResult
    data class PendingLocalMedia(val message: String) : AutopilotLaunchResult
    data class MissingPermissions(
        val missing: List<ShoFastPermissionType>,
        val message: String,
    ) : AutopilotLaunchResult

    data class WrongDevice(val message: String) : AutopilotLaunchResult
}

/**
 * Dependency-injected bridge between Phase 5 UI actions (Jalankan Manual, Posting Langsung,
 * Jalankan Sekarang, Edit/Delete cleanup) and the Phase 6-7 Pre-Downloader, ExactAlarm,
 * Floating Overlay, and AccessibilityService execution engines.
 */
interface AutopilotActionBridge {
    fun requestManualExecution(
        context: Context,
        item: QueueEntity,
        fileExistsChecker: (String) -> Boolean = { path -> File(path).exists() },
    ): AutopilotLaunchResult

    fun notifyImmediatePostPersisted(
        context: Context,
        item: QueueEntity,
        fileExistsChecker: (String) -> Boolean = { path -> File(path).exists() },
    ): AutopilotLaunchResult

    /**
     * Phase 6 immediate background sync + eager pre-download trigger hook.
     */
    fun triggerSyncAndPreDownload(
        queueId: String? = null,
        expedited: Boolean = false,
        reason: String = "local_action",
    ) {}

    /**
     * Phase 6 immediate offline-safe ExactAlarm arming hook (e.g., after local reschedule or schedule edit).
     */
    fun scheduleExactAlarm(
        queueId: String,
        triggerAtMillis: Long,
    ) {}

    /**
     * Phase 5 safe hook when only `scheduled_at` changes in Edit Mode (preserving valid local MP4).
     * Phase 6.3 will bind this to cancel/re-register the ExactAlarm PendingIntent.
     */
    fun cancelScheduledAlarm(
        context: Context,
        queueId: String,
    ) {}

    /**
     * Phase 5 safe local cleanup hook when an item is deleted or its TikTok video URL is replaced.
     * Phase 6.3 will extend this binding to also cancel registered ExactAlarm PendingIntents.
     */
    fun cancelAlarmAndCleanupLocalFiles(
        context: Context,
        queueId: String,
        localFilePath: String?,
        localThumbnailPath: String?,
    )
}

@Singleton
class Phase5AutopilotActionBridge @Inject constructor(
    private val permissionChecker: DevicePermissionChecker,
    private val securePrefs: SecurePrefsManager,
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
            return AutopilotLaunchResult.PendingLocalMedia(
                message = "Video #${item.sequenceNumber} belum selesai diunduh ke staging lokal HP. " +
                    "Pre-downloader otomatis & eksekusi Overlay/Accessibility akan terhubung di Fase 6–7.",
            )
        }

        return AutopilotLaunchResult.ReadyStub(
            message = "Izin & file lokal Video #${item.sequenceNumber} siap. " +
                "Overlay hitung mundur 10 detik & Autopilot Shopee Video akan terhubung di Fase 6–7.",
        )
    }

    override fun notifyImmediatePostPersisted(
        context: Context,
        item: QueueEntity,
        fileExistsChecker: (String) -> Boolean,
    ): AutopilotLaunchResult {
        val check = requestManualExecution(context, item, fileExistsChecker)
        return when (check) {
            is AutopilotLaunchResult.ReadyStub -> AutopilotLaunchResult.ReadyStub(
                message = "Video #${item.sequenceNumber} disimpan (Posting Langsung). " +
                    "Eksekusi Overlay 10 detik & Accessibility akan terhubung di Fase 6–7.",
            )

            is AutopilotLaunchResult.PendingLocalMedia -> AutopilotLaunchResult.PendingLocalMedia(
                message = "Video #${item.sequenceNumber} disimpan dengan mode Posting Langsung " +
                    "(is_immediate=true). Pre-download MP4 & Overlay Autopilot akan aktif penuh di Fase 6–7.",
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

    override fun cancelAlarmAndCleanupLocalFiles(
        context: Context,
        queueId: String,
        localFilePath: String?,
        localThumbnailPath: String?,
    ) {
        val allowedRoots = buildList {
            context.filesDir?.let { add(it.canonicalFile) }
            context.cacheDir?.let { add(it.canonicalFile) }
            context.getExternalFilesDir(null)?.let { add(it.canonicalFile) }
            context.externalCacheDir?.let { add(it.canonicalFile) }
        }
        deleteIfWithinAppSandbox(localFilePath, allowedRoots)
        deleteIfWithinAppSandbox(localThumbnailPath, allowedRoots)
    }

    private fun deleteIfWithinAppSandbox(rawPath: String?, allowedRoots: List<File>) {
        if (rawPath.isNullOrBlank()) return
        runCatching {
            val target = File(rawPath).canonicalFile
            val insideSandbox = allowedRoots.any { root ->
                target.path.startsWith(root.path + File.separator) || target == root
            }
            if (insideSandbox && target.exists() && target.isFile) {
                target.delete()
            }
        }
    }
}
