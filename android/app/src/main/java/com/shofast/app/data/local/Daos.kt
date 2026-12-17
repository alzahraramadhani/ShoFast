package com.shofast.app.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface QueueDao {

    @Transaction
    @Query("SELECT * FROM queue_items ORDER BY scheduled_at ASC, sequence_number ASC")
    fun observeAllQueueWithProducts(): Flow<List<QueueItemWithProducts>>

    @Transaction
    @Query("SELECT * FROM queue_items WHERE target_device_id = :deviceId ORDER BY scheduled_at ASC, sequence_number ASC")
    fun observeDeviceQueueWithProducts(deviceId: String): Flow<List<QueueItemWithProducts>>

    @Transaction
    @Query(
        "SELECT * FROM queue_items " +
            "WHERE target_device_id = :deviceId AND status IN ('scheduled', 'downloading', 'ready') " +
            "ORDER BY scheduled_at ASC, sequence_number ASC LIMIT 1"
    )
    fun observeNextScheduledForDevice(deviceId: String): Flow<QueueItemWithProducts?>

    @Query("SELECT COUNT(*) FROM queue_items WHERE status IN ('scheduled', 'downloading', 'ready')")
    fun observeActiveQueueCount(): Flow<Int>

    @Transaction
    @Query("SELECT * FROM queue_items WHERE id = :queueId LIMIT 1")
    suspend fun getQueueWithProducts(queueId: String): QueueItemWithProducts?

    @Query(
        "SELECT scheduled_at FROM queue_items " +
            "WHERE target_device_id = :deviceId AND id != :excludeQueueId " +
            "AND status IN ('scheduled', 'downloading', 'ready', 'processing')"
    )
    suspend fun getOccupiedScheduledTimestamps(
        deviceId: String,
        excludeQueueId: String = "",
    ): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertQueueItems(items: List<QueueEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertQueueItem(item: QueueEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProducts(products: List<ProductEntity>)

    @Query("DELETE FROM queue_item_products WHERE queue_item_id = :queueId")
    suspend fun deleteProductsForQueueItem(queueId: String)

    @Transaction
    suspend fun replaceQueueItemWithProducts(item: QueueEntity, products: List<ProductEntity>) {
        upsertQueueItem(item)
        deleteProductsForQueueItem(item.id)
        if (products.isNotEmpty()) {
            upsertProducts(products)
        }
    }

    @Query(
        "UPDATE queue_items SET status = :status, version = :newVersion, " +
            "is_immediate = CASE WHEN :status IN ('completed', 'failed', 'cancelled') THEN 0 ELSE is_immediate END, " +
            "local_file_path = COALESCE(:localFilePath, local_file_path), " +
            "posted_at = COALESCE(:postedAt, posted_at), " +
            "error_message = :errorMessage, updated_at = :updatedAt " +
            "WHERE id = :queueId"
    )
    suspend fun updateStatusLocally(
        queueId: String,
        status: String,
        newVersion: Int,
        localFilePath: String? = null,
        postedAt: String? = null,
        errorMessage: String? = null,
        updatedAt: String,
    )

    @Query(
        "UPDATE queue_items SET scheduled_at = :newScheduledAt, status = :status, " +
            "is_immediate = 0, claim_expires_at = NULL, updated_at = :updatedAt WHERE id = :queueId"
    )
    suspend fun updateScheduleLocally(
        queueId: String,
        newScheduledAt: String,
        status: String,
        updatedAt: String,
    )

    @Query("UPDATE queue_items SET version = :serverVersion WHERE id = :queueId")
    suspend fun updateVersion(queueId: String, serverVersion: Int)

    @Query("SELECT id FROM queue_items")
    suspend fun getAllQueueIds(): List<String>

    @Query("SELECT id FROM queue_items WHERE target_device_id = :deviceId")
    suspend fun getQueueIdsForDevice(deviceId: String): List<String>

    @Query(
        "SELECT * FROM queue_items " +
            "WHERE target_device_id = :deviceId AND status IN ('scheduled', 'downloading', 'ready') " +
            "ORDER BY is_immediate DESC, scheduled_at ASC, sequence_number ASC"
    )
    suspend fun getDownloadCandidatesForDevice(deviceId: String): List<QueueEntity>

    @Query(
        "SELECT * FROM queue_items " +
            "WHERE target_device_id = :deviceId AND status IN ('scheduled', 'ready') " +
            "ORDER BY is_immediate DESC, scheduled_at ASC, sequence_number ASC"
    )
    suspend fun getSchedulableItemsForDevice(deviceId: String): List<QueueEntity>

    @Query(
        "SELECT * FROM queue_items " +
            "WHERE target_device_id = :deviceId AND status = 'processing' AND updated_at < :staleBeforeUtc"
    )
    suspend fun getStuckProcessingItemsForDevice(
        deviceId: String,
        staleBeforeUtc: String,
    ): List<QueueEntity>

    @Query("UPDATE queue_items SET status = :status, updated_at = :updatedAt WHERE id = :queueId")
    suspend fun updateLocalStatusOnly(
        queueId: String,
        status: String,
        updatedAt: String,
    )

    @Query(
        "UPDATE queue_items SET status = 'scheduled', updated_at = :updatedAt " +
            "WHERE id = :queueId AND status = 'downloading'"
    )
    suspend fun revertLocalDownloadingToScheduled(
        queueId: String,
        updatedAt: String,
    ): Int

    @Query(
        "UPDATE queue_items SET file_hash_sha256 = :fileHashSha256, " +
            "video_size_bytes = COALESCE(:videoSizeBytes, video_size_bytes), " +
            "version = :version, updated_at = :updatedAt " +
            "WHERE id = :queueId"
    )
    suspend fun updateServerFileMetadata(
        queueId: String,
        fileHashSha256: String?,
        videoSizeBytes: Long?,
        version: Int,
        updatedAt: String,
    )

    @Query(
        "SELECT id FROM queue_items " +
            "WHERE target_device_id = :deviceId AND status IN ('scheduled', 'downloading', 'ready', 'processing', 'failed')"
    )
    suspend fun getStagingRetainedQueueIdsForDevice(deviceId: String): List<String>

    @Query(
        "UPDATE queue_items SET status = :status, " +
            "local_file_path = :localFilePath, " +
            "local_thumbnail_path = COALESCE(:localThumbnailPath, local_thumbnail_path), " +
            "updated_at = :updatedAt " +
            "WHERE id = :queueId"
    )
    suspend fun updateLocalDownloadState(
        queueId: String,
        status: String,
        localFilePath: String?,
        localThumbnailPath: String?,
        updatedAt: String,
    )

    @Query(
        "UPDATE queue_items SET scheduled_at = :newScheduledAt, status = :status, " +
            "retry_count = :retryCount, is_immediate = 0, claim_expires_at = NULL, " +
            "error_message = :errorMessage, updated_at = :updatedAt " +
            "WHERE id = :queueId"
    )
    suspend fun updateRetryScheduleLocally(
        queueId: String,
        newScheduledAt: String,
        status: String,
        retryCount: Int,
        errorMessage: String?,
        updatedAt: String,
    )

    @Query(
        "UPDATE queue_items SET status = 'ready', is_immediate = 0, " +
            "claim_expires_at = NULL, updated_at = :updatedAt " +
            "WHERE id = :queueId AND status = 'processing'"
    )
    suspend fun revertProcessingToReadyAfterStop(
        queueId: String,
        updatedAt: String,
    ): Int

    @Query("DELETE FROM queue_items WHERE id = :queueId")
    suspend fun deleteQueueItem(queueId: String)

    @Query("DELETE FROM queue_items WHERE id IN (:queueIds)")
    suspend fun deleteQueueItemsByIds(queueIds: List<String>)
}

@Dao
interface DeviceSettingsDao {

    @Query("SELECT * FROM device_settings WHERE device_id = :deviceId LIMIT 1")
    fun observeSettings(deviceId: String): Flow<DeviceSettingsEntity?>

    @Query("SELECT * FROM device_settings WHERE device_id = :deviceId LIMIT 1")
    suspend fun getSettings(deviceId: String): DeviceSettingsEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(settings: DeviceSettingsEntity)
}

@Dao
interface LogDao {

    @Query("SELECT * FROM automation_logs ORDER BY created_at DESC, rowid DESC LIMIT :limit")
    fun observeRecentLogs(limit: Int = 30): Flow<List<LogEntity>>

    @Query("SELECT COUNT(*) FROM automation_logs WHERE is_read = 0 AND status = 'error'")
    fun observeUnreadErrorCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLogs(logs: List<LogEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertLog(log: LogEntity)

    @Query("UPDATE automation_logs SET is_read = 1, acknowledged_at = :acknowledgedAt WHERE is_read = 0")
    suspend fun markAllRead(acknowledgedAt: String)
}

@Dao
interface PendingSyncDao {

    @Query("SELECT * FROM pending_sync_mutations ORDER BY occurred_at ASC, rowid ASC LIMIT :limit")
    suspend fun getPendingBatch(limit: Int = 100): List<PendingSyncEntity>

    @Query(
        "SELECT DISTINCT queue_item_id FROM pending_sync_mutations " +
            "WHERE queue_item_id IS NOT NULL AND mutation_type != 'log_create'"
    )
    suspend fun getPendingQueueItemIds(): List<String>

    @Query("SELECT COUNT(*) FROM pending_sync_mutations")
    fun observePendingCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun enqueue(mutation: PendingSyncEntity)

    @Query("DELETE FROM pending_sync_mutations WHERE client_mutation_id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM pending_sync_mutations WHERE client_mutation_id = :id")
    suspend fun deleteById(id: String)

    @Query(
        "UPDATE pending_sync_mutations SET expected_version = :newExpectedVersion " +
            "WHERE queue_item_id = :queueItemId AND mutation_type != 'log_create'"
    )
    suspend fun updateExpectedVersionForQueueItem(queueItemId: String, newExpectedVersion: Int)

    @Query(
        "DELETE FROM pending_sync_mutations " +
            "WHERE queue_item_id = :queueItemId AND mutation_type != 'log_create'"
    )
    suspend fun deleteQueueMutationsForItem(queueItemId: String)

    @Query(
        "UPDATE pending_sync_mutations SET attempts = attempts + 1, last_error = :error " +
            "WHERE client_mutation_id = :id"
    )
    suspend fun recordFailure(id: String, error: String?)
}
