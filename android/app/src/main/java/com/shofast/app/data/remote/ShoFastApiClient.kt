package com.shofast.app.data.remote

import com.shofast.app.data.remote.dto.AiGenerateCaptionRequestDto
import com.shofast.app.data.remote.dto.AiGenerateCaptionResponseDto
import com.shofast.app.data.remote.dto.AutomationLogCreateRequestDto
import com.shofast.app.data.remote.dto.AutomationLogListResponseDto
import com.shofast.app.data.remote.dto.AutomationLogResponseDto
import com.shofast.app.data.remote.dto.BatchCreateRequestDto
import com.shofast.app.data.remote.dto.BatchJobDetailResponseDto
import com.shofast.app.data.remote.dto.BatchJobResponseDto
import com.shofast.app.data.remote.dto.CurrentDeviceResponseDto
import com.shofast.app.data.remote.dto.DeviceListResponseDto
import com.shofast.app.data.remote.dto.DeviceSettingsResponseDto
import com.shofast.app.data.remote.dto.DeviceSettingsUpdateRequestDto
import com.shofast.app.data.remote.dto.HealthLivenessResponseDto
import com.shofast.app.data.remote.dto.HealthReadinessResponseDto
import com.shofast.app.data.remote.dto.LogAckReadRequestDto
import com.shofast.app.data.remote.dto.LogAckReadResponseDto
import com.shofast.app.data.remote.dto.OfflineSyncBatchRequestDto
import com.shofast.app.data.remote.dto.OfflineSyncBatchResponseDto
import com.shofast.app.data.remote.dto.ProductivityTodayResponseDto
import com.shofast.app.data.remote.dto.QueueClaimRequestDto
import com.shofast.app.data.remote.dto.QueueItemResponseDto
import com.shofast.app.data.remote.dto.QueueItemUpdateRequestDto
import com.shofast.app.data.remote.dto.QueueListResponseDto
import com.shofast.app.data.remote.dto.QueueRescheduleRequestDto
import com.shofast.app.data.remote.dto.QueueStatusUpdateRequestDto
import com.shofast.app.data.remote.dto.ResolvedProductDto
import com.shofast.app.data.remote.dto.ShopeeResolveRequestDto
import com.shofast.app.data.remote.dto.SingleQueueCreateRequestDto
import com.shofast.app.data.remote.dto.SseEventFrame
import com.shofast.app.data.remote.dto.TikTokFetchRequestDto
import com.shofast.app.data.remote.dto.TikTokFetchResponseDto
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidationResult
import com.shofast.app.data.security.ServerUrlValidator
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min

class ShoFastApiException(
    val statusCode: Int,
    override val message: String,
) : Exception(LogRedactor.redact(message))

class UnconfiguredServerException(message: String) : IllegalStateException(message)

/**
 * Single FastAPI REST + SSE client for ShoFast Android.
 *
 * Security guarantees (S5):
 * - Validates Base URL via ServerUrlValidator before every outbound request.
 * - Sends Device Token exclusively via `Authorization: Bearer <token>` header (never query param).
 * - Redacts tokens/signatures from any thrown error messages.
 */
