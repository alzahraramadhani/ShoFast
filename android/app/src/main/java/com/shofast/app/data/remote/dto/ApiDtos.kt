package com.shofast.app.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class HealthLivenessResponseDto(
    val status: String,
    val service: String = "shofast-api",
)

@Serializable
data class HealthReadinessResponseDto(
    val status: String,
    val database: String,
)

@Serializable
data class DevicePairRequestDto(
    @SerialName("device_name") val deviceName: String,
    @SerialName("shopee_account_label") val shopeeAccountLabel: String = "",
    @SerialName("owner_display_name") val ownerDisplayName: String = "Owner",
)

@Serializable
data class DeviceResponseDto(
    val id: String,
    @SerialName("owner_id") val ownerId: String,
    @SerialName("device_name") val deviceName: String,
    @SerialName("shopee_account_label") val shopeeAccountLabel: String,
    @SerialName("is_active") val isActive: Boolean,
    @SerialName("last_seen_at") val lastSeenAt: String? = null,
    @SerialName("created_at") val createdAt: String,
)

@Serializable
data class DeviceSettingsResponseDto(
    val id: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("window_start_time") val windowStartTime: String,
    @SerialName("window_end_time") val windowEndTime: String,
    @SerialName("daily_video_quota") val dailyVideoQuota: Int,
    @SerialName("min_cooldown_minutes") val minCooldownMinutes: Int,
    @SerialName("auto_retry_max") val autoRetryMax: Int,
    @SerialName("cleanup_after_post") val cleanupAfterPost: Boolean,
    @SerialName("default_ai_style") val defaultAiStyle: String,
    @SerialName("updated_at") val updatedAt: String,
)

@Serializable
data class DevicePairResponseDto(
    val device: DeviceResponseDto,
    @SerialName("device_token") val deviceToken: String,
    val settings: DeviceSettingsResponseDto,
)

@Serializable
data class DeviceListResponseDto(
    val items: List<DeviceResponseDto>,
)

@Serializable
data class CurrentDeviceResponseDto(
    val device: DeviceResponseDto,
    val settings: DeviceSettingsResponseDto,
)

@Serializable
data class DeviceSettingsUpdateRequestDto(
    @SerialName("window_start_time") val windowStartTime: String? = null,
    @SerialName("window_end_time") val windowEndTime: String? = null,
    @SerialName("daily_video_quota") val dailyVideoQuota: Int? = null,
    @SerialName("min_cooldown_minutes") val minCooldownMinutes: Int? = null,
    @SerialName("auto_retry_max") val autoRetryMax: Int? = null,
    @SerialName("cleanup_after_post") val cleanupAfterPost: Boolean? = null,
    @SerialName("default_ai_style") val defaultAiStyle: String? = null,
)

@Serializable
data class TikTokFetchRequestDto(
    @SerialName("tiktok_url") val tiktokUrl: String,
    @SerialName("target_device_id") val targetDeviceId: String? = null,
)

@Serializable
data class TikTokFetchResponseDto(
    @SerialName("task_id") val taskId: String,
    @SerialName("tiktok_video_id") val tiktokVideoId: String,
    val author: String,
    val title: String,
    @SerialName("duration_sec") val durationSec: Int,
    @SerialName("size_bytes") val sizeBytes: Long,
    val resolution: String,
    @SerialName("is_duplicate_warning") val isDuplicateWarning: Boolean,
    @SerialName("thumbnail_url") val thumbnailUrl: String,
    @SerialName("download_url") val downloadUrl: String,
    @SerialName("file_hash_sha256") val fileHashSha256: String,
    @SerialName("cache_expires_at") val cacheExpiresAt: String,
)

@Serializable
data class ShopeeResolveRequestDto(
    @SerialName("shopee_url") val shopeeUrl: String,
)

