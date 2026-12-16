package com.shofast.app.ui.batch

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.shofast.app.data.local.DeviceDirectoryCache
import com.shofast.app.data.local.ShoFastDatabase
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.content.TextContent
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BatchViewModelTest {

    private class MapBackend : EncryptedKeyValueBackend {
        val data = mutableMapOf<String, String>()
        override fun getRaw(key: String): String? = data[key]
        override fun putRaw(key: String, value: String) {
            data[key] = value
        }

        override fun removeRaw(key: String) {
            data.remove(key)
        }

        override fun clearAll() {
            data.clear()
        }
    }

    private lateinit var db: ShoFastDatabase
    private lateinit var prefs: SecurePrefsManager
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val deviceA53 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        prefs = SecurePrefsManager(aead, MapBackend(), ServerUrlValidator())
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = "shofast_batch_vm_test_token_0123456789abcdef",
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, ShoFastDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun enforces45MinuteCooldownWindowFeasibilityAndResolvesLine1Preview() = runBlocking {
        var resolvedUrlSent: String? = null
        val vm = buildViewModel { request ->
            when (request.url.encodedPath) {
                "/api/v1/devices" -> respond(
                    content = """{"items":[]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/shopee/resolve-product" -> {
                    val body = (request.body as TextContent).text
                    resolvedUrlSent = json.parseToJsonElement(body).jsonObject["shopee_url"]!!.jsonPrimitive.content
                    respond(
                        content = """
                            {
                              "shopee_url": "https://s.shopee.co.id/sampleProd1",
                              "resolved_url": "https://shopee.co.id/Serum-Acne-i.10.20",
                              "shop_id": "10",
                              "item_id": "20",
                              "product_name": "Serum Acne Glowing 20ml",
                              "resolution_source": "opengraph"
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                "/api/v1/ai/generate-caption" -> respond(
                    content = """
                        {
                          "caption_text": "Wajib coba Serum Acne ini! Cek keranjang oranye sekarang!",
                          "hashtags": ["#RacunShopee", "#ShopeeVideo", "#SkincareViral"]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }

        vm.fillSampleLinks()
        assertEquals(3, vm.uiState.value.parseReport.validLines.size)

        // Narrow window 09:00-10:00 with 5 videos/day & 45m cooldown must be rejected
        vm.onSelectQuotaPreset(BatchQuotaPreset.HIGH_5)
        vm.onWindowStartSelected(9, 0)
        vm.onWindowEndSelected(10, 0)
        assertNotNull(vm.uiState.value.scheduleValidationError)
        assertFalse(vm.uiState.value.canSubmitBatch)

        // Restore valid window 09:00-17:00
        vm.onWindowEndSelected(17, 0)
        assertNull(vm.uiState.value.scheduleValidationError)
        assertTrue(vm.uiState.value.canSubmitBatch)

        // Per /grill-me decision: Card 3 preview resolves line 1's first Shopee URL then calls AI caption
        vm.onGlobalKeywordsChanged("Diskon Kilat")
        vm.generatePreviewCaption()

        val afterPreview = withTimeout(5_000L) {
            vm.uiState.first { !it.isGeneratingPreview && it.previewCaptionText.isNotBlank() }
        }
        assertEquals("https://s.shopee.co.id/sampleProd1", resolvedUrlSent)
        assertEquals("Serum Acne Glowing 20ml", afterPreview.previewProductName)
        assertEquals(3, afterPreview.previewHashtags.size)
    }

    @Test
    fun submit202AcceptedMonitorsProgressAndRetriesFailedLines() = runBlocking {
        var retried = false
        var sentMinCooldown: Int? = null
        val batchId = "batch-uuid-1"

        val vm = buildViewModel { request ->
            when (request.url.encodedPath) {
                "/api/v1/devices" -> respond(
                    content = """{"items":[]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/queue/batch" -> {
                    val body = (request.body as TextContent).text
                    sentMinCooldown = json.parseToJsonElement(body).jsonObject["min_cooldown_minutes"]!!.jsonPrimitive.int
                    respond(
                        content = """
                            {
                              "id": "$batchId",
                              "target_device_id": "$deviceA53",
                              "total_items": 2,
                              "processed_items": 0,
                              "succeeded_items": 0,
                              "failed_items": 0,
                              "status": "pending",
                              "daily_quota": 3,
                              "window_start": "09:00:00",
                              "window_end": "17:00:00",
                              "min_cooldown_minutes": 45,
                              "created_at": "2026-12-05T08:00:00Z",
                              "updated_at": "2026-12-05T08:00:00Z"
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.Accepted,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                "/api/v1/queue/batch/$batchId" -> {
                    if (!retried) {
                        respond(
                            content = """
                                {
                                  "id": "$batchId",
                                  "target_device_id": "$deviceA53",
                                  "total_items": 2,
                                  "processed_items": 2,
                                  "succeeded_items": 1,
                                  "failed_items": 1,
                                  "status": "partial_failed",
                                  "daily_quota": 3,
                                  "window_start": "09:00:00",
                                  "window_end": "17:00:00",
                                  "min_cooldown_minutes": 45,
                                  "created_at": "2026-12-05T08:00:00Z",
                                  "updated_at": "2026-12-05T08:01:00Z",
                                  "items": [
                                    {"id":"bi-1","batch_id":"$batchId","line_number":1,"raw_line":"l1","status":"succeeded","queue_item_id":"q-1","created_at":"2026-12-05T08:00:00Z","updated_at":"2026-12-05T08:01:00Z"},
                                    {"id":"bi-2","batch_id":"$batchId","line_number":2,"raw_line":"l2","status":"failed","error_message":"Video private","created_at":"2026-12-05T08:00:00Z","updated_at":"2026-12-05T08:01:00Z"}
                                  ]
                                }
                            """.trimIndent(),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    } else {
                        respond(
                            content = """
                                {
                                  "id": "$batchId",
                                  "target_device_id": "$deviceA53",
                                  "total_items": 2,
                                  "processed_items": 2,
                                  "succeeded_items": 2,
                                  "failed_items": 0,
                                  "status": "completed",
                                  "daily_quota": 3,
                                  "window_start": "09:00:00",
                                  "window_end": "17:00:00",
                                  "min_cooldown_minutes": 45,
                                  "created_at": "2026-12-05T08:00:00Z",
                                  "updated_at": "2026-12-05T08:02:00Z",
                                  "items": [
                                    {"id":"bi-1","batch_id":"$batchId","line_number":1,"raw_line":"l1","status":"succeeded","queue_item_id":"q-1","created_at":"2026-12-05T08:00:00Z","updated_at":"2026-12-05T08:01:00Z"},
                                    {"id":"bi-2","batch_id":"$batchId","line_number":2,"raw_line":"l2","status":"succeeded","queue_item_id":"q-2","created_at":"2026-12-05T08:00:00Z","updated_at":"2026-12-05T08:02:00Z"}
                                  ]
                                }
                            """.trimIndent(),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }

                "/api/v1/queue/batch/$batchId/retry-failed" -> {
                    retried = true
                    respond(
                        content = """
                            {
                              "id": "$batchId",
                              "target_device_id": "$deviceA53",
                              "total_items": 2,
                              "processed_items": 1,
                              "succeeded_items": 1,
                              "failed_items": 0,
                              "status": "processing",
                              "daily_quota": 3,
                              "window_start": "09:00:00",
                              "window_end": "17:00:00",
                              "min_cooldown_minutes": 45,
                              "created_at": "2026-12-05T08:00:00Z",
                              "updated_at": "2026-12-05T08:01:30Z"
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.Accepted,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                "/api/v1/events/stream" -> respond(
                    content = "",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
                )

                "/api/v1/queue" -> respond(
                    content = """{"items":[],"total":0,"counts_by_tab":{"scheduled":0,"processing":0,"completed":0,"failed":0},"server_time":"2026-12-05T08:02:00Z"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }
        vm.pollIntervalMs = 20L

        vm.onBulkInputChanged(
            "https://vt.tiktok.com/b1/ | https://s.shopee.co.id/p1\n" +
                "https://vt.tiktok.com/b2/ | https://s.shopee.co.id/p2",
        )
        vm.submitBatchJob()

        val partial = withTimeout(5_000L) {
            vm.uiState.first { it.activeBatchJob?.status == "partial_failed" }
        }
        assertEquals(45, sentMinCooldown)
        assertEquals(1, partial.activeBatchJob!!.succeededItems)
        assertEquals(1, partial.activeBatchJob!!.failedItems)

        vm.retryFailedLines()
        val completed = withTimeout(5_000L) {
            vm.uiState.first { it.activeBatchJob?.status == "completed" }
        }
        assertEquals(2, completed.activeBatchJob!!.succeededItems)
        assertEquals(0, completed.activeBatchJob!!.failedItems)
    }

    @Test
    fun sseTerminalBatchProgressCompletesImmediatelyAndRefreshesQueueOnce() = runBlocking {
        val batchId = "batch-sse-fast-1"
        var detailCalls = 0
        var queueRefreshCalls = 0

        val vm = buildViewModel { request ->
            when (request.url.encodedPath) {
                "/api/v1/devices" -> respond(
                    content = """{"items":[]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/queue/batch" -> respond(
                    content = """
                        {
                          "id": "$batchId",
                          "target_device_id": "$deviceA53",
                          "total_items": 1,
                          "processed_items": 0,
                          "succeeded_items": 0,
                          "failed_items": 0,
                          "status": "pending",
                          "daily_quota": 3,
                          "window_start": "09:00:00",
                          "window_end": "17:00:00",
                          "min_cooldown_minutes": 45,
                          "created_at": "2026-12-05T08:00:00Z",
                          "updated_at": "2026-12-05T08:00:00Z"
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.Accepted,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/events/stream" -> respond(
                    content = "id: evt-1\nevent: batch.progress\ndata: {\"batch_id\":\"$batchId\",\"status\":\"completed\"}\n\n",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
                )

                "/api/v1/queue/batch/$batchId" -> {
                    detailCalls++
                    val done = detailCalls >= 2
                    respond(
                        content = """
                            {
                              "id": "$batchId",
                              "target_device_id": "$deviceA53",
                              "total_items": 1,
                              "processed_items": ${if (done) 1 else 0},
                              "succeeded_items": ${if (done) 1 else 0},
                              "failed_items": 0,
                              "status": "${if (done) "completed" else "processing"}",
                              "daily_quota": 3,
                              "window_start": "09:00:00",
                              "window_end": "17:00:00",
                              "min_cooldown_minutes": 45,
                              "created_at": "2026-12-05T08:00:00Z",
                              "updated_at": "2026-12-05T08:01:00Z",
                              "items": []
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                "/api/v1/queue" -> {
                    queueRefreshCalls++
                    respond(
                        content = """{"items":[],"total":0,"counts_by_tab":{"scheduled":0,"processing":0,"completed":0,"failed":0},"server_time":"2026-12-05T08:02:00Z"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }
        // Long poll interval proves SSE frame drove immediate terminal completion without waiting 60s
        vm.pollIntervalMs = 60_000L
        vm.sseReconnectEnabled = false

        vm.onBulkInputChanged("https://vt.tiktok.com/sse1/ | https://s.shopee.co.id/p1")
        vm.submitBatchJob()

        val completed = withTimeout(5_000L) {
            vm.uiState.first { it.activeBatchJob?.status == "completed" }
        }
        assertEquals(1, completed.activeBatchJob!!.succeededItems)
        assertEquals(1, queueRefreshCalls)
    }

    private fun buildViewModel(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): BatchViewModel {
        val client = HttpClient(MockEngine(handler)) {
            install(ContentNegotiation) { json(json) }
            install(HttpTimeout)
        }
        val api = ShoFastApiClient(client, prefs, ServerUrlValidator())
        val repo = ShoFastRepository(
            apiClient = api,
            queueDao = db.queueDao(),
            deviceSettingsDao = db.deviceSettingsDao(),
            logDao = db.logDao(),
            pendingSyncDao = db.pendingSyncDao(),
            securePrefs = prefs,
            localRescheduler = LocalRandomRescheduler(),
            json = json,
            deviceDirectoryCache = DeviceDirectoryCache.inMemory(json),
        )
        return BatchViewModel(
            apiClient = api,
            repository = repo,
            securePrefs = prefs,
            localRescheduler = LocalRandomRescheduler(),
        )
    }
}
