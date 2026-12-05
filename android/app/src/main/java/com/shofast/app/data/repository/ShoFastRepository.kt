package com.shofast.app.data.repository

import com.shofast.app.data.local.DeviceSettingsDao
import com.shofast.app.data.local.DeviceSettingsEntity
import com.shofast.app.data.local.LogDao
import com.shofast.app.data.local.LogEntity
import com.shofast.app.data.local.PendingSyncDao
import com.shofast.app.data.local.PendingSyncEntity
import com.shofast.app.data.local.ProductEntity
import com.shofast.app.data.local.QueueDao
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.remote.dto.AutomationLogResponseDto
import com.shofast.app.data.remote.dto.DeviceSettingsResponseDto
import com.shofast.app.data.remote.dto.OfflineMutationDto
import com.shofast.app.data.remote.dto.OfflineSyncBatchRequestDto
import com.shofast.app.data.remote.dto.QueueItemResponseDto
import com.shofast.app.data.remote.dto.QueueProductResponseDto
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

data class SyncReplaySummary(
    val appliedCount: Int = 0,
    val duplicateIgnoredCount: Int = 0,
    val versionConflictCount: Int = 0,
    val errorCount: Int = 0,
)

/**
 * Offline-first repository coordinating Android Room cache, LocalRandomRescheduler,
 * and FastAPI Single API (REST + SSE + idempotent offline-batch replay).
 */
