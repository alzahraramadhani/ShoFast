package com.shofast.app.data.repository

import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.DeviceDirectoryCache
import com.shofast.app.data.local.DeviceSettingsDao
import com.shofast.app.data.local.DeviceSettingsEntity
import com.shofast.app.data.local.LogDao
import com.shofast.app.data.local.LogEntity
import com.shofast.app.data.local.PairedDeviceSummary
import com.shofast.app.data.local.PendingSyncDao
import com.shofast.app.data.local.PendingSyncEntity
import com.shofast.app.data.local.ProductEntity
import com.shofast.app.data.local.QueueDao
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.local.toSummary
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.remote.dto.AutomationLogResponseDto
import com.shofast.app.data.remote.dto.DeviceSettingsResponseDto
import com.shofast.app.data.remote.dto.OfflineMutationDto
import com.shofast.app.data.remote.dto.OfflineSyncBatchRequestDto
import com.shofast.app.data.remote.dto.QueueItemResponseDto
import com.shofast.app.data.remote.dto.QueueItemUpdateRequestDto
import com.shofast.app.data.remote.dto.QueueProductResponseDto
import com.shofast.app.data.remote.dto.SingleQueueCreateRequestDto
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import com.shofast.app.service.AutopilotForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.LocalTime
import java.time.ZonedDateTime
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
    private val deviceDirectoryCache: DeviceDirectoryCache,
) {

    internal var activeQueueIdProvider: () -> String? = {
        AutopilotForegroundService.currentActiveQueueId()
    }

    constructor(
        apiClient: ShoFastApiClient,
        queueDao: QueueDao,
        deviceSettingsDao: DeviceSettingsDao,
        logDao: LogDao,
        pendingSyncDao: PendingSyncDao,
        securePrefs: SecurePrefsManager,
        localRescheduler: LocalRandomRescheduler,
        json: Json,
    ) : this(
        apiClient = apiClient,
        queueDao = queueDao,
        deviceSettingsDao = deviceSettingsDao,
        logDao = logDao,
        pendingSyncDao = pendingSyncDao,
        securePrefs = securePrefs,
        localRescheduler = localRescheduler,
        json = json,
        deviceDirectoryCache = DeviceDirectoryCache.inMemory(json),
    )

    /**
     * Observes all known owner devices (active and revoked/inactive) so QueueScreen can render
     * human-readable device badges even for historical queue items from revoked phones.
     */
    fun observeAllKnownDevices(): Flow<List<PairedDeviceSummary>> =
        combine(
            deviceDirectoryCache.devicesFlow,
            securePrefs.currentDeviceIdFlow,
        ) { cached, currentDeviceId ->
            val currentSummary = currentDeviceId?.takeIf { it.isNotBlank() }?.let { id ->
                PairedDeviceSummary(
                    id = id,
                    deviceName = securePrefs.getDeviceName().orEmpty().ifBlank { "Perangkat Ini" },
                    shopeeAccountLabel = securePrefs.getShopeeAccountLabel().orEmpty(),
                    isActive = true,
                )
            }
            val merged = buildList {
                if (cached.isNotEmpty()) {
                    addAll(cached)
                    if (currentSummary != null && cached.none { it.id == currentSummary.id }) {
                        add(0, currentSummary)
                    }
                } else if (currentSummary != null) {
                    add(currentSummary)
                }
            }
            // Place current device first for predictable UX
            if (currentDeviceId.isNullOrBlank()) {
                merged
            } else {
                merged.sortedByDescending { it.id == currentDeviceId }
            }
        }

    /**
     * Observes strictly active paired devices for Studio & Batch target-device pickers.
     */
    fun observeAvailableDevices(): Flow<List<PairedDeviceSummary>> =
        observeAllKnownDevices().map { devices -> devices.filter { it.isActive } }

    suspend fun refreshDevicesFromServer(): List<PairedDeviceSummary> {
        val response = apiClient.listDevices()
        val summaries = response.items.map { it.toSummary() }
        deviceDirectoryCache.saveDevices(summaries)
        return summaries
    }

    suspend fun getQueueItemWithProducts(queueId: String): QueueItemWithProducts? =
        queueDao.getQueueWithProducts(queueId)

    suspend fun fetchQueueItemDetail(queueId: String): QueueItemWithProducts {
        val dto = apiClient.getQueueItem(queueId)
        val existing = queueDao.getQueueWithProducts(queueId)?.item
        val entity = mapServerQueueDto(dto = dto, existing = existing)
        val products = dto.products.map { it.toEntity() }
        queueDao.replaceQueueItemWithProducts(entity, products)
        return QueueItemWithProducts(entity, products)
    }

    suspend fun createSingleQueueItem(request: SingleQueueCreateRequestDto): QueueItemWithProducts {
        val dto = apiClient.createSingleQueueItem(request)
        val entity = mapServerQueueDto(dto = dto, existing = null)
        val products = dto.products.map { it.toEntity() }
        queueDao.replaceQueueItemWithProducts(entity, products)
        return QueueItemWithProducts(entity, products)
    }

    suspend fun updateQueueItem(
        queueId: String,
        request: QueueItemUpdateRequestDto,
        clearLocalMedia: Boolean = false,
    ): QueueItemWithProducts {
        val dto = apiClient.updateQueueItem(queueId, request)
        val existing = queueDao.getQueueWithProducts(queueId)?.item
        val entity = mapServerQueueDto(
            dto = dto,
            existing = existing,
            forceClearLocalMedia = clearLocalMedia,
        )
        val products = dto.products.map { it.toEntity() }
        queueDao.replaceQueueItemWithProducts(entity, products)
        return QueueItemWithProducts(entity, products)
    }

    /**
     * Reschedules a queue item to a new random WIB slot (>=45m cooldown).
     * Uses FastAPI online when reachable; falls back to offline LocalRandomRescheduler
     * ONLY for items owned by the current device (preventing 403 FORBIDDEN_DEVICE_SCOPE
     * errors during `/api/v1/sync/offline-batch` replay), while preserving staged local MP4 files.
     */
    suspend fun rescheduleQueueItemRandom(queueId: String): ZonedDateTime {
        val existing = queueDao.getQueueWithProducts(queueId)?.item
        if (securePrefs.isPaired()) {
            try {
                val dto = apiClient.rescheduleQueueItem(
                    queueId = queueId,
                    request = com.shofast.app.data.remote.dto.QueueRescheduleRequestDto(
                        expectedVersion = existing?.version,
                    ),
                )
                val entity = mapServerQueueDto(dto = dto, existing = existing)
                queueDao.replaceQueueItemWithProducts(entity, dto.products.map { it.toEntity() })
                return CanonicalTimestamp.parseToZoneOrNull(
                    entity.scheduledAt,
                    LocalRandomRescheduler.WIB_ZONE,
                ) ?: ZonedDateTime.now(LocalRandomRescheduler.WIB_ZONE)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: com.shofast.app.data.remote.ShoFastApiException) {
                throw ex
            } catch (_: Exception) {
                // Server unreachable -> offline-first local random reschedule (current device only)
            }
        }
        val currentDeviceId = securePrefs.getDeviceId()
        if (existing == null) {
            throw IllegalArgumentException("Antrean $queueId tidak ditemukan di cache lokal.")
        }
        if (currentDeviceId.isNullOrBlank() || existing.targetDeviceId != currentDeviceId) {
            throw IllegalStateException(
                "Jadwal ulang offline hanya didukung untuk antrean perangkat ini. Hubungkan ke server untuk mengubah antrean perangkat lain.",
            )
        }
        return rescheduleLocallyOnOverlayCancel(queueId)
    }

    suspend fun retryQueueItem(queueId: String): QueueItemWithProducts {
        val existing = queueDao.getQueueWithProducts(queueId)?.item
        val dto = apiClient.retryQueueItem(queueId)
        val entity = mapServerQueueDto(dto = dto, existing = existing)
        val products = dto.products.map { it.toEntity() }
        queueDao.replaceQueueItemWithProducts(entity, products)
        return QueueItemWithProducts(entity, products)
    }

    /**
     * Deletes a queue item on FastAPI (if paired) and cleans up Room + orphaned pending mutations.
     * Returns the deleted local entity so callers can also cancel alarms and remove staging files.
     */
    suspend fun deleteQueueItem(queueId: String): QueueEntity? {
        val existing = queueDao.getQueueWithProducts(queueId)?.item
        if (securePrefs.isPaired()) {
            try {
                apiClient.deleteQueueItem(queueId)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: com.shofast.app.data.remote.ShoFastApiException) {
                if (ex.statusCode != 404) throw ex
            }
        }
        pendingSyncDao.deleteQueueMutationsForItem(queueId)
        queueDao.deleteQueueItem(queueId)
        return existing
    }

    fun observeAllQueue(): Flow<List<QueueItemWithProducts>> = queueDao.observeAllQueueWithProducts()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeCurrentDeviceQueue(): Flow<List<QueueItemWithProducts>> =
        securePrefs.currentDeviceIdFlow.flatMapLatest { deviceId ->
            if (deviceId.isNullOrBlank()) {
                flowOf(emptyList())
            } else {
                queueDao.observeDeviceQueueWithProducts(deviceId)
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeNextScheduledForCurrentDevice(): Flow<QueueItemWithProducts?> =
        securePrefs.currentDeviceIdFlow.flatMapLatest { deviceId ->
            if (deviceId.isNullOrBlank()) {
                flowOf(null)
            } else {
                queueDao.observeNextScheduledForDevice(deviceId)
            }
        }

    fun observeActiveQueueCount(): Flow<Int> = queueDao.observeActiveQueueCount()

    fun observeRecentLogs(limit: Int = 30): Flow<List<LogEntity>> = logDao.observeRecentLogs(limit)

    fun observeUnreadErrorCount(): Flow<Int> = logDao.observeUnreadErrorCount()

    fun observePendingSyncCount(): Flow<Int> = pendingSyncDao.observePendingCount()

    fun observeDeviceSettings(deviceId: String): Flow<DeviceSettingsEntity?> =
        deviceSettingsDao.observeSettings(deviceId)

    suspend fun refreshQueueFromServer(deviceId: String? = null): List<QueueEntity> {
        val fetchedDtos = LinkedHashMap<String, QueueItemResponseDto>()
        var offset = 0
        var firstTotal: Int? = null
        var lastTotal = 0
        var reachedEnd = false

        for (page in 0 until MAX_QUEUE_REFRESH_PAGES) {
            val response = apiClient.listQueueItems(
                deviceId = deviceId,
                limit = QUEUE_REFRESH_PAGE_SIZE,
                offset = offset,
            )
            if (firstTotal == null) {
                firstTotal = response.total
            }
            lastTotal = response.total
            for (dto in response.items) {
                fetchedDtos[dto.id] = dto
            }
            offset += response.items.size
            if (response.items.isEmpty() || offset >= response.total) {
                reachedEnd = true
                break
            }
        }

        val pendingQueueIds = pendingSyncDao.getPendingQueueItemIds().toSet()
        val activeQueueId = activeQueueIdProvider()?.takeIf { it.isNotBlank() }
        val serverIds = fetchedDtos.keys
        val entities = mutableListOf<QueueEntity>()
        for (dto in fetchedDtos.values) {
            val existing = queueDao.getQueueWithProducts(dto.id)?.item
            // Never clobber local offline mutations or an actively uploading item mid-execution
            if ((dto.id in pendingQueueIds || dto.id == activeQueueId) && existing != null) {
                entities.add(existing)
                continue
            }
            val entity = mapServerQueueDto(dto = dto, existing = existing)
            val products = dto.products.map { it.toEntity() }
            queueDao.replaceQueueItemWithProducts(entity, products)
            entities.add(entity)
        }
        // Reconcile items deleted on server/another device only when pagination reached a consistent full dataset
        val totalStableAcrossPages = firstTotal == null || firstTotal == lastTotal
        if (reachedEnd && lastTotal <= offset && totalStableAcrossPages) {
            val localScopedIds = if (deviceId.isNullOrBlank()) {
                queueDao.getAllQueueIds()
            } else {
                queueDao.getQueueIdsForDevice(deviceId)
            }
            val staleIds = localScopedIds.filter { id ->
                id !in serverIds && id !in pendingQueueIds && id != activeQueueId
            }
            if (staleIds.isNotEmpty()) {
                staleIds.chunked(500).forEach { chunk ->
                    queueDao.deleteQueueItemsByIds(chunk)
                }
            }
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
     * Marks all local logs as read immediately in Room (offline-first) and best-effort
     * notifies FastAPI `/api/v1/logs/ack-read` when paired & online.
     */
    suspend fun acknowledgeAllLogsRead() {
        val nowIso = CanonicalTimestamp.nowUtc()
        logDao.markAllRead(nowIso)
        if (!securePrefs.isPaired()) return
        try {
            apiClient.acknowledgeLogsRead()
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: Exception) {
            // Keep local Room read state intact when PC/VPS is offline
        }
    }

    fun getServerBaseUrl(): String? = securePrefs.getServerBaseUrl()

    fun isPaired(): Boolean = securePrefs.isPaired()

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
        val currentDeviceId = securePrefs.getDeviceId()
        require(currentDeviceId.isNullOrBlank() || item.targetDeviceId == currentDeviceId) {
            "Jadwal ulang offline hanya didukung untuk antrean perangkat ini."
        }
        require(item.status != "completed") {
            "Antrean yang sudah selesai (completed) tidak dapat dijadwalkan ulang."
        }
        val settings = deviceSettingsDao.getSettings(item.targetDeviceId)

        val rawWindowStart = parseLocalTimeOrDefault(settings?.windowStartTime, LocalTime.of(9, 0))
        val rawWindowEnd = parseLocalTimeOrDefault(settings?.windowEndTime, LocalTime.of(17, 0))
        val rawDailyQuota = (settings?.dailyVideoQuota ?: 5).coerceAtLeast(1)
        val minCooldown = maxOf(
            settings?.minCooldownMinutes ?: LocalRandomRescheduler.DEFAULT_MIN_COOLDOWN_MINUTES,
            LocalRandomRescheduler.DEFAULT_MIN_COOLDOWN_MINUTES,
        )

        val (windowStart, windowEnd, dailyQuota) = resolveFeasibleWindowParams(
            rawWindowStart = rawWindowStart,
            rawWindowEnd = rawWindowEnd,
            rawDailyQuota = rawDailyQuota,
            minCooldownMinutes = minCooldown,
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

        val isoScheduledAt = CanonicalTimestamp.formatUtc(newSlotWib.toInstant())
        val nowIso = CanonicalTimestamp.nowUtc()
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
     * Handles the Overlay `[Tunda 5 Menit]` snooze action offline-first:
     * - Shifts `scheduled_at` to `+5m + SecureRandom jitter (15..45s)`.
     * - Clears `is_immediate = 0`, preserves staged MP4 (`localFilePath`), and keeps `ready`/`scheduled`.
     * - Enqueues an idempotent `queue_reschedule` mutation for later sync when PC/VPS is online.
     */
    suspend fun snoozeQueueItemOfflineFirst(
        queueId: String,
        newScheduledAtUtc: String,
    ) {
        val existing = queueDao.getQueueWithProducts(queueId)?.item
            ?: throw IllegalArgumentException("Antrean $queueId tidak ditemukan di cache lokal.")
        val currentDeviceId = securePrefs.getDeviceId()
        require(currentDeviceId.isNullOrBlank() || existing.targetDeviceId == currentDeviceId) {
            "Penundaan offline hanya didukung untuk antrean perangkat ini."
        }
        val normalizedScheduledAt = CanonicalTimestamp.normalizeToUtc(newScheduledAtUtc)
        val nowIso = CanonicalTimestamp.nowUtc()
        val preservedStatus = if (!existing.localFilePath.isNullOrBlank()) "ready" else "scheduled"

        queueDao.updateScheduleLocally(
            queueId = queueId,
            newScheduledAt = normalizedScheduledAt,
            status = preservedStatus,
            updatedAt = nowIso,
        )

        val payload = buildJsonObject {
            put("scheduled_at", normalizedScheduledAt)
        }
        pendingSyncDao.enqueue(
            PendingSyncEntity(
                clientMutationId = UUID.randomUUID().toString(),
                mutationType = MUTATION_QUEUE_RESCHEDULE,
                queueItemId = queueId,
                expectedVersion = existing.version,
                payloadJson = payload.toString(),
                occurredAt = nowIso,
            ),
        )
    }

    /**
     * Reverts a locally-active queue item back to `ready` (`is_immediate = 0`) after the user
     * taps emergency `[STOP]` on the Mini Floating HUD, preserving the staged MP4 intact.
     */
    suspend fun revertItemAfterEmergencyStopLocal(queueId: String) {
        queueDao.revertProcessingToReadyAfterStop(
            queueId = queueId,
            updatedAt = CanonicalTimestamp.nowUtc(),
        )
    }

    /**
     * Marks a queue item as `processing` strictly locally in Room (never pushed to PendingSync)
     * so concurrent sync/UI observe active execution without leaking transient device state.
     */
    suspend fun markProcessingLocalOnly(queueId: String) {
        queueDao.updateLocalStatusOnly(
            queueId = queueId,
            status = "processing",
            updatedAt = CanonicalTimestamp.nowUtc(),
        )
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
        val nowIso = CanonicalTimestamp.nowUtc()
        val normalizedPostedAt = CanonicalTimestamp.normalizeNullableToUtc(postedAtIso)
        val safeError = errorMessage?.let { LogRedactor.redact(it) }

        queueDao.updateStatusLocally(
            queueId = queueId,
            status = newStatus,
            newVersion = current.version,
            localFilePath = localFilePath,
            postedAt = normalizedPostedAt,
            errorMessage = safeError,
            updatedAt = nowIso,
        )

        val payload = buildJsonObject {
            put("status", newStatus)
            if (localFilePath != null) put("local_file_path", localFilePath)
            if (normalizedPostedAt != null) put("posted_at", normalizedPostedAt)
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
     * Records a transient auto-retry reschedule (e.g., `SCREEN_LOCKED_TIMEOUT` +5m + jitter)
     * offline-first in Room and enqueues an idempotent `queue_status_update` mutation carrying
     * `status`, `scheduled_at`, `retry_count`, and redacted `error_message`.
     */
    suspend fun scheduleTransientRetryOfflineFirst(
        queueId: String,
        newScheduledAtUtc: String,
        newRetryCount: Int,
        errorMessage: String?,
    ) {
        val current = queueDao.getQueueWithProducts(queueId)?.item
            ?: throw IllegalArgumentException("Antrean $queueId tidak ditemukan di cache lokal.")
        val nowIso = CanonicalTimestamp.nowUtc()
        val normalizedScheduledAt = CanonicalTimestamp.normalizeToUtc(newScheduledAtUtc)
        val safeRetry = newRetryCount.coerceIn(0, 5)
        val safeError = errorMessage?.let { LogRedactor.redact(it) }
        val preservedStatus = if (!current.localFilePath.isNullOrBlank()) "ready" else "scheduled"

        queueDao.updateRetryScheduleLocally(
            queueId = queueId,
            newScheduledAt = normalizedScheduledAt,
            status = preservedStatus,
            retryCount = safeRetry,
            errorMessage = safeError,
            updatedAt = nowIso,
        )

        val payload = buildJsonObject {
            put("status", preservedStatus)
            put("scheduled_at", normalizedScheduledAt)
            put("retry_count", safeRetry)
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
        val nowIso = CanonicalTimestamp.nowUtc()
        val redactedMsg = LogRedactor.redact(message).take(1000)
        val redactedDump = debugNodeDump?.let { LogRedactor.redactNodeDump(it, maxUtf8Bytes = 4096) }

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
     * Replays queued offline Room mutations to `POST /api/v1/sync/offline-batch` in waves.
     *
     * Wave-based replay sends at most one earliest queue mutation per `queue_item_id` per HTTP
     * batch (plus all log mutations). When a queue mutation is applied and PostgreSQL's trigger
     * increments `version`, subsequent chained offline mutations for the same `queue_item_id`
     * (e.g., offline `[Batal]` reschedule followed later by offline `completed`) have their
     * `expected_version` updated to the new server version before the next wave—preventing
     * false `version_conflict` reversals and duplicate Shopee uploads.
     */
    suspend fun syncPendingMutations(): SyncReplaySummary {
        var applied = 0
        var duplicated = 0
        var conflicts = 0
        var errors = 0
        val failedMutationIds = mutableSetOf<String>()
        val blockedQueueIds = mutableSetOf<String>()
        val conflictQueueIds = mutableSetOf<String>()

        for (waveIdx in 0 until MAX_SYNC_WAVES) {
            val allPending = pendingSyncDao.getPendingBatch(limit = 200)
            if (allPending.isEmpty()) break

            val wave = mutableListOf<PendingSyncEntity>()
            val seenQueueIdsInWave = mutableSetOf<String>()

            for (entity in allPending) {
                if (wave.size >= 100) break
                if (entity.clientMutationId in failedMutationIds) continue

                val isQueueMutation = entity.mutationType != MUTATION_LOG_CREATE &&
                    entity.queueItemId != null
                if (isQueueMutation) {
                    val qId = entity.queueItemId!!
                    if (qId in blockedQueueIds || !seenQueueIdsInWave.add(qId)) {
                        continue
                    }
                }
                wave.add(entity)
            }

            if (wave.isEmpty()) break

            val mutationById = wave.associateBy { it.clientMutationId }
            val dtos = wave.map { entity ->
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
                    occurredAt = CanonicalTimestamp.normalizeToUtc(entity.occurredAt),
                )
            }

            val response = apiClient.syncOfflineBatch(OfflineSyncBatchRequestDto(mutations = dtos))
            val toDelete = mutableListOf<String>()
            var waveProgressed = false

            for (result in response.results) {
                val original = mutationById[result.clientMutationId]
                when (result.outcome) {
                    "applied" -> {
                        applied++
                        waveProgressed = true
                        toDelete.add(result.clientMutationId)
                        val qId = original?.queueItemId
                        val newVer = result.newVersion
                        if (qId != null && original.mutationType != MUTATION_LOG_CREATE && newVer != null) {
                            queueDao.updateVersion(qId, newVer)
                            pendingSyncDao.updateExpectedVersionForQueueItem(qId, newVer)
                        }
                    }

                    "duplicate_ignored" -> {
                        duplicated++
                        waveProgressed = true
                        toDelete.add(result.clientMutationId)
                    }

                    "version_conflict" -> {
                        conflicts++
                        waveProgressed = true
                        toDelete.add(result.clientMutationId)
                        original?.queueItemId?.let { qId ->
                            conflictQueueIds.add(qId)
                            blockedQueueIds.add(qId)
                            // Drop remaining queued mutations built on the conflicted pre-conflict version
                            pendingSyncDao.deleteQueueMutationsForItem(qId)
                        }
                    }

                    else -> {
                        errors++
                        failedMutationIds.add(result.clientMutationId)
                        if (original?.queueItemId != null && original.mutationType != MUTATION_LOG_CREATE) {
                            blockedQueueIds.add(original.queueItemId)
                        }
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

            if (!waveProgressed) break
        }

        // Reconcile any genuine version conflicts by fetching authoritative server state into Room
        for (queueId in conflictQueueIds) {
            try {
                val fresh = apiClient.getQueueItem(queueId)
                val existing = queueDao.getQueueWithProducts(queueId)?.item
                queueDao.replaceQueueItemWithProducts(
                    mapServerQueueDto(dto = fresh, existing = existing),
                    fresh.products.map { it.toEntity() },
                )
            } catch (ex: CancellationException) {
                throw ex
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

    private fun shouldPreserveLocalVideo(
        existing: QueueEntity?,
        incoming: QueueItemResponseDto,
    ): Boolean {
        if (existing == null) return false
        val hashUnchanged = existing.fileHashSha256 == null ||
            incoming.fileHashSha256 == existing.fileHashSha256
        return incoming.backendTaskId == existing.backendTaskId &&
            incoming.targetDeviceId == existing.targetDeviceId &&
            incoming.tiktokUrl == existing.tiktokUrl &&
            hashUnchanged
    }

    private fun shouldPreserveLocalThumbnail(
        existing: QueueEntity?,
        incoming: QueueItemResponseDto,
    ): Boolean {
        if (existing == null) return false
        return shouldPreserveLocalVideo(existing, incoming) &&
            incoming.thumbnailTaskId == existing.thumbnailTaskId
    }

    private fun mapServerQueueDto(
        dto: QueueItemResponseDto,
        existing: QueueEntity?,
        forceClearLocalMedia: Boolean = false,
    ): QueueEntity {
        val currentDeviceId = securePrefs.getDeviceId()?.takeIf { it.isNotBlank() }
        val isOwnedByCurrentDevice = currentDeviceId != null && dto.targetDeviceId == currentDeviceId
        val videoChanged = existing != null && !shouldPreserveLocalVideo(existing, dto)
        val thumbChanged = existing != null && !shouldPreserveLocalThumbnail(existing, dto)
        val invalidateLocalVideo = forceClearLocalMedia || videoChanged || !isOwnedByCurrentDevice
        val invalidateLocalThumb = forceClearLocalMedia || thumbChanged
        return dto.toEntity(
            existingLocalFilePath = if (invalidateLocalVideo) null else existing?.localFilePath,
            existingLocalThumbPath = if (invalidateLocalThumb) null else existing?.localThumbnailPath,
            allowServerLocalFilePath = !invalidateLocalVideo && isOwnedByCurrentDevice,
        )
    }

    private fun resolveFeasibleWindowParams(
        rawWindowStart: LocalTime,
        rawWindowEnd: LocalTime,
        rawDailyQuota: Int,
        minCooldownMinutes: Int,
    ): Triple<LocalTime, LocalTime, Int> {
        val directValid = runCatching {
            localRescheduler.validateWindowParameters(
                dailyQuota = rawDailyQuota,
                windowStart = rawWindowStart,
                windowEnd = rawWindowEnd,
                minCooldownMinutes = minCooldownMinutes,
            )
        }.isSuccess
        if (directValid) {
            return Triple(rawWindowStart, rawWindowEnd, rawDailyQuota)
        }

        val windowMinutes = (rawWindowEnd.toSecondOfDay() - rawWindowStart.toSecondOfDay()) / 60
        if (windowMinutes > 0) {
            val maxFeasibleQuota = ((windowMinutes - 1) / minCooldownMinutes + 1).coerceAtLeast(1)
            val clampedQuota = rawDailyQuota.coerceAtMost(maxFeasibleQuota)
            val clampedValid = runCatching {
                localRescheduler.validateWindowParameters(
                    dailyQuota = clampedQuota,
                    windowStart = rawWindowStart,
                    windowEnd = rawWindowEnd,
                    minCooldownMinutes = minCooldownMinutes,
                )
            }.isSuccess
            if (clampedValid) {
                return Triple(rawWindowStart, rawWindowEnd, clampedQuota)
            }
        }

        return Triple(LocalTime.of(9, 0), LocalTime.of(17, 0), 5)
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
        CanonicalTimestamp.parseToZoneOrNull(raw, LocalRandomRescheduler.WIB_ZONE)

    companion object {
        const val MUTATION_QUEUE_STATUS_UPDATE = "queue_status_update"
        const val MUTATION_QUEUE_RESCHEDULE = "queue_reschedule"
        const val MUTATION_LOG_CREATE = "log_create"
        private const val MAX_SYNC_WAVES = 20
        internal const val QUEUE_REFRESH_PAGE_SIZE = 100
        internal const val MAX_QUEUE_REFRESH_PAGES = 10
    }
}

fun QueueItemResponseDto.toEntity(
    existingLocalFilePath: String? = null,
    existingLocalThumbPath: String? = null,
    allowServerLocalFilePath: Boolean = true,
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
    localFilePath = existingLocalFilePath ?: if (allowServerLocalFilePath) localFilePath else null,
    localThumbnailPath = existingLocalThumbPath,
    fileHashSha256 = fileHashSha256,
    captionText = captionText,
    hashtags = hashtags,
    isImmediate = isImmediate,
    scheduledAt = CanonicalTimestamp.normalizeToUtc(scheduledAt),
    postedAt = CanonicalTimestamp.normalizeNullableToUtc(postedAt),
    claimExpiresAt = CanonicalTimestamp.normalizeNullableToUtc(claimExpiresAt),
    cacheExpiresAt = CanonicalTimestamp.normalizeNullableToUtc(cacheExpiresAt),
    status = status,
    retryCount = retryCount,
    version = version,
    errorMessage = errorMessage,
    createdAt = CanonicalTimestamp.normalizeToUtc(createdAt),
    updatedAt = CanonicalTimestamp.normalizeToUtc(updatedAt),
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
    createdAt = CanonicalTimestamp.normalizeToUtc(createdAt),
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
    updatedAt = CanonicalTimestamp.normalizeToUtc(updatedAt),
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
    acknowledgedAt = CanonicalTimestamp.normalizeNullableToUtc(acknowledgedAt),
    createdAt = CanonicalTimestamp.normalizeToUtc(createdAt),
)