@Serializable
data class ResolvedProductDto(
    @SerialName("shopee_url") val shopeeUrl: String,
    @SerialName("resolved_url") val resolvedUrl: String,
    @SerialName("shop_id") val shopId: String,
    @SerialName("item_id") val itemId: String,
    @SerialName("product_name") val productName: String,
    val price: Long? = null,
    @SerialName("original_price") val originalPrice: Long? = null,
    @SerialName("commission_rate") val commissionRate: Double? = null,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
    @SerialName("resolution_source") val resolutionSource: String,
)

@Serializable
data class AiGenerateCaptionRequestDto(
    val keywords: String? = null,
    @SerialName("video_title") val videoTitle: String,
    @SerialName("product_names") val productNames: List<String>,
    val style: String? = null,
)

@Serializable
data class AiGenerateCaptionResponseDto(
    @SerialName("caption_text") val captionText: String,
    val hashtags: List<String>,
)

@Serializable
data class QueueProductInputDto(
    @SerialName("shopee_url") val shopeeUrl: String,
    @SerialName("resolved_url") val resolvedUrl: String? = null,
    @SerialName("shop_id") val shopId: String? = null,
    @SerialName("item_id") val itemId: String? = null,
    @SerialName("product_name") val productName: String,
    val price: Long? = 0L,
    @SerialName("original_price") val originalPrice: Long? = 0L,
    @SerialName("commission_rate") val commissionRate: Double? = 0.0,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
)

@Serializable
data class QueueProductResponseDto(
    val id: String,
    @SerialName("queue_item_id") val queueItemId: String,
    @SerialName("shopee_url") val shopeeUrl: String,
    @SerialName("resolved_url") val resolvedUrl: String? = null,
    @SerialName("shop_id") val shopId: String? = null,
    @SerialName("item_id") val itemId: String? = null,
    @SerialName("product_name") val productName: String,
    val price: Long? = 0L,
    @SerialName("original_price") val originalPrice: Long? = 0L,
    @SerialName("commission_rate") val commissionRate: Double? = 0.0,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
    @SerialName("sort_order") val sortOrder: Int,
    @SerialName("created_at") val createdAt: String,
)

@Serializable
data class SingleQueueCreateRequestDto(
    @SerialName("target_device_id") val targetDeviceId: String,
    @SerialName("tiktok_url") val tiktokUrl: String,
    @SerialName("tiktok_video_id") val tiktokVideoId: String? = null,
    @SerialName("tiktok_author") val tiktokAuthor: String? = null,
    @SerialName("video_title") val videoTitle: String,
    @SerialName("video_duration_sec") val videoDurationSec: Int = 0,
    @SerialName("video_size_bytes") val videoSizeBytes: Long = 0L,
    @SerialName("backend_task_id") val backendTaskId: String,
    @SerialName("file_hash_sha256") val fileHashSha256: String? = null,
    @SerialName("caption_text") val captionText: String = "",
    val hashtags: List<String> = emptyList(),
    @SerialName("is_immediate") val isImmediate: Boolean = false,
    @SerialName("scheduled_at") val scheduledAt: String? = null,
    val products: List<QueueProductInputDto>,
)