@Singleton
class ShoFastRepository @Inject constructor(
    private val apiClient: ShoFastApiClient,
    private val queueDao: QueueDao,
    private val deviceSettingsDao: DeviceSettingsDao,
    private val logDao: LogDao,
    private val pendingSyncDao: PendingSyncDao,
    private val securePrefs: SecurePrefsManager,
    private val localRescheduler: LocalRandomRescheduler,
    private val json: Json,
) {

    fun observeAllQueue(): Flow<List<QueueItemWithProducts>> = queueDao.observeAllQueueWithProducts()

    fun observeCurrentDeviceQueue(): Flow<List<QueueItemWithProducts>> {
        val deviceId = securePrefs.getDeviceId().orEmpty()
        return queueDao.observeDeviceQueueWithProducts(deviceId)
    }

    fun observeNextScheduledForCurrentDevice(): Flow<QueueItemWithProducts?> {
        val deviceId = securePrefs.getDeviceId().orEmpty()
        return queueDao.observeNextScheduledForDevice(deviceId)
    }

    fun observeActiveQueueCount(): Flow<Int> = queueDao.observeActiveQueueCount()

    fun observeRecentLogs(limit: Int = 30): Flow<List<LogEntity>> = logDao.observeRecentLogs(limit)

    fun observeUnreadErrorCount(): Flow<Int> = logDao.observeUnreadErrorCount()

    fun observePendingSyncCount(): Flow<Int> = pendingSyncDao.observePendingCount()

    fun observeDeviceSettings(deviceId: String): Flow<DeviceSettingsEntity?> =
        deviceSettingsDao.observeSettings(deviceId)

    suspend fun refreshQueueFromServer(deviceId: String? = null): List<QueueEntity> {
        val response = apiClient.listQueueItems(deviceId = deviceId, limit = 100)
        val entities = mutableListOf<QueueEntity>()
        for (dto in response.items) {
            val existing = queueDao.getQueueWithProducts(dto.id)?.item
            val entity = dto.toEntity(
                existingLocalFilePath = existing?.localFilePath,
                existingLocalThumbPath = existing?.localThumbnailPath,
            )
            val products = dto.products.map { it.toEntity() }
            queueDao.replaceQueueItemWithProducts(entity, products)
            entities.add(entity)
        }
        return entities
    }

    suspend fun refreshCurrentDeviceAndSettings(): DeviceSettingsEntity {
        val me = apiClient.getCurrentDevice()
        val entity = me.settings.toEntity()
        deviceSettingsDao.upsert(entity)
        return entity
    }

    suspend fun refreshLogsFromServer(deviceId: String? = null, limit: Int = 30): List<LogEntity> {
        val response = apiClient.listLogs(deviceId = deviceId, limit = limit)
        val entities = response.items.map { it.toEntity() }
        logDao.upsertLogs(entities)
        return entities
    }

    /**
     * Handles the Overlay [Batal] action offline-first:
     * - Computes the next random WIB slot via LocalRandomRescheduler (>=45m cooldown).
     * - Preserves the staged MP4 (`localFilePath` untouched) and keeps `ready`/`scheduled` status.
     * - Enqueues an idempotent `queue_reschedule` mutation for later sync when PC/VPS is online.
     */
    suspend fun rescheduleLocallyOnOverlayCancel(
        queueId: String,
        nowWib: ZonedDateTime = ZonedDateTime.now(LocalRandomRescheduler.WIB_ZONE),
    ): ZonedDateTime {
        val existingWithProducts = queueDao.getQueueWithProducts(queueId)
            ?: throw IllegalArgumentException("Antrean $queueId tidak ditemukan di cache lokal.")
        val item = existingWithProducts.item
        val settings = deviceSettingsDao.getSettings(item.targetDeviceId)

        val windowStart = parseLocalTimeOrDefault(settings?.windowStartTime, LocalTime.of(9, 0))
        val windowEnd = parseLocalTimeOrDefault(settings?.windowEndTime, LocalTime.of(17, 0))
        val dailyQuota = settings?.dailyVideoQuota ?: 5
        val minCooldown = maxOf(
            settings?.minCooldownMinutes ?: LocalRandomRescheduler.DEFAULT_MIN_COOLDOWN_MINUTES,
            LocalRandomRescheduler.DEFAULT_MIN_COOLDOWN_MINUTES,
        )

        val occupiedTimestamps = queueDao
            .getOccupiedScheduledTimestamps(item.targetDeviceId, excludeQueueId = queueId)
            .mapNotNull { parseZonedDateTimeOrNull(it) }

        val newSlotWib = localRescheduler.pickNextRandomSlot(
            dailyQuota = dailyQuota,
            windowStart = windowStart,
            windowEnd = windowEnd,
            existingScheduledTimestamps = occupiedTimestamps,
            minCooldownMinutes = minCooldown,
            nowWib = nowWib,
        )

        val isoScheduledAt = newSlotWib.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val nowIso = Instant.now().toString()
        val preservedStatus = if (!item.localFilePath.isNullOrBlank()) "ready" else "scheduled"

        queueDao.updateScheduleLocally(
            queueId = queueId,
            newScheduledAt = isoScheduledAt,
            status = preservedStatus,
            updatedAt = nowIso,
        )

        val payload = buildJsonObject {
            put("scheduled_at", isoScheduledAt)
        }
        pendingSyncDao.enqueue(
            PendingSyncEntity(
                clientMutationId = UUID.randomUUID().toString(),
                mutationType = MUTATION_QUEUE_RESCHEDULE,
                queueItemId = queueId,
                expectedVersion = item.version,
                payloadJson = payload.toString(),
                occurredAt = nowIso,
            ),
        )
        return newSlotWib
    }

    /**
     * Records a queue status transition locally (e.g., `completed` or `failed` while PC is off)
     * and enqueues an idempotent `queue_status_update` mutation for later server sync.
     */
    suspend fun updateQueueStatusOfflineFirst(
        queueId: String,
        newStatus: String,
        localFilePath: String? = null,
        postedAtIso: String? = null,
        errorMessage: String? = null,
    ) {
        val current = queueDao.getQueueWithProducts(queueId)?.item
            ?: throw IllegalArgumentException("Antrean $queueId tidak ditemukan di cache lokal.")
        val nowIso = Instant.now().toString()
        val safeError = errorMessage?.let { LogRedactor.redact(it) }

        queueDao.updateStatusLocally(
            queueId = queueId,
            status = newStatus,
            newVersion = current.version,
            localFilePath = localFilePath,
            postedAt = postedAtIso,
            errorMessage = safeError,
            updatedAt = nowIso,
        )

        val payload = buildJsonObject {
            put("status", newStatus)
            if (localFilePath != null) put("local_file_path", localFilePath)
            if (postedAtIso != null) put("posted_at", postedAtIso)
            if (safeError != null) put("error_message", safeError)
        }
        pendingSyncDao.enqueue(
            PendingSyncEntity(
                clientMutationId = UUID.randomUUID().toString(),
                mutationType = MUTATION_QUEUE_STATUS_UPDATE,
                queueItemId = queueId,
                expectedVersion = current.version,
                payloadJson = payload.toString(),
                occurredAt = nowIso,
            ),
        )
    }

    /**
     * Persists a PII-redacted automation log locally and queues idempotent upload to FastAPI.
     */
    suspend fun recordLocalLogOfflineFirst(
        stepName: String,
        status: String,
        message: String,
        queueItemId: String? = null,
        debugNodeDump: String? = null,
    ): LogEntity {
        val eventId = UUID.randomUUID().toString()
        val nowIso = Instant.now().toString()
        val redactedMsg = LogRedactor.redact(message).take(1000)
        val redactedDump = debugNodeDump?.let { LogRedactor.redact(it).take(4096) }

        val entity = LogEntity(
            id = eventId,
            clientEventId = eventId,
            deviceId = securePrefs.getDeviceId(),
            queueItemId = queueItemId,
            stepName = stepName.take(64),
            status = status,
            message = redactedMsg,
            debugNodeDump = redactedDump,
            isRead = false,
            acknowledgedAt = null,
            createdAt = nowIso,
        )
        logDao.insertLog(entity)

        val payload = buildJsonObject {
            put("client_event_id", eventId)
            if (queueItemId != null) put("queue_item_id", queueItemId)
            put("step_name", entity.stepName)
            put("status", entity.status)
            put("message", entity.message)
            if (redactedDump != null) put("debug_node_dump", redactedDump)
        }
        pendingSyncDao.enqueue(
            PendingSyncEntity(
                clientMutationId = eventId,
                mutationType = MUTATION_LOG_CREATE,
                queueItemId = queueItemId,
                expectedVersion = null,
                payloadJson = payload.toString(),
                occurredAt = nowIso,
            ),
        )
        return entity
    }

    /**
     * Replays queued offline Room mutations to `POST /api/v1/sync/offline-batch`.
     * Handles `applied`, `duplicate_ignored`, `version_conflict` (reconciles server truth),
     * and transient `error` (retains for retry).
     */
    suspend fun syncPendingMutations(): SyncReplaySummary {
        val pending = pendingSyncDao.getPendingBatch(limit = 100)
        if (pending.isEmpty()) return SyncReplaySummary()

        val mutationById = pending.associateBy { it.clientMutationId }
        val dtos = pending.map { entity ->
            val payloadObj: JsonObject = try {
                json.parseToJsonElement(entity.payloadJson).jsonObject
            } catch (_: Exception) {
                buildJsonObject {}
            }
            OfflineMutationDto(
                clientMutationId = entity.clientMutationId,
                mutationType = entity.mutationType,
                queueItemId = entity.queueItemId,
                expectedVersion = entity.expectedVersion,
                payload = payloadObj,
                occurredAt = entity.occurredAt,
            )
        }

        val response = apiClient.syncOfflineBatch(OfflineSyncBatchRequestDto(mutations = dtos))
        var applied = 0
        var duplicated = 0
        var conflicts = 0
        var errors = 0
        val toDelete = mutableListOf<String>()
        val conflictQueueIds = mutableSetOf<String>()

        for (result in response.results) {
            val original = mutationById[result.clientMutationId]
            when (result.outcome) {
                "applied" -> {
                    applied++
                    toDelete.add(result.clientMutationId)
                    if (original?.queueItemId != null && result.newVersion != null) {
                        queueDao.updateVersion(original.queueItemId, result.newVersion)
                    }
                }

                "duplicate_ignored" -> {
                    duplicated++
                    toDelete.add(result.clientMutationId)
                }

                "version_conflict" -> {
                    conflicts++
                    toDelete.add(result.clientMutationId)
                    original?.queueItemId?.let { conflictQueueIds.add(it) }
                }

                else -> {
                    errors++
                    pendingSyncDao.recordFailure(
                        id = result.clientMutationId,
                        error = result.message ?: result.serverErrorCode,
                    )
                }
            }
        }

        if (toDelete.isNotEmpty()) {
            pendingSyncDao.deleteByIds(toDelete)
        }

        // Reconcile any version conflicts by fetching authoritative server state into Room
        for (queueId in conflictQueueIds) {
            try {
                val fresh = apiClient.getQueueItem(queueId)
                val existing = queueDao.getQueueWithProducts(queueId)?.item
                queueDao.replaceQueueItemWithProducts(
                    fresh.toEntity(existing?.localFilePath, existing?.localThumbnailPath),
                    fresh.products.map { it.toEntity() },
                )
            } catch (_: Exception) {
                // Keep Room intact; next full sync will converge
            }
        }

        return SyncReplaySummary(
            appliedCount = applied,
            duplicateIgnoredCount = duplicated,
            versionConflictCount = conflicts,
            errorCount = errors,
        )
    }

    private fun parseLocalTimeOrDefault(raw: String?, fallback: LocalTime): LocalTime {
        if (raw.isNullOrBlank()) return fallback
        return try {
            LocalTime.parse(raw)
        } catch (_: Exception) {
            fallback
        }
    }

    private fun parseZonedDateTimeOrNull(raw: String): ZonedDateTime? =
        try {
            OffsetDateTime.parse(raw).atZoneSameInstant(LocalRandomRescheduler.WIB_ZONE)
        } catch (_: Exception) {
            null
        }

    companion object {
        const val MUTATION_QUEUE_STATUS_UPDATE = "queue_status_update"
        const val MUTATION_QUEUE_RESCHEDULE = "queue_reschedule"
        const val MUTATION_LOG_CREATE = "log_create"
    }
}

