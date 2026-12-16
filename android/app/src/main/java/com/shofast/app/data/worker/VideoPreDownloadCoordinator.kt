package com.shofast.app.data.worker

import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.QueueDao
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.remote.ShoFastApiException
import com.shofast.app.data.remote.dto.QueueStatusUpdateRequestDto
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.service.AutopilotForegroundService
import com.shofast.app.ui.common.ShoFastFormatters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

data class PreDownloadRunSummary(
    val downloadedCount: Int = 0,
    val skippedAlreadyReadyCount: Int = 0,
    val failedQueueIds: List<String> = emptyList(),
    val authFailed: Boolean = false,
    val syncOffline: Boolean = false,
)

sealed interface PreDownloadRunOutcome {
    data class Completed(val summary: PreDownloadRunSummary) : PreDownloadRunOutcome
    data class RetryNeeded(val summary: PreDownloadRunSummary, val reason: String) : PreDownloadRunOutcome
    data class RetriesExhausted(val summary: PreDownloadRunSummary, val reason: String) : PreDownloadRunOutcome
}

/**
 * Coordinates hybrid sync + per-device eager pre-download with HTTP Range resume,
 * SHA-256 verification, local-only `downloading` status, single server `ready` PATCH,
 * server cache deletion ack, and retry-exhaustion preservation (`scheduled` + warning log).
 */