@Singleton
class ShoFastApiClient @Inject constructor(
    private val httpClient: HttpClient,
    private val securePrefs: SecurePrefsManager,
    private val urlValidator: ServerUrlValidator,
) {

    suspend fun checkHealth(
        baseUrlOverride: String? = null,
        strictHttpsOnly: Boolean? = null,
    ): HealthLivenessResponseDto {
        val base = resolveBaseUrl(baseUrlOverride, strictHttpsOnly)
        val response = httpClient.get("$base/health")
        return decodeOrThrow(response)
    }

    suspend fun checkReadiness(
        baseUrlOverride: String? = null,
        strictHttpsOnly: Boolean? = null,
    ): HealthReadinessResponseDto {
        val base = resolveBaseUrl(baseUrlOverride, strictHttpsOnly)
        val response = httpClient.get("$base/health/ready")
        return decodeOrThrow(response)
    }

    suspend fun getCurrentDevice(
        baseUrlOverride: String? = null,
        tokenOverride: String? = null,
        strictHttpsOnly: Boolean? = null,
    ): CurrentDeviceResponseDto {
        val base = resolveBaseUrl(baseUrlOverride, strictHttpsOnly)
        val response = httpClient.get("$base/api/v1/devices/me") {
            applyBearerAuth(tokenOverride)
        }
        return decodeOrThrow(response)
    }

    suspend fun listDevices(): DeviceListResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.get("$base/api/v1/devices") {
            applyBearerAuth()
        }
        return decodeOrThrow(response)
    }

    suspend fun getSettings(deviceId: String? = null): DeviceSettingsResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.get("$base/api/v1/settings") {
            applyBearerAuth()
            if (!deviceId.isNullOrBlank()) parameter("device_id", deviceId)
        }
        return decodeOrThrow(response)
    }

    suspend fun updateSettings(
        request: DeviceSettingsUpdateRequestDto,
        deviceId: String? = null,
    ): DeviceSettingsResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.put("$base/api/v1/settings") {
            applyBearerAuth()
            if (!deviceId.isNullOrBlank()) parameter("device_id", deviceId)
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return decodeOrThrow(response)
    }

    suspend fun fetchTikTok(request: TikTokFetchRequestDto): TikTokFetchResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.post("$base/api/v1/tiktok/fetch") {
            applyBearerAuth()
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return decodeOrThrow(response)
    }

    suspend fun deleteVideoCache(taskId: String) {
        val base = resolveBaseUrl()
        val response = httpClient.delete("$base/api/v1/videos/cache/$taskId") {
            applyBearerAuth()
        }
        if (!response.status.isSuccess()) {
            throw buildApiException(response)
        }
    }

    suspend fun resolveShopeeProduct(request: ShopeeResolveRequestDto): ResolvedProductDto {
        val base = resolveBaseUrl()
        val response = httpClient.post("$base/api/v1/shopee/resolve-product") {
            applyBearerAuth()
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return decodeOrThrow(response)
    }

    suspend fun generateAiCaption(request: AiGenerateCaptionRequestDto): AiGenerateCaptionResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.post("$base/api/v1/ai/generate-caption") {
            applyBearerAuth()
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return decodeOrThrow(response)
    }

    suspend fun createSingleQueueItem(request: SingleQueueCreateRequestDto): QueueItemResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.post("$base/api/v1/queue/single") {
            applyBearerAuth()
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return decodeOrThrow(response)
    }

    suspend fun listQueueItems(
        deviceId: String? = null,
        status: String? = null,
        updatedSince: String? = null,
        limit: Int = 50,
        offset: Int = 0,
    ): QueueListResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.get("$base/api/v1/queue") {
            applyBearerAuth()
            if (!deviceId.isNullOrBlank()) parameter("device_id", deviceId)
            if (!status.isNullOrBlank()) parameter("status", status)
            if (!updatedSince.isNullOrBlank()) parameter("updated_since", updatedSince)
            parameter("limit", limit)
            parameter("offset", offset)
        }
        return decodeOrThrow(response)
    }

    suspend fun getQueueItem(queueId: String): QueueItemResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.get("$base/api/v1/queue/$queueId") {
            applyBearerAuth()
        }
        return decodeOrThrow(response)
    }

    suspend fun updateQueueItem(
        queueId: String,
        request: QueueItemUpdateRequestDto,
    ): QueueItemResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.patch("$base/api/v1/queue/$queueId") {
            applyBearerAuth()
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return decodeOrThrow(response)
    }

    suspend fun rescheduleQueueItem(
        queueId: String,
        request: QueueRescheduleRequestDto = QueueRescheduleRequestDto(),
    ): QueueItemResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.post("$base/api/v1/queue/$queueId/reschedule") {
            applyBearerAuth()
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return decodeOrThrow(response)
    }

    suspend fun retryQueueItem(queueId: String): QueueItemResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.post("$base/api/v1/queue/$queueId/retry") {
            applyBearerAuth()
        }
        return decodeOrThrow(response)
    }

    suspend fun deleteQueueItem(queueId: String) {
        val base = resolveBaseUrl()
        val response = httpClient.delete("$base/api/v1/queue/$queueId") {
            applyBearerAuth()
        }
        if (!response.status.isSuccess()) {
            throw buildApiException(response)
        }
    }

    suspend fun claimNextQueueItem(
        request: QueueClaimRequestDto = QueueClaimRequestDto(),
    ): QueueItemResponseDto? {
        val base = resolveBaseUrl()
        val response = httpClient.post("$base/api/v1/queue/claim-next") {
            applyBearerAuth()
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        if (response.status == HttpStatusCode.NoContent) return null
        return decodeOrThrow(response)
    }

    suspend fun updateQueueItemStatus(
        queueId: String,
        request: QueueStatusUpdateRequestDto,
    ): QueueItemResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.patch("$base/api/v1/queue/$queueId/status") {
            applyBearerAuth()
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return decodeOrThrow(response)
    }

    suspend fun createBatchJob(request: BatchCreateRequestDto): BatchJobResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.post("$base/api/v1/queue/batch") {
            applyBearerAuth()
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return decodeOrThrow(response)
    }

    suspend fun getBatchJob(batchId: String): BatchJobDetailResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.get("$base/api/v1/queue/batch/$batchId") {
            applyBearerAuth()
        }
        return decodeOrThrow(response)
    }

    suspend fun retryFailedBatchLines(batchId: String): BatchJobResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.post("$base/api/v1/queue/batch/$batchId/retry-failed") {
            applyBearerAuth()
        }
        return decodeOrThrow(response)
    }

    suspend fun syncOfflineBatch(
        request: OfflineSyncBatchRequestDto,
    ): OfflineSyncBatchResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.post("$base/api/v1/sync/offline-batch") {
            applyBearerAuth()
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return decodeOrThrow(response)
    }

    suspend fun getTodayAnalytics(deviceId: String? = null): ProductivityTodayResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.get("$base/api/v1/analytics/today") {
            applyBearerAuth()
            if (!deviceId.isNullOrBlank()) parameter("device_id", deviceId)
        }
        return decodeOrThrow(response)
    }

    suspend fun listLogs(
        deviceId: String? = null,
        queueItemId: String? = null,
        unreadOnly: Boolean = false,
        limit: Int = 30,
    ): AutomationLogListResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.get("$base/api/v1/logs") {
            applyBearerAuth()
            if (!deviceId.isNullOrBlank()) parameter("device_id", deviceId)
            if (!queueItemId.isNullOrBlank()) parameter("queue_item_id", queueItemId)
            parameter("unread_only", unreadOnly)
            parameter("limit", limit)
        }
        return decodeOrThrow(response)
    }

    suspend fun createLog(request: AutomationLogCreateRequestDto): AutomationLogResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.post("$base/api/v1/logs") {
            applyBearerAuth()
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return decodeOrThrow(response)
    }

    suspend fun acknowledgeLogsRead(
        request: LogAckReadRequestDto = LogAckReadRequestDto(),
    ): LogAckReadResponseDto {
        val base = resolveBaseUrl()
        val response = httpClient.post("$base/api/v1/logs/ack-read") {
            applyBearerAuth()
            contentType(ContentType.Application.Json)
            setBody(request)
        }
        return decodeOrThrow(response)
    }

    /**
     * Subscribes to FastAPI `/api/v1/events/stream` SSE using Authorization header ONLY
     * and `Last-Event-ID` replay, with bounded exponential backoff reconnect.
     */
    fun streamEvents(
        reconnect: Boolean = true,
        initialBackoffMs: Long = 3_000L,
        maxBackoffMs: Long = 30_000L,
    ): Flow<SseEventFrame> = flow {
        var baseBackoffMs = initialBackoffMs
        var backoffMs = initialBackoffMs
        var lastEventId = securePrefs.getLastSseEventId()

        while (currentCoroutineContext().isActive) {
            try {
                val base = resolveBaseUrl()
                val token = requireBearerToken()
                httpClient.prepareGet("$base/api/v1/events/stream") {
                    timeout {
                        requestTimeoutMillis = HttpTimeout.INFINITE_TIMEOUT_MS
                        socketTimeoutMillis = 90_000L
                    }
                    header(HttpHeaders.Authorization, "Bearer $token")
                    header(HttpHeaders.Accept, "text/event-stream")
                    header(HttpHeaders.CacheControl, "no-cache")
                    if (!lastEventId.isNullOrBlank()) {
                        header("Last-Event-ID", lastEventId)
                    }
                }.execute { response ->
                    if (!response.status.isSuccess()) {
                        throw buildApiException(response)
                    }
                    backoffMs = baseBackoffMs
                    val channel = response.bodyAsChannel()
                    var currentId: String? = null
                    var currentEvent = "message"
                    val dataBuilder = StringBuilder()

                    while (!channel.isClosedForRead && currentCoroutineContext().isActive) {
                        val line = channel.readUTF8Line() ?: break
                        when {
                            line.isEmpty() -> {
                                if (dataBuilder.isNotEmpty()) {
                                    val frame = SseEventFrame(
                                        id = currentId,
                                        event = currentEvent,
                                        data = dataBuilder.toString(),
                                    )
                                    if (!currentId.isNullOrBlank()) {
                                        lastEventId = currentId
                                        securePrefs.setLastSseEventId(currentId)
                                    }
                                    emit(frame)
                                    dataBuilder.clear()
                                }
                                currentId = null
                                currentEvent = "message"
                            }

                            line.startsWith(":") -> {
                                // Keepalive comment frame (e.g., ": keepalive")
                            }

                            line.startsWith("id:") -> {
                                currentId = line.removePrefix("id:").trim()
                            }

                            line.startsWith("event:") -> {
                                currentEvent = line.removePrefix("event:").trim()
                            }

                            line.startsWith("data:") -> {
                                val chunk = line.removePrefix("data:").removePrefix(" ")
                                if (dataBuilder.isNotEmpty()) dataBuilder.append('\n')
                                dataBuilder.append(chunk)
                            }

                            line.startsWith("retry:") -> {
                                line.removePrefix("retry:").trim().toLongOrNull()?.let { ms ->
                                    if (ms in 1_000L..maxBackoffMs) {
                                        baseBackoffMs = ms
                                        backoffMs = ms
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: UnconfiguredServerException) {
                throw ex
            } catch (ex: IllegalArgumentException) {
                throw ex
            } catch (ex: ShoFastApiException) {
                if (!reconnect || ex.statusCode == 401 || ex.statusCode == 403) {
                    throw ex
                }
            } catch (ex: Exception) {
                if (!reconnect) throw ex
            }

            if (!reconnect) break
            delay(backoffMs)
            backoffMs = min(backoffMs * 2, maxBackoffMs)
        }
    }

    private fun resolveBaseUrl(
        overrideUrl: String? = null,
        strictHttpsOnly: Boolean? = null,
    ): String {
        val raw = overrideUrl ?: securePrefs.getServerBaseUrl()
            ?: throw UnconfiguredServerException("Server belum dikonfigurasi. Lakukan pairing terlebih dahulu.")
        val strict = strictHttpsOnly ?: securePrefs.isStrictHttpsOnly()
        return when (val result = urlValidator.validate(raw, strictHttpsOnly = strict)) {
            is ServerUrlValidationResult.Valid -> result.normalizedBaseUrl
            is ServerUrlValidationResult.Invalid -> throw IllegalArgumentException(result.reason)
        }
    }

    private fun requireBearerToken(tokenOverride: String? = null): String {
        val token = tokenOverride?.trim() ?: securePrefs.getDeviceToken()
            ?: throw UnconfiguredServerException("Device token belum tersimpan.")
        require(token.isNotEmpty()) { "Device token tidak boleh kosong." }
        return token
    }

    private fun HttpRequestBuilder.applyBearerAuth(tokenOverride: String? = null) {
        header(HttpHeaders.Authorization, "Bearer ${requireBearerToken(tokenOverride)}")
    }

    private suspend inline fun <reified T> decodeOrThrow(response: HttpResponse): T {
        if (!response.status.isSuccess()) {
            throw buildApiException(response)
        }
        return response.body()
    }

    private suspend fun buildApiException(response: HttpResponse): ShoFastApiException {
        val bodySnippet = try {
            response.bodyAsText().take(400)
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: Exception) {
            ""
        }
        val msg = if (bodySnippet.isNotBlank()) {
            "HTTP ${response.status.value}: $bodySnippet"
        } else {
            "HTTP ${response.status.value}: ${response.status.description}"
        }
        return ShoFastApiException(response.status.value, LogRedactor.redact(msg))
    }
}