fun QueueItemResponseDto.toEntity(
    existingLocalFilePath: String? = null,
    existingLocalThumbPath: String? = null,
): QueueEntity = QueueEntity(
    id = id,
    sequenceNumber = sequenceNumber,
    ownerId = ownerId,
    targetDeviceId = targetDeviceId,
    batchId = batchId,
    tiktokUrl = tiktokUrl,
    tiktokVideoId = tiktokVideoId,
    tiktokAuthor = tiktokAuthor,
    videoTitle = videoTitle,
    videoDurationSec = videoDurationSec,
    videoSizeBytes = videoSizeBytes,
    thumbnailTaskId = thumbnailTaskId,
    thumbnailUrl = thumbnailUrl,
    backendTaskId = backendTaskId,
    processedDownloadUrl = processedDownloadUrl,
    localFilePath = existingLocalFilePath ?: localFilePath,
    localThumbnailPath = existingLocalThumbPath,
    fileHashSha256 = fileHashSha256,
    captionText = captionText,
    hashtags = hashtags,
    isImmediate = isImmediate,
    scheduledAt = scheduledAt,
    postedAt = postedAt,
    claimExpiresAt = claimExpiresAt,
    cacheExpiresAt = cacheExpiresAt,
    status = status,
    retryCount = retryCount,
    version = version,
    errorMessage = errorMessage,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

fun QueueProductResponseDto.toEntity(): ProductEntity = ProductEntity(
    id = id,
    queueItemId = queueItemId,
    shopeeUrl = shopeeUrl,
    resolvedUrl = resolvedUrl,
    shopId = shopId,
    itemId = itemId,
    productName = productName,
    price = price ?: 0L,
    originalPrice = originalPrice ?: 0L,
    commissionRate = commissionRate ?: 0.0,
    thumbnailUrl = thumbnailUrl,
    sortOrder = sortOrder,
    createdAt = createdAt,
)

fun DeviceSettingsResponseDto.toEntity(): DeviceSettingsEntity = DeviceSettingsEntity(
    deviceId = deviceId,
    settingsId = id,
    windowStartTime = windowStartTime,
    windowEndTime = windowEndTime,
    dailyVideoQuota = dailyVideoQuota,
    minCooldownMinutes = minCooldownMinutes,
    autoRetryMax = autoRetryMax,
    cleanupAfterPost = cleanupAfterPost,
    defaultAiStyle = defaultAiStyle,
    updatedAt = updatedAt,
)

fun AutomationLogResponseDto.toEntity(): LogEntity = LogEntity(
    id = id,
    clientEventId = clientEventId,
    deviceId = deviceId,
    queueItemId = queueItemId,
    stepName = stepName,
    status = status,
    message = message,
    debugNodeDump = debugNodeDump,
    isRead = isRead,
    acknowledgedAt = acknowledgedAt,
    createdAt = createdAt,
)