@Serializable
data class QueueItemResponseDto(
    val id: String,
    @SerialName("sequence_number") val sequenceNumber: Long,
    @SerialName("owner_id") val ownerId: String,
    @SerialName("target_device_id") val targetDeviceId: String,
    @SerialName("batch_id") val batchId: String? = null,
    @SerialName("tiktok_url") val tiktokUrl: String,
    @SerialName("tiktok_video_id") val tiktokVideoId: String? = null,
    @SerialName("tiktok_author") val tiktokAuthor: String? = null,
    @SerialName("video_title") val videoTitle: String,
    @SerialName("video_duration_sec") val videoDurationSec: Int,
    @SerialName("video_size_bytes") val videoSizeBytes: Long,
    @SerialName("thumbnail_task_id") val thumbnailTaskId: String? = null,
    @SerialName("thumbnail_url") val thumbnailUrl: String? = null,
    @SerialName("backend_task_id") val backendTaskId: String? = null,
    @SerialName("processed_download_url") val processedDownloadUrl: String? = null,
    @SerialName("local_file_path") val localFilePath: String? = null,
    @SerialName("file_hash_sha256") val fileHashSha256: String? = null,
    @SerialName("caption_text") val captionText: String,
    val hashtags: List<String>,
    @SerialName("is_immediate") val isImmediate: Boolean,
    @SerialName("scheduled_at") val scheduledAt: String,
    @SerialName("posted_at") val postedAt: String? = null,
    @SerialName("claim_expires_at") val claimExpiresAt: String? = null,
    @SerialName("cache_expires_at") val cacheExpiresAt: String? = null,
    val status: String,
    @SerialName("retry_count") val retryCount: Int,
    val version: Int,
    @SerialName("error_message") val errorMessage: String? = null,
    val products: List<QueueProductResponseDto> = emptyList(),
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

@Serializable
data class QueueTabCountsDto(
    val scheduled: Int,
    val processing: Int,
    val completed: Int,
    val failed: Int,
)

@Serializable
data class QueueListResponseDto(
    val items: List<QueueItemResponseDto>,
    val total: Int,
    @SerialName("counts_by_tab") val countsByTab: QueueTabCountsDto,
    @SerialName("server_time") val serverTime: String,
)

@Serializable
data class QueueItemUpdateRequestDto(
    @SerialName("expected_version") val expectedVersion: Int,
    @SerialName("target_device_id") val targetDeviceId: String? = null,
    @SerialName("tiktok_url") val tiktokUrl: String? = null,
    @SerialName("backend_task_id") val backendTaskId: String? = null,
    @SerialName("file_hash_sha256") val fileHashSha256: String? = null,
    @SerialName("video_title") val videoTitle: String? = null,
    @SerialName("caption_text") val captionText: String? = null,
    val hashtags: List<String>? = null,
    @SerialName("scheduled_at") val scheduledAt: String? = null,
    val products: List<QueueProductInputDto>? = null,
)

@Serializable
data class QueueRescheduleRequestDto(
    @SerialName("expected_version") val expectedVersion: Int? = null,
    @SerialName("scheduled_at") val scheduledAt: String? = null,
)

@Serializable
data class QueueClaimRequestDto(
    @SerialName("lease_seconds") val leaseSeconds: Int = 300,
)

@Serializable
data class QueueStatusUpdateRequestDto(
    val status: String,
    @SerialName("expected_version") val expectedVersion: Int,
    @SerialName("local_file_path") val localFilePath: String? = null,
    @SerialName("posted_at") val postedAt: String? = null,
    @SerialName("scheduled_at") val scheduledAt: String? = null,
    @SerialName("retry_count") val retryCount: Int? = null,
    @SerialName("error_message") val errorMessage: String? = null,
)

@Serializable
data class ProductivityTodayResponseDto(
    @SerialName("target_device_id") val targetDeviceId: String,
    @SerialName("date_wib") val dateWib: String,
    @SerialName("posted_today") val postedToday: Int,
    @SerialName("pending_queue") val pendingQueue: Int,
    @SerialName("failed_count") val failedCount: Int,
    @SerialName("success_rate_percent") val successRatePercent: Double,
    @SerialName("affiliate_carts_tagged_today") val affiliateCartsTaggedToday: Int,
)

@Serializable
data class OfflineMutationDto(
    @SerialName("client_mutation_id") val clientMutationId: String,
    @SerialName("mutation_type") val mutationType: String,
    @SerialName("queue_item_id") val queueItemId: String? = null,
    @SerialName("expected_version") val expectedVersion: Int? = null,
    val payload: JsonObject,
    @SerialName("occurred_at") val occurredAt: String,
)

@Serializable
data class OfflineSyncBatchRequestDto(
    val mutations: List<OfflineMutationDto>,
)

@Serializable
data class OfflineMutationResultDto(
    @SerialName("client_mutation_id") val clientMutationId: String,
    val outcome: String,
    @SerialName("new_version") val newVersion: Int? = null,
    @SerialName("server_error_code") val serverErrorCode: String? = null,
    val message: String? = null,
)

@Serializable
data class OfflineSyncBatchResponseDto(
    val results: List<OfflineMutationResultDto>,
    @SerialName("server_time") val serverTime: String,
)

@Serializable
data class BatchCreateRequestDto(
    @SerialName("target_device_id") val targetDeviceId: String,
    @SerialName("raw_lines") val rawLines: List<String>,
    @SerialName("daily_quota") val dailyQuota: Int,
    @SerialName("window_start") val windowStart: String,
    @SerialName("window_end") val windowEnd: String,
    @SerialName("min_cooldown_minutes") val minCooldownMinutes: Int = 45,
    @SerialName("global_keywords") val globalKeywords: String? = null,
)

@Serializable
data class BatchJobResponseDto(
    val id: String,
    @SerialName("target_device_id") val targetDeviceId: String,
    @SerialName("total_items") val totalItems: Int,
    @SerialName("processed_items") val processedItems: Int,
    @SerialName("succeeded_items") val succeededItems: Int,
    @SerialName("failed_items") val failedItems: Int,
    val status: String,
    @SerialName("daily_quota") val dailyQuota: Int,
    @SerialName("window_start") val windowStart: String,
    @SerialName("window_end") val windowEnd: String,
    @SerialName("min_cooldown_minutes") val minCooldownMinutes: Int,
    @SerialName("global_keywords") val globalKeywords: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

@Serializable
data class BatchJobItemResponseDto(
    val id: String,
    @SerialName("batch_id") val batchId: String,
    @SerialName("line_number") val lineNumber: Int,
    @SerialName("raw_line") val rawLine: String,
    val status: String,
    @SerialName("queue_item_id") val queueItemId: String? = null,
    @SerialName("error_message") val errorMessage: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

@Serializable
data class BatchJobDetailResponseDto(
    val id: String,
    @SerialName("target_device_id") val targetDeviceId: String,
    @SerialName("total_items") val totalItems: Int,
    @SerialName("processed_items") val processedItems: Int,
    @SerialName("succeeded_items") val succeededItems: Int,
    @SerialName("failed_items") val failedItems: Int,
    val status: String,
    @SerialName("daily_quota") val dailyQuota: Int,
    @SerialName("window_start") val windowStart: String,
    @SerialName("window_end") val windowEnd: String,
    @SerialName("min_cooldown_minutes") val minCooldownMinutes: Int,
    @SerialName("global_keywords") val globalKeywords: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
    val items: List<BatchJobItemResponseDto> = emptyList(),
)

@Serializable
data class AutomationLogCreateRequestDto(
    @SerialName("client_event_id") val clientEventId: String,
    @SerialName("queue_item_id") val queueItemId: String? = null,
    @SerialName("step_name") val stepName: String,
    val status: String,
    val message: String,
    @SerialName("debug_node_dump") val debugNodeDump: String? = null,
)

@Serializable
data class AutomationLogResponseDto(
    val id: String,
    @SerialName("client_event_id") val clientEventId: String? = null,
    @SerialName("device_id") val deviceId: String? = null,
    @SerialName("queue_item_id") val queueItemId: String? = null,
    @SerialName("step_name") val stepName: String,
    val status: String,
    val message: String,
    @SerialName("debug_node_dump") val debugNodeDump: String? = null,
    @SerialName("is_read") val isRead: Boolean,
    @SerialName("acknowledged_at") val acknowledgedAt: String? = null,
    @SerialName("created_at") val createdAt: String,
)

@Serializable
data class AutomationLogListResponseDto(
    val items: List<AutomationLogResponseDto>,
    @SerialName("unread_error_count") val unreadErrorCount: Int,
)

@Serializable
data class LogAckReadRequestDto(
    @SerialName("log_ids") val logIds: List<String>? = null,
)

@Serializable
data class LogAckReadResponseDto(
    @SerialName("acknowledged_count") val acknowledgedCount: Int,
)

data class SseEventFrame(
    val id: String?,
    val event: String,
    val data: String,
)