@Singleton
class VideoPreDownloadCoordinator @Inject constructor(
    private val repository: ShoFastRepository,
    private val apiClient: ShoFastApiClient,
    private val queueDao: QueueDao,
    private val securePrefs: SecurePrefsManager,
    private val mediaStoreHelper: MediaStoreHelper,
    private val downloadClient: MediaDownloadClient,
    private val alarmReconciler: QueueAlarmReconciler,
) {

    suspend fun runSyncAndPreDownload(
        targetQueueId: String? = null,
        attemptNumber: Int = 0,
        maxAttempts: Int = MAX_WORK_RETRY_ATTEMPTS,
        triggerReason: String = "sync",
    ): PreDownloadRunOutcome {
        if (!securePrefs.isPaired()) {
            return PreDownloadRunOutcome.Completed(PreDownloadRunSummary())
        }
        val currentDeviceId = securePrefs.getDeviceId()?.takeIf { it.isNotBlank() }
            ?: return PreDownloadRunOutcome.Completed(PreDownloadRunSummary())
        val serverBaseUrl = securePrefs.getServerBaseUrl()?.takeIf { it.isNotBlank() }
            ?: return PreDownloadRunOutcome.Completed(PreDownloadRunSummary())

        var syncOffline = false
        var authFailed = false

        // 1. Replay offline Room mutations first so server does not clobber local completions/reschedules
        try {
            repository.syncPendingMutations()
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: ShoFastApiException) {
            if (ex.statusCode == 401 || ex.statusCode == 403) {
                authFailed = true
            } else {
                syncOffline = true
            }
        } catch (_: Exception) {
            syncOffline = true
        }

        // 2. Pull device list, device settings, and queue delta from FastAPI when online
        if (!authFailed) {
            try {
                runCatchingCancellable { repository.refreshDevicesFromServer() }
                runCatchingCancellable { repository.refreshCurrentDeviceAndSettings() }
                repository.refreshQueueFromServer(deviceId = null)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: ShoFastApiException) {
                if (ex.statusCode == 401 || ex.statusCode == 403) {
                    authFailed = true
                } else {
                    syncOffline = true
                }
            } catch (_: Exception) {
                syncOffline = true
            }
        }

        if (authFailed) {
            runCatchingCancellable { alarmReconciler.reconcileAlarmsForCurrentDevice("predownload_auth_error") }
            return PreDownloadRunOutcome.Completed(
                PreDownloadRunSummary(authFailed = true),
            )
        }

        // 3. Gather candidates STRICTLY owned by currentDeviceId (A53 never downloads A54 items)
        val rawCandidates = queueDao.getDownloadCandidatesForDevice(currentDeviceId)
            .filter { it.targetDeviceId == currentDeviceId }

        val orderedCandidates = if (!targetQueueId.isNullOrBlank()) {
            val prioritized = rawCandidates.filter { it.id == targetQueueId }
            val others = rawCandidates.filterNot { it.id == targetQueueId }
            prioritized + others
        } else {
            rawCandidates
        }

        var downloadedCount = 0
        var skippedCount = 0
        val failedIds = mutableListOf<String>()
        val failureReasons = mutableListOf<String>()

        for (candidate in orderedCandidates) {
            if (candidate.targetDeviceId != currentDeviceId) continue

            val alreadyValid = hasValidLocalMp4(candidate)
            if (alreadyValid) {
                // Best-effort download thumbnail if missing locally, then ensure status is ready
                val thumbPath = ensureLocalThumbnail(candidate, serverBaseUrl)
                if (candidate.status != "ready" ||
                    (thumbPath != null && candidate.localThumbnailPath != thumbPath)
                ) {
                    finalizeReadyItem(
                        item = candidate,
                        stagingFile = File(candidate.localFilePath!!),
                        localThumbPath = thumbPath ?: candidate.localThumbnailPath,
                    )
                }
                skippedCount++
                continue
            }

            when (val itemOutcome = downloadAndVerifyItem(candidate, serverBaseUrl)) {
                is SingleItemOutcome.Downloaded -> {
                    downloadedCount++
                }

                is SingleItemOutcome.SkippedStale -> {
                    // Item was deleted, cancelled, or edited concurrently mid-download
                }

                is SingleItemOutcome.AuthRejected -> {
                    authFailed = true
                    break
                }

                is SingleItemOutcome.TransientError -> {
                    failedIds.add(candidate.id)
                    failureReasons.add("Video #${candidate.sequenceNumber}: ${itemOutcome.reason}")
                }
            }
        }

        // 3b. Sweep orphaned staging MP4/thumbnail files for remotely deleted/completed/cancelled items
        if (!syncOffline && !authFailed) {
            runCatchingCancellable {
                val retainIds = queueDao.getStagingRetainedQueueIdsForDevice(currentDeviceId).toMutableSet()
                AutopilotForegroundService.currentActiveQueueId()?.let { retainIds.add(it) }
                mediaStoreHelper.sweepOrphanedStagingFiles(retainQueueIds = retainIds)
            }
        }

        // 4. Reconcile ExactAlarms for all ready/scheduled items of this device
        runCatchingCancellable {
            alarmReconciler.reconcileAlarmsForCurrentDevice(reason = "predownload_$triggerReason")
        }

        val summary = PreDownloadRunSummary(
            downloadedCount = downloadedCount,
            skippedAlreadyReadyCount = skippedCount,
            failedQueueIds = failedIds,
            authFailed = authFailed,
            syncOffline = syncOffline,
        )

        if (authFailed) {
            return PreDownloadRunOutcome.Completed(summary)
        }

        val hasFailure = failedIds.isNotEmpty() || (syncOffline && orderedCandidates.isEmpty())
        if (!hasFailure) {
            return PreDownloadRunOutcome.Completed(summary)
        }

        val combinedReason = failureReasons.firstOrNull()
            ?: "Server belum dapat dijangkau untuk sinkronisasi antrean."

        return if (attemptNumber + 1 >= maxAttempts) {
            // Retry exhaustion policy: keep item status as 'scheduled' + record warning log
            if (failedIds.isNotEmpty()) {
                val nowIso = CanonicalTimestamp.nowUtc()
                for (qId in failedIds) {
                    queueDao.revertLocalDownloadingToScheduled(
                        queueId = qId,
                        updatedAt = nowIso,
                    )
                }
                runCatchingCancellable {
                    repository.recordLocalLogOfflineFirst(
                        stepName = STEP_PRE_DOWNLOAD_RETRY_EXHAUSTED,
                        status = "warning",
                        message = "Pre-download gagal setelah $maxAttempts percobaan " +
                            "(${failedIds.size} video tetap berstatus terjadwal dan akan dicoba ulang pada sinkronisasi berikutnya). " +
                            LogRedactor.redact(combinedReason),
                        queueItemId = failedIds.firstOrNull(),
                    )
                }
            }
            PreDownloadRunOutcome.RetriesExhausted(summary, combinedReason)
        } else {
            PreDownloadRunOutcome.RetryNeeded(summary, combinedReason)
        }
    }

    private fun hasValidLocalMp4(item: QueueEntity): Boolean {
        val rawPath = item.localFilePath?.trim().orEmpty()
        if (rawPath.isEmpty()) return false
        val file = File(rawPath)
        if (!mediaStoreHelper.isInsideAppSandbox(file)) return false
        if (!file.exists() || !file.isFile || file.length() <= 0L) return false
        val expectedHash = item.fileHashSha256?.trim()
        if (!expectedHash.isNullOrEmpty()) {
            return mediaStoreHelper.verifySha256(file, expectedHash)
        }
        return true
    }

    private suspend fun downloadAndVerifyItem(
        item: QueueEntity,
        serverBaseUrl: String,
    ): SingleItemOutcome {
        val downloadUrl = resolveVideoDownloadUrl(item, serverBaseUrl)
            ?: return SingleItemOutcome.TransientError("URL unduhan backend belum tersedia.")

        val stagingFile = mediaStoreHelper.resolveStagingVideoFile(item.id)
        val partFile = mediaStoreHelper.resolveStagingPartFile(item.id)

        // Keep 'downloading' status strictly LOCAL in Room (do NOT PATCH 'downloading' to server)
        queueDao.updateLocalStatusOnly(
            queueId = item.id,
            status = "downloading",
            updatedAt = CanonicalTimestamp.nowUtc(),
        )

        var promotedToReady = false
        try {
            when (val downloadResult = downloadClient.downloadFileResumable(downloadUrl, partFile, allowRangeResume = true)) {
                is MediaDownloadOutcome.AuthRejected -> {
                    return SingleItemOutcome.AuthRejected(downloadResult.message)
                }

                is MediaDownloadOutcome.TransientFailure -> {
                    return SingleItemOutcome.TransientError(downloadResult.message)
                }

                is MediaDownloadOutcome.Success -> {
                    var effectiveItem = item
                    val expectedHash = item.fileHashSha256?.trim()
                    if (!expectedHash.isNullOrEmpty()) {
                        val shaOk = mediaStoreHelper.verifySha256(partFile, expectedHash)
                        if (!shaOk) {
                            // Backend lazy_refetch_video_if_missing() re-runs FFmpeg and rotates file_hash_sha256
                            val refreshedAfterLazyRefetch = tryRecoverLazyRefetchMetadata(item, partFile)
                            if (refreshedAfterLazyRefetch != null) {
                                effectiveItem = refreshedAfterLazyRefetch
                            } else {
                                runCatching { partFile.delete() }
                                runCatchingCancellable {
                                    repository.recordLocalLogOfflineFirst(
                                        stepName = STEP_PRE_DOWNLOAD_SHA256_MISMATCH,
                                        status = "warning",
                                        message = "Checksum SHA-256 Video #${item.sequenceNumber} tidak cocok; file korup dihapus dan akan diunduh ulang.",
                                        queueItemId = item.id,
                                    )
                                }
                                return SingleItemOutcome.TransientError("Verifikasi SHA-256 gagal (file korup/terpotong).")
                            }
                        }
                    } else if (!partFile.exists() || partFile.length() <= 0L) {
                        runCatching { partFile.delete() }
                        return SingleItemOutcome.TransientError("File hasil unduhan kosong.")
                    }

                    // Re-check Room freshness before promoting: abort cleanly if deleted/cancelled/edited mid-download
                    val latestLocal = queueDao.getQueueWithProducts(effectiveItem.id)?.item
                    if (!isStillSameDownloadTarget(latestLocal, effectiveItem)) {
                        runCatching { partFile.delete() }
                        return SingleItemOutcome.SkippedStale
                    }
                    val itemToFinalize = latestLocal!!.copy(
                        fileHashSha256 = effectiveItem.fileHashSha256 ?: latestLocal.fileHashSha256,
                        version = maxOf(latestLocal.version, effectiveItem.version),
                    )

                    promotePartFileToStaging(partFile, stagingFile)
                    val localThumbPath = ensureLocalThumbnail(itemToFinalize, serverBaseUrl)

                    finalizeReadyItem(
                        item = itemToFinalize,
                        stagingFile = stagingFile,
                        localThumbPath = localThumbPath ?: itemToFinalize.localThumbnailPath,
                    )
                    promotedToReady = true

                    // Best-effort ack to server cache delete AFTER SHA-256 verification passed
                    val taskId = itemToFinalize.backendTaskId?.trim()
                    if (!taskId.isNullOrEmpty() && TASK_ID_REGEX.matches(taskId)) {
                        try {
                            apiClient.deleteVideoCache(taskId)
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (_: Exception) {
                            // Ignore 404 or transient cache purge error; local staging is already verified
                        }
                    }

                    return SingleItemOutcome.Downloaded
                }
            }
        } finally {
            if (!promotedToReady) {
                withContext(NonCancellable) {
                    // Never leave item stuck in local 'downloading' status, and never clobber concurrent terminal edits
                    runCatching {
                        queueDao.revertLocalDownloadingToScheduled(
                            queueId = item.id,
                            updatedAt = CanonicalTimestamp.nowUtc(),
                        )
                    }
                }
            }
        }
    }

    private suspend fun tryRecoverLazyRefetchMetadata(
        item: QueueEntity,
        partFile: File,
    ): QueueEntity? {
        return try {
            val fresh = apiClient.getQueueItem(item.id)
            val freshHash = fresh.fileHashSha256?.trim().orEmpty()
            val sameActiveTarget = fresh.targetDeviceId == item.targetDeviceId &&
                fresh.backendTaskId == item.backendTaskId &&
                fresh.tiktokUrl == item.tiktokUrl &&
                fresh.status in ACTIVE_DOWNLOAD_STATUSES
            if (!sameActiveTarget || freshHash.isEmpty() || freshHash.equals(item.fileHashSha256?.trim(), ignoreCase = true)) {
                return null
            }
            if (!mediaStoreHelper.verifySha256(partFile, freshHash)) {
                return null
            }
            val nowIso = CanonicalTimestamp.nowUtc()
            queueDao.updateServerFileMetadata(
                queueId = item.id,
                fileHashSha256 = freshHash,
                videoSizeBytes = fresh.videoSizeBytes,
                version = fresh.version,
                updatedAt = nowIso,
            )
            item.copy(
                fileHashSha256 = freshHash,
                videoSizeBytes = fresh.videoSizeBytes ?: item.videoSizeBytes,
                version = fresh.version,
            )
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: Exception) {
            null
        }
    }

    private fun isStillSameDownloadTarget(
        latestLocal: QueueEntity?,
        original: QueueEntity,
    ): Boolean {
        if (latestLocal == null) return false
        return latestLocal.targetDeviceId == original.targetDeviceId &&
            latestLocal.status in ACTIVE_DOWNLOAD_STATUSES &&
            latestLocal.backendTaskId == original.backendTaskId &&
            latestLocal.tiktokUrl == original.tiktokUrl
    }

    private suspend fun finalizeReadyItem(
        item: QueueEntity,
        stagingFile: File,
        localThumbPath: String?,
    ) {
        val nowIso = CanonicalTimestamp.nowUtc()
        queueDao.updateLocalDownloadState(
            queueId = item.id,
            status = "ready",
            localFilePath = stagingFile.absolutePath,
            localThumbnailPath = localThumbPath,
            updatedAt = nowIso,
        )

        // PATCH /api/v1/queue/{id}/status ONCE when SHA-256 passes ('ready')
        try {
            val updated = apiClient.updateQueueItemStatus(
                queueId = item.id,
                request = QueueStatusUpdateRequestDto(
                    status = "ready",
                    expectedVersion = item.version,
                    localFilePath = stagingFile.absolutePath,
                ),
            )
            queueDao.updateVersion(item.id, updated.version)
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: ShoFastApiException) {
            if (ex.statusCode == 409) {
                // Re-fetch authoritative version and retry PATCH once if still active for this device
                try {
                    val fresh = apiClient.getQueueItem(item.id)
                    val stillSameVideo = fresh.targetDeviceId == item.targetDeviceId &&
                        fresh.status in ACTIVE_DOWNLOAD_STATUSES &&
                        fresh.backendTaskId == item.backendTaskId &&
                        fresh.tiktokUrl == item.tiktokUrl &&
                        (item.fileHashSha256 == null || fresh.fileHashSha256 == item.fileHashSha256)
                    if (stillSameVideo) {
                        val retried = apiClient.updateQueueItemStatus(
                            queueId = item.id,
                            request = QueueStatusUpdateRequestDto(
                                status = "ready",
                                expectedVersion = fresh.version,
                                localFilePath = stagingFile.absolutePath,
                            ),
                        )
                        queueDao.updateVersion(item.id, retried.version)
                    }
                } catch (inner: CancellationException) {
                    throw inner
                } catch (_: Exception) {
                    // Next sync wave will converge
                }
            } else if (ex.statusCode == 429 || ex.statusCode >= 500) {
                // Keep local 'ready' intact and queue offline sync mutation ONLY for transient 429/5xx
                runCatchingCancellable {
                    repository.updateQueueStatusOfflineFirst(
                        queueId = item.id,
                        newStatus = "ready",
                        localFilePath = stagingFile.absolutePath,
                    )
                }
            }
            // Permanent 4xx (400/401/403/404/422) must NOT poison PendingSyncEntity; next sync reconciles state.
        } catch (_: Exception) {
            // Server momentarily unreachable right after download -> persist offline-first mutation
            runCatchingCancellable {
                repository.updateQueueStatusOfflineFirst(
                    queueId = item.id,
                    newStatus = "ready",
                    localFilePath = stagingFile.absolutePath,
                )
            }
        }
    }

    private suspend fun ensureLocalThumbnail(
        item: QueueEntity,
        serverBaseUrl: String,
    ): String? {
        val existingThumb = item.localThumbnailPath?.trim().orEmpty()
        if (existingThumb.isNotEmpty()) {
            val file = File(existingThumb)
            if (mediaStoreHelper.isInsideAppSandbox(file) && file.exists() && file.length() > 0L) {
                return file.absolutePath
            }
        }

        val thumbUrl = resolveThumbnailDownloadUrl(item, serverBaseUrl) ?: return null
        val tempThumb = File(
            mediaStoreHelper.getStagingThumbnailDirectory(),
            "${MediaStoreHelper.FILE_PREFIX}${MediaStoreHelper.validateQueueId(item.id)}.thumb.part",
        )
        return try {
            val result = downloadClient.downloadFileResumable(
                url = thumbUrl,
                targetPartFile = tempThumb,
                allowRangeResume = false,
            )
            if (result is MediaDownloadOutcome.Success && tempThumb.exists() && tempThumb.length() > 0L) {
                val ext = when {
                    result.contentType?.contains("jpeg", ignoreCase = true) == true -> "jpg"
                    result.contentType?.contains("png", ignoreCase = true) == true -> "png"
                    else -> "webp"
                }
                val finalThumb = mediaStoreHelper.resolveStagingThumbnailFile(item.id, ext)
                promotePartFileToStaging(tempThumb, finalThumb)
                finalThumb.absolutePath
            } else {
                runCatching { tempThumb.delete() }
                null
            }
        } catch (ex: CancellationException) {
            runCatching { tempThumb.delete() }
            throw ex
        } catch (_: Exception) {
            runCatching { tempThumb.delete() }
            null
        }
    }

    private fun promotePartFileToStaging(partFile: File, finalFile: File) {
        if (finalFile.exists()) {
            finalFile.delete()
        }
        if (!partFile.renameTo(finalFile)) {
            partFile.copyTo(finalFile, overwrite = true)
            partFile.delete()
        }
    }

    private fun resolveVideoDownloadUrl(item: QueueEntity, serverBaseUrl: String): String? {
        val fromItem = ShoFastFormatters.resolveMediaUrl(item.processedDownloadUrl, serverBaseUrl)
        if (!fromItem.isNullOrBlank()) return fromItem

        val taskId = item.backendTaskId?.trim()?.takeIf { TASK_ID_REGEX.matches(it) } ?: return null
        return "${serverBaseUrl.trimEnd('/')}/api/v1/videos/download/$taskId"
    }

    private fun resolveThumbnailDownloadUrl(item: QueueEntity, serverBaseUrl: String): String? {
        val fromItem = ShoFastFormatters.resolveMediaUrl(item.thumbnailUrl, serverBaseUrl)
        if (!fromItem.isNullOrBlank()) return fromItem

        val taskId = (item.thumbnailTaskId ?: item.backendTaskId)?.trim()
            ?.takeIf { TASK_ID_REGEX.matches(it) }
            ?: return null
        return "${serverBaseUrl.trimEnd('/')}/api/v1/thumbnails/$taskId"
    }

    private inline fun runCatchingCancellable(block: () -> Unit) {
        try {
            block()
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: Exception) {
            // Best-effort non-fatal side-effect
        }
    }

    private sealed interface SingleItemOutcome {
        data object Downloaded : SingleItemOutcome
        data object SkippedStale : SingleItemOutcome
        data class AuthRejected(val message: String) : SingleItemOutcome
        data class TransientError(val reason: String) : SingleItemOutcome
    }

    companion object {
        const val MAX_WORK_RETRY_ATTEMPTS = 5
        const val STEP_PRE_DOWNLOAD_SHA256_MISMATCH = "PRE_DOWNLOAD_SHA256_MISMATCH"
        const val STEP_PRE_DOWNLOAD_RETRY_EXHAUSTED = "PRE_DOWNLOAD_RETRY_EXHAUSTED"
        private val ACTIVE_DOWNLOAD_STATUSES = setOf("scheduled", "downloading", "ready")
        private val TASK_ID_REGEX = Regex("^[a-zA-Z0-9_-]{8,64}$")
    }
}
