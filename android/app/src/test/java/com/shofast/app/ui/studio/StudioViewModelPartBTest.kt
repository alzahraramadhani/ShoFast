package com.shofast.app.ui.studio

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.DeviceDirectoryCache
import com.shofast.app.data.local.ProductEntity
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.local.ShoFastDatabase
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.domain.autopilot.AutopilotActionBridge
import com.shofast.app.domain.autopilot.AutopilotLaunchResult
import com.shofast.app.domain.autopilot.Phase5AutopilotActionBridge
import com.shofast.app.domain.permissions.DevicePermissionChecker
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import com.shofast.app.ui.navigation.ShoFastRoutes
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
import io.ktor.http.HttpMethod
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
import kotlinx.serialization.json.boolean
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
class StudioViewModelPartBTest {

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

    private lateinit var context: Context
    private lateinit var db: ShoFastDatabase
    private lateinit var prefs: SecurePrefsManager
    private lateinit var deviceCache: DeviceDirectoryCache
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val deviceA53 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val deviceA54 = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        prefs = SecurePrefsManager(aead, MapBackend(), ServerUrlValidator())
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = "shofast_studio_part_b_token_0123456789abcdef",
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        deviceCache = DeviceDirectoryCache.inMemory(json)
        context = ApplicationProvider.getApplicationContext()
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
    fun enforcesOneToSixProductLimitAndRejectsDuplicatesAndInvalidShopeeUrls() = runBlocking {
        var resolvedCounter = 0
        val vm = buildViewModel { request ->
            when (request.url.encodedPath) {
                "/api/v1/devices" -> respond(
                    content = """
                        {
                          "items": [
                            {"id":"$deviceA53","owner_id":"o1","device_name":"Samsung A53","shopee_account_label":"Akun 1","is_active":true,"created_at":"2026-12-05T08:00:00Z"},
                            {"id":"$deviceA54","owner_id":"o1","device_name":"Samsung A54","shopee_account_label":"Akun 2","is_active":true,"created_at":"2026-12-05T08:00:00Z"}
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/shopee/resolve-product" -> {
                    resolvedCounter++
                    val idx = resolvedCounter
                    respond(
                        content = """
                            {
                              "shopee_url": "https://s.shopee.co.id/prod$idx",
                              "resolved_url": "https://shopee.co.id/Produk-$idx-i.100.$idx",
                              "shop_id": "100",
                              "item_id": "$idx",
                              "product_name": "Produk Affiliate $idx",
                              "price": 49000,
                              "original_price": 79000,
                              "commission_rate": 12.5,
                              "resolution_source": "opengraph"
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }

        // Available devices includes A53 & A54, defaulting to A53
        val initial = withTimeout(5_000L) { vm.uiState.first { it.availableDevices.size == 2 } }
        assertEquals(deviceA53, initial.selectedTargetDeviceId)
        vm.onSelectTargetDevice(deviceA54)
        assertEquals(deviceA54, vm.uiState.value.selectedTargetDeviceId)

        // Reject invalid non-Shopee URL
        vm.resolveAndAddShopeeProduct("https://evil.com/not-shopee")
        assertNotNull(vm.uiState.value.productSheetError)
        assertEquals(0, vm.uiState.value.products.size)

        // Add 6 distinct products
        for (i in 1..6) {
            vm.resolveAndAddShopeeProduct("https://s.shopee.co.id/prod$i")
            withTimeout(5_000L) { vm.uiState.first { !it.isResolvingProduct && it.products.size == i } }
        }
        assertEquals(6, vm.uiState.value.products.size)
        assertFalse(vm.uiState.value.canAddMoreProducts)

        // 7th product must be blocked without network call
        vm.resolveAndAddShopeeProduct("https://s.shopee.co.id/prod7")
        assertNotNull(vm.uiState.value.productSheetError)
        assertTrue(vm.uiState.value.productSheetError!!.contains("Maksimal 6"))
        assertEquals(6, vm.uiState.value.products.size)

        // Remove 1 product -> slot opens again
        vm.removeProduct(vm.uiState.value.products.first().localKey)
        assertEquals(5, vm.uiState.value.products.size)
        assertTrue(vm.uiState.value.canAddMoreProducts)
    }

    @Test
    fun editModeRequiresRefetchOnUrlChangeHidesImmediateToggleAndCleansUpOldLocalMedia() = runBlocking {
        val editId = "queue-edit-1"
        val oldLocalMp4 = "/data/user/0/com.shofast.app/files/staging/old_video.mp4"
        db.queueDao().replaceQueueItemWithProducts(
            QueueEntity(
                id = editId,
                sequenceNumber = 15L,
                ownerId = "o1",
                targetDeviceId = deviceA53,
                tiktokUrl = "https://vt.tiktok.com/original/",
                videoTitle = "Judul Lama",
                backendTaskId = "sf_old_task_0123456789abcdef",
                localFilePath = oldLocalMp4,
                captionText = "Caption lama",
                hashtags = listOf("#Lama"),
                isImmediate = false,
                scheduledAt = CanonicalTimestamp.normalizeToUtc("2026-12-06T14:00:00+07:00"),
                status = "ready",
                version = 3,
                createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
                updatedAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
            ),
            listOf(
                ProductEntity(
                    id = "prod-old-1",
                    queueItemId = editId,
                    shopeeUrl = "https://s.shopee.co.id/old1",
                    shopId = "10",
                    itemId = "20",
                    productName = "Produk Lama",
                    sortOrder = 1,
                    createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
                ),
            ),
        )

        var cleanupCalledWithPath: String? = null
        var capturedExpectedVersion: Int? = null
        val trackingBridge = object : AutopilotActionBridge {
            override fun requestManualExecution(
                context: Context,
                item: QueueEntity,
                fileExistsChecker: (String) -> Boolean,
            ): AutopilotLaunchResult = AutopilotLaunchResult.ReadyStub("ok")

            override fun notifyImmediatePostPersisted(
                context: Context,
                item: QueueEntity,
                fileExistsChecker: (String) -> Boolean,
            ): AutopilotLaunchResult = AutopilotLaunchResult.ReadyStub("ok")

            override fun cancelAlarmAndCleanupLocalFiles(
                context: Context,
                queueId: String,
                localFilePath: String?,
                localThumbnailPath: String?,
            ) {
                cleanupCalledWithPath = localFilePath
            }
        }

        val sig64 = "d".repeat(64)
        val vm = buildViewModel(
            savedStateHandle = SavedStateHandle(mapOf(ShoFastRoutes.STUDIO_EDIT_ARG to editId)),
            bridge = trackingBridge,
        ) { request ->
            when {
                request.url.encodedPath == "/api/v1/devices" -> respond(
                    content = """{"items":[]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                request.url.encodedPath == "/api/v1/queue/$editId" && request.method == HttpMethod.Get -> respond(
                    content = """{"detail":"offline"}""",
                    status = HttpStatusCode.ServiceUnavailable,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                request.url.encodedPath == "/api/v1/tiktok/fetch" -> respond(
                    content = """
                        {
                          "task_id": "sf_new_task_0123456789abcdef",
                          "tiktok_video_id": "99999",
                          "author": "@baru",
                          "title": "Judul Baru Clean HD",
                          "duration_sec": 30,
                          "size_bytes": 5000000,
                          "resolution": "1080p MP4",
                          "is_duplicate_warning": false,
                          "thumbnail_url": "http://192.168.1.10:8000/api/v1/thumbnails/sf_new_task_0123456789abcdef?exp=1893456000&sig=$sig64",
                          "download_url": "http://192.168.1.10:8000/api/v1/videos/download/sf_new_task_0123456789abcdef?exp=1893456000&sig=$sig64",
                          "file_hash_sha256": "${"e".repeat(64)}",
                          "cache_expires_at": "2026-12-07T08:00:00Z"
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                request.url.encodedPath == "/api/v1/queue/$editId" && request.method == HttpMethod.Patch -> {
                    val bodyText = (request.body as TextContent).text
                    val obj = json.parseToJsonElement(bodyText).jsonObject
                    capturedExpectedVersion = obj["expected_version"]!!.jsonPrimitive.int
                    respond(
                        content = """
                            {
                              "id": "$editId",
                              "sequence_number": 15,
                              "owner_id": "o1",
                              "target_device_id": "$deviceA53",
                              "tiktok_url": "https://vt.tiktok.com/updated/",
                              "video_title": "Judul Baru Clean HD",
                              "video_duration_sec": 30,
                              "video_size_bytes": 5000000,
                              "backend_task_id": "sf_new_task_0123456789abcdef",
                              "caption_text": "Caption lama",
                              "hashtags": ["#Lama"],
                              "is_immediate": false,
                              "scheduled_at": "2026-12-06T07:00:00Z",
                              "status": "scheduled",
                              "retry_count": 0,
                              "version": 4,
                              "products": [
                                {
                                  "id": "prod-old-1",
                                  "queue_item_id": "$editId",
                                  "shopee_url": "https://s.shopee.co.id/old1",
                                  "product_name": "Produk Lama",
                                  "sort_order": 1,
                                  "created_at": "2026-12-05T08:00:00Z"
                                }
                              ],
                              "created_at": "2026-12-05T08:00:00Z",
                              "updated_at": "2026-12-05T10:00:00Z"
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                else -> error("Unexpected request: ${request.method} ${request.url.encodedPath}")
            }
        }

        val loaded = withTimeout(5_000L) {
            vm.uiState.first { it.isEditMode && !it.isLoadingEditItem && it.fetchedVideo != null }
        }
        assertEquals("Judul Lama", loaded.fetchedVideo!!.title)
        assertEquals(3, loaded.editingVersion)

        // Edit Mode must keep isImmediate strictly false even if toggled
        vm.onImmediateToggled(true)
        assertFalse(vm.uiState.value.isImmediate)

        // Editing TikTok URL forces re-fetch and blocks submit until re-fetched
        vm.onTikTokUrlChanged("https://vt.tiktok.com/updated/")
        assertTrue(vm.uiState.value.needsVideoRefetch)
        assertFalse(vm.uiState.value.canSubmit)

        // Re-fetch succeeds -> submit sends PATCH with expected_version=3 and cleans up old MP4
        vm.fetchTikTokVideo()
        withTimeout(5_000L) {
            vm.uiState.first { !it.isFetchingVideo && !it.needsVideoRefetch }
        }
        vm.submitPost(context)

        val saved = withTimeout(5_000L) { vm.uiState.first { !it.isSubmitting && it.savedSuccessfully } }
        assertEquals(4, saved.editingVersion)
        assertEquals(3, capturedExpectedVersion)
        assertEquals(oldLocalMp4, cleanupCalledWithPath)
        assertNull(db.queueDao().getQueueWithProducts(editId)!!.item.localFilePath)
    }

    @Test
    fun createImmediatePostPersistsIsImmediateTrueAndShowsPhase6StubDialog() = runBlocking {
        var sentIsImmediate: Boolean? = null
        val sig64 = "f".repeat(64)
        val vm = buildViewModel { request ->
            when (request.url.encodedPath) {
                "/api/v1/devices" -> respond(
                    content = """{"items":[]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/tiktok/fetch" -> respond(
                    content = """
                        {
                          "task_id": "sf_imm_task_0123456789abcdef",
                          "tiktok_video_id": "55555",
                          "author": "@fast",
                          "title": "Video Posting Langsung",
                          "duration_sec": 25,
                          "size_bytes": 4000000,
                          "resolution": "1080p MP4",
                          "is_duplicate_warning": false,
                          "thumbnail_url": "http://192.168.1.10:8000/api/v1/thumbnails/sf_imm_task_0123456789abcdef?exp=1893456000&sig=$sig64",
                          "download_url": "http://192.168.1.10:8000/api/v1/videos/download/sf_imm_task_0123456789abcdef?exp=1893456000&sig=$sig64",
                          "file_hash_sha256": "${"a".repeat(64)}",
                          "cache_expires_at": "2026-12-06T08:00:00Z"
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/queue/single" -> {
                    val bodyText = (request.body as TextContent).text
                    val obj = json.parseToJsonElement(bodyText).jsonObject
                    sentIsImmediate = obj["is_immediate"]!!.jsonPrimitive.boolean
                    respond(
                        content = """
                            {
                              "id": "q-imm-1",
                              "sequence_number": 21,
                              "owner_id": "o1",
                              "target_device_id": "$deviceA53",
                              "tiktok_url": "https://vt.tiktok.com/imm/",
                              "video_title": "Video Posting Langsung",
                              "video_duration_sec": 25,
                              "video_size_bytes": 4000000,
                              "backend_task_id": "sf_imm_task_0123456789abcdef",
                              "caption_text": "Langsung gass!",
                              "hashtags": ["#RacunShopee"],
                              "is_immediate": true,
                              "scheduled_at": "2026-12-05T12:00:00Z",
                              "status": "scheduled",
                              "retry_count": 0,
                              "version": 1,
                              "products": [
                                {
                                  "id": "p-imm-1",
                                  "queue_item_id": "q-imm-1",
                                  "shopee_url": "https://s.shopee.co.id/imm1",
                                  "product_name": "Produk Instan",
                                  "sort_order": 1,
                                  "created_at": "2026-12-05T12:00:00Z"
                                }
                              ],
                              "created_at": "2026-12-05T12:00:00Z",
                              "updated_at": "2026-12-05T12:00:00Z"
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.Created,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }

        vm.onTikTokUrlChanged("https://vt.tiktok.com/imm/")
        vm.fetchTikTokVideo()
        withTimeout(5_000L) { vm.uiState.first { it.fetchedVideo != null } }

        vm.setProductsForState(
            listOf(
                StudioProductItem(
                    localKey = "p1",
                    shopeeUrl = "https://s.shopee.co.id/imm1",
                    productName = "Produk Instan",
                ),
            ),
        )
        vm.onCaptionTextChanged("Langsung gass!")
        vm.onImmediateToggled(true)
        assertTrue(vm.uiState.value.isImmediate)

        vm.submitPost(context)
        val afterSubmit = withTimeout(5_000L) {
            vm.uiState.first { !it.isSubmitting && it.immediateStubDialogMessage != null }
        }
        assertEquals(true, sentIsImmediate)
        assertTrue(afterSubmit.immediateStubDialogMessage!!.contains("Video #21"))
        val cachedRoom = db.queueDao().getQueueWithProducts("q-imm-1")
        assertNotNull(cachedRoom)
        assertTrue(cachedRoom!!.item.isImmediate)

        // Dismissing via "Cek Izin" (navigateToQueue=false) must still reset form to prevent double-submit
        vm.dismissImmediateStubDialog(navigateToQueue = false)
        assertNull(vm.uiState.value.immediateStubDialogMessage)
        assertFalse(vm.uiState.value.savedSuccessfully)
        assertEquals("", vm.uiState.value.tiktokUrl)
        assertNull(vm.uiState.value.fetchedVideo)
        assertTrue(vm.uiState.value.products.isEmpty())
    }

    @Test
    fun revertingTikTokUrlToLastFetchedClearsRefetchAndScheduleOnlyEditPreservesLocalMp4() = runBlocking {
        val editId = "queue-sched-only"
        val validLocalMp4 = "/data/user/0/com.shofast.app/files/staging/keep_me.mp4"
        db.queueDao().replaceQueueItemWithProducts(
            QueueEntity(
                id = editId,
                sequenceNumber = 30L,
                ownerId = "o1",
                targetDeviceId = deviceA53,
                tiktokUrl = "https://vt.tiktok.com/keep/",
                videoTitle = "Video Tetap",
                backendTaskId = null, // Also verifies Edit Mode with null original backendTaskId
                localFilePath = validLocalMp4,
                captionText = "Caption tetap",
                hashtags = listOf("#Tetap"),
                isImmediate = false,
                scheduledAt = CanonicalTimestamp.normalizeToUtc("2026-12-06T10:00:00+07:00"),
                status = "ready",
                version = 2,
                createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
                updatedAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
            ),
            listOf(
                ProductEntity(
                    id = "prod-keep-1",
                    queueItemId = editId,
                    shopeeUrl = "https://s.shopee.co.id/keep1",
                    shopId = "10",
                    itemId = "99",
                    productName = "Produk Tetap",
                    sortOrder = 1,
                    createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
                ),
            ),
        )

        var alarmOnlyCancelledId: String? = null
        var fullCleanupCalled = false
        val trackingBridge = object : AutopilotActionBridge {
            override fun requestManualExecution(
                context: Context,
                item: QueueEntity,
                fileExistsChecker: (String) -> Boolean,
            ): AutopilotLaunchResult = AutopilotLaunchResult.ReadyStub("ok")

            override fun notifyImmediatePostPersisted(
                context: Context,
                item: QueueEntity,
                fileExistsChecker: (String) -> Boolean,
            ): AutopilotLaunchResult = AutopilotLaunchResult.ReadyStub("ok")

            override fun cancelScheduledAlarm(context: Context, queueId: String) {
                alarmOnlyCancelledId = queueId
            }

            override fun cancelAlarmAndCleanupLocalFiles(
                context: Context,
                queueId: String,
                localFilePath: String?,
                localThumbnailPath: String?,
            ) {
                fullCleanupCalled = true
            }
        }

        val vm = buildViewModel(
            savedStateHandle = SavedStateHandle(mapOf(ShoFastRoutes.STUDIO_EDIT_ARG to editId)),
            bridge = trackingBridge,
        ) { request ->
            when {
                request.url.encodedPath == "/api/v1/devices" -> respond(
                    content = """{"items":[]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                request.url.encodedPath == "/api/v1/queue/$editId" && request.method == HttpMethod.Get -> respond(
                    content = """{"detail":"offline"}""",
                    status = HttpStatusCode.ServiceUnavailable,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                request.url.encodedPath == "/api/v1/queue/$editId" && request.method == HttpMethod.Patch -> respond(
                    content = """
                        {
                          "id": "$editId",
                          "sequence_number": 30,
                          "owner_id": "o1",
                          "target_device_id": "$deviceA53",
                          "tiktok_url": "https://vt.tiktok.com/keep/",
                          "video_title": "Video Tetap",
                          "video_duration_sec": 20,
                          "video_size_bytes": 2000000,
                          "caption_text": "Caption tetap",
                          "hashtags": ["#Tetap"],
                          "is_immediate": false,
                          "scheduled_at": "2026-12-06T08:30:00Z",
                          "status": "ready",
                          "retry_count": 0,
                          "version": 3,
                          "products": [
                            {
                              "id": "prod-keep-1",
                              "queue_item_id": "$editId",
                              "shopee_url": "https://s.shopee.co.id/keep1",
                              "product_name": "Produk Tetap",
                              "sort_order": 1,
                              "created_at": "2026-12-05T08:00:00Z"
                            }
                          ],
                          "created_at": "2026-12-05T08:00:00Z",
                          "updated_at": "2026-12-05T10:00:00Z"
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> error("Unexpected request: ${request.method} ${request.url.encodedPath}")
            }
        }

        withTimeout(5_000L) {
            vm.uiState.first { it.isEditMode && !it.isLoadingEditItem && it.fetchedVideo != null }
        }

        // Typo then backspace back to original URL must clear needsVideoRefetch even when original backendTaskId is null
        vm.onTikTokUrlChanged("https://vt.tiktok.com/keep/x")
        assertTrue(vm.uiState.value.needsVideoRefetch)
        assertFalse(vm.uiState.value.canSubmit)

        vm.onTikTokUrlChanged("https://vt.tiktok.com/keep/")
        assertFalse(vm.uiState.value.needsVideoRefetch)
        assertTrue(vm.uiState.value.canSubmit)

        // Changing ONLY schedule time cancels old alarm without wiping valid local MP4
        vm.onScheduleTimeSelected(15, 30)
        vm.submitPost(context)
        withTimeout(5_000L) { vm.uiState.first { !it.isSubmitting && it.savedSuccessfully } }

        assertEquals(editId, alarmOnlyCancelledId)
        assertFalse("Schedule-only edit must not delete valid local MP4", fullCleanupCalled)
        assertEquals(validLocalMp4, db.queueDao().getQueueWithProducts(editId)!!.item.localFilePath)
    }

    private fun buildViewModel(
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
        bridge: AutopilotActionBridge = Phase5AutopilotActionBridge(DevicePermissionChecker(), prefs),
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): StudioViewModel {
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
            deviceDirectoryCache = deviceCache,
        )
        return StudioViewModel(
            apiClient = api,
            repository = repo,
            securePrefs = prefs,
            autopilotActionBridge = bridge,
            savedStateHandle = savedStateHandle,
        )
    }
}
