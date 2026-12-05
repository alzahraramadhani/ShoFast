package com.shofast.app.data.local

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation

@Entity(
    tableName = "queue_items",
    indices = [
        Index(value = ["target_device_id", "status", "scheduled_at"]),
        Index(value = ["target_device_id", "updated_at"]),
        Index(value = ["sequence_number"], unique = true),
    ],
)
data class QueueEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo(name = "sequence_number") val sequenceNumber: Long,
    @ColumnInfo(name = "owner_id") val ownerId: String,
    @ColumnInfo(name = "target_device_id") val targetDeviceId: String,
    @ColumnInfo(name = "batch_id") val batchId: String? = null,
    @ColumnInfo(name = "tiktok_url") val tiktokUrl: String,
    @ColumnInfo(name = "tiktok_video_id") val tiktokVideoId: String? = null,
    @ColumnInfo(name = "tiktok_author") val tiktokAuthor: String? = null,
    @ColumnInfo(name = "video_title") val videoTitle: String,
    @ColumnInfo(name = "video_duration_sec") val videoDurationSec: Int = 0,
    @ColumnInfo(name = "video_size_bytes") val videoSizeBytes: Long = 0L,
    @ColumnInfo(name = "thumbnail_task_id") val thumbnailTaskId: String? = null,
    @ColumnInfo(name = "thumbnail_url") val thumbnailUrl: String? = null,
    @ColumnInfo(name = "backend_task_id") val backendTaskId: String? = null,
    @ColumnInfo(name = "processed_download_url") val processedDownloadUrl: String? = null,
    @ColumnInfo(name = "local_file_path") val localFilePath: String? = null,
    @ColumnInfo(name = "local_thumbnail_path") val localThumbnailPath: String? = null,
    @ColumnInfo(name = "file_hash_sha256") val fileHashSha256: String? = null,
    @ColumnInfo(name = "caption_text") val captionText: String = "",
    val hashtags: List<String> = emptyList(),
    @ColumnInfo(name = "is_immediate") val isImmediate: Boolean = false,
    @ColumnInfo(name = "scheduled_at") val scheduledAt: String,
    @ColumnInfo(name = "posted_at") val postedAt: String? = null,
    @ColumnInfo(name = "claim_expires_at") val claimExpiresAt: String? = null,
    @ColumnInfo(name = "cache_expires_at") val cacheExpiresAt: String? = null,
    val status: String = "scheduled",
    @ColumnInfo(name = "retry_count") val retryCount: Int = 0,
    val version: Int = 1,
    @ColumnInfo(name = "error_message") val errorMessage: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: String,
    @ColumnInfo(name = "updated_at") val updatedAt: String,
)

@Entity(
    tableName = "queue_item_products",
    foreignKeys = [
        ForeignKey(
            entity = QueueEntity::class,
            parentColumns = ["id"],
            childColumns = ["queue_item_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["queue_item_id", "sort_order"], unique = true),
    ],
)
data class ProductEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo(name = "queue_item_id") val queueItemId: String,
    @ColumnInfo(name = "shopee_url") val shopeeUrl: String,
    @ColumnInfo(name = "resolved_url") val resolvedUrl: String? = null,
    @ColumnInfo(name = "shop_id") val shopId: String? = null,
    @ColumnInfo(name = "item_id") val itemId: String? = null,
    @ColumnInfo(name = "product_name") val productName: String,
    val price: Long = 0L,
    @ColumnInfo(name = "original_price") val originalPrice: Long = 0L,
    @ColumnInfo(name = "commission_rate") val commissionRate: Double = 0.0,
    @ColumnInfo(name = "thumbnail_url") val thumbnailUrl: String? = null,
    @ColumnInfo(name = "sort_order") val sortOrder: Int,
    @ColumnInfo(name = "created_at") val createdAt: String,
)

data class QueueItemWithProducts(
    @Embedded val item: QueueEntity,
    @Relation(
        parentColumn = "id",
        entityColumn = "queue_item_id",
    )
    val products: List<ProductEntity>,
) {
    val sortedProducts: List<ProductEntity>
        get() = products.sortedBy { it.sortOrder }
}

@Entity(tableName = "device_settings")
data class DeviceSettingsEntity(
    @PrimaryKey
    @ColumnInfo(name = "device_id") val deviceId: String,
    @ColumnInfo(name = "settings_id") val settingsId: String,
    @ColumnInfo(name = "window_start_time") val windowStartTime: String = "09:00:00",
    @ColumnInfo(name = "window_end_time") val windowEndTime: String = "17:00:00",
    @ColumnInfo(name = "daily_video_quota") val dailyVideoQuota: Int = 5,
    @ColumnInfo(name = "min_cooldown_minutes") val minCooldownMinutes: Int = 45,
    @ColumnInfo(name = "auto_retry_max") val autoRetryMax: Int = 2,
    @ColumnInfo(name = "cleanup_after_post") val cleanupAfterPost: Boolean = true,
    @ColumnInfo(name = "default_ai_style") val defaultAiStyle: String =
        "racun shopee, singkat, hook kuat, emoji secukupnya",
    @ColumnInfo(name = "updated_at") val updatedAt: String,
)

@Entity(
    tableName = "automation_logs",
    indices = [
        Index(value = ["client_event_id"], unique = true),
        Index(value = ["device_id", "is_read", "created_at"]),
    ],
)
data class LogEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo(name = "client_event_id") val clientEventId: String? = null,
    @ColumnInfo(name = "device_id") val deviceId: String? = null,
    @ColumnInfo(name = "queue_item_id") val queueItemId: String? = null,
    @ColumnInfo(name = "step_name") val stepName: String,
    val status: String = "info",
    val message: String,
    @ColumnInfo(name = "debug_node_dump") val debugNodeDump: String? = null,
    @ColumnInfo(name = "is_read") val isRead: Boolean = false,
    @ColumnInfo(name = "acknowledged_at") val acknowledgedAt: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: String,
)

@Entity(
    tableName = "pending_sync_mutations",
    indices = [
        Index(value = ["occurred_at"]),
        Index(value = ["queue_item_id"]),
    ],
)
data class PendingSyncEntity(
    @PrimaryKey
    @ColumnInfo(name = "client_mutation_id") val clientMutationId: String,
    @ColumnInfo(name = "mutation_type") val mutationType: String,
    @ColumnInfo(name = "queue_item_id") val queueItemId: String? = null,
    @ColumnInfo(name = "expected_version") val expectedVersion: Int? = null,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    @ColumnInfo(name = "occurred_at") val occurredAt: String,
    val attempts: Int = 0,
    @ColumnInfo(name = "last_error") val lastError: String? = null,
)
