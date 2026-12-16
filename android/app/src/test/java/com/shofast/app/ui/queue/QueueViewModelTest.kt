package com.shofast.app.ui.queue

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.DeviceDirectoryCache
import com.shofast.app.data.local.DeviceSettingsEntity
import com.shofast.app.data.local.PairedDeviceSummary
import com.shofast.app.data.local.PendingSyncEntity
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
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class QueueViewModelTest {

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
            deviceToken = "shofast_queue_vm_test_token_0123456789abcdef",
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        deviceCache = DeviceDirectoryCache.inMemory(json)
        deviceCache.saveDevices(
            listOf(
                PairedDeviceSummary(deviceA53, "Samsung A53", "Akun 1"),
                PairedDeviceSummary(deviceA54, "Samsung A54", "Akun 2"),
            ),
        )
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
    fun filtersBy4TabsAndDeviceScopeAndComputesAccurateCounters() = runBlocking {
        seedQueueItem("q-a53-ready", 1L, deviceA53, "ready")
        seedQueueItem("q-a53-proc", 2L, deviceA53, "processing")
        seedQueueItem("q-a53-done", 3L, deviceA53, "completed")
        seedQueueItem("q-a53-fail", 4L, deviceA53, "failed")
        seedQueueItem("q-a53-cancel", 5L, deviceA53, "cancelled")
        seedQueueItem("q-a54-sched", 6L, deviceA54, "scheduled")

        val vm = buildViewModel { error("offline") }

        // Default: THIS_DEVICE (A53) + SCHEDULED tab
        val s1 = withTimeout(5_000L) { vm.uiState.first { it.tabCounts.total == 5 } }
        assertEquals(1, s1.tabCounts.scheduled)
        assertEquals(1, s1.tabCounts.processing)
        assertEquals(1, s1.tabCounts.completed)
        assertEquals(2, s1.tabCounts.failed) // failed + cancelled
        assertEquals(listOf("q-a53-ready"), s1.items.map { it.item.id })
        assertEquals("A53", s1.deviceMap[deviceA53]?.shortBadgeLabel)
        assertEquals("A54", s1.deviceMap[deviceA54]?.shortBadgeLabel)

        // Switch to ALL_DEVICES -> includes A54 scheduled item
        vm.selectDeviceFilter(QueueDeviceFilter.ALL_DEVICES)
        val sAll = withTimeout(5_000L) { vm.uiState.first { it.tabCounts.total == 6 } }
        assertEquals(2, sAll.tabCounts.scheduled)
        assertEquals(2, sAll.items.size)

        // Switch to FAILED tab -> shows both failed & cancelled
        vm.selectTab(QueueFilterTab.FAILED)
        val sFailed = withTimeout(5_000L) { vm.uiState.first { it.selectedTab == QueueFilterTab.FAILED } }
        assertEquals(2, sFailed.items.size)
        assertTrue(sFailed.items.map { it.item.id }.containsAll(listOf("q-a53-fail", "q-a53-cancel")))

        // Switch to COMPLETED tab
        vm.selectTab(QueueFilterTab.COMPLETED)
        val sCompleted = withTimeout(5_000L) { vm.uiState.first { it.selectedTab == QueueFilterTab.COMPLETED } }
        assertEquals(listOf("q-a53-done"), sCompleted.items.map { it.item.id })
    }

    @Test
    fun deleteItemCleansUpServerRoomPendingMutationsAndLocalStagingFiles() = runBlocking {
        val localMp4 = File(context.cacheDir, "staging_delete_test.mp4").apply { writeText("video") }
        val localThumb = File(context.cacheDir, "staging_delete_thumb.webp").apply { writeText("thumb") }
        assertTrue(localMp4.exists())
        assertTrue(localThumb.exists())

        val queueId = "q-del-1"
        seedQueueItem(
            id = queueId,
            seq = 10L,
            deviceId = deviceA53,
            status = "ready",
            localFilePath = localMp4.absolutePath,
            localThumbPath = localThumb.absolutePath,
        )
        db.pendingSyncDao().enqueue(
            PendingSyncEntity(
                clientMutationId = "mut-orphan-1",
                mutationType = ShoFastRepository.MUTATION_QUEUE_RESCHEDULE,
                queueItemId = queueId,
                expectedVersion = 1,
                payloadJson = "{}",
                occurredAt = CanonicalTimestamp.nowUtc(),
            ),
        )

        var serverDeleteCalled = false
        val vm = buildViewModel { request ->
            if (request.url.encodedPath == "/api/v1/queue/$queueId" && request.method == HttpMethod.Delete) {
                serverDeleteCalled = true
                respond(content = "", status = HttpStatusCode.NoContent)
            } else {
                error("Unexpected request: ${request.method} ${request.url.encodedPath}")
            }
        }

        vm.deleteItem(context, queueId)
        val after = withTimeout(5_000L) {
            vm.uiState.first { it.busyItemId == null && it.feedbackMessage != null }
        }
        assertTrue(serverDeleteCalled)
        assertTrue(after.feedbackMessage!!.contains("dihapus"))
        assertNull(db.queueDao().getQueueWithProducts(queueId))
        assertTrue(db.pendingSyncDao().getPendingBatch().isEmpty())
        assertFalse("Local staged MP4 must be cleaned up on delete", localMp4.exists())
        assertFalse("Local cached thumbnail must be cleaned up on delete", localThumb.exists())
    }

    @Test
    fun rescheduleFallsBackOfflineAndRetryCallsServerCleanly() = runBlocking {
        db.deviceSettingsDao().upsert(
            DeviceSettingsEntity(
                deviceId = deviceA53,
                settingsId = "set-a53",
                windowStartTime = "09:00:00",
                windowEndTime = "17:00:00",
                dailyVideoQuota = 5,
                minCooldownMinutes = 45,
                updatedAt = CanonicalTimestamp.nowUtc(),
            ),
        )
        val qResched = "q-resched-1"
        val qRetry = "q-retry-1"
        val origScheduledAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T10:00:00+07:00")
        seedQueueItem(qResched, 20L, deviceA53, "ready", localFilePath = "/staging/keep.mp4", scheduledAt = origScheduledAt)
        seedQueueItem(qRetry, 21L, deviceA53, "failed")

        val vm = buildViewModel { request ->
            when (request.url.encodedPath) {
                "/api/v1/queue/$qResched/reschedule" -> error("PC offline simulated")
                "/api/v1/queue/$qRetry/retry" -> respond(
                    content = """
                        {
                          "id": "$qRetry",
                          "sequence_number": 21,
                          "owner_id": "o1",
                          "target_device_id": "$deviceA53",
                          "tiktok_url": "https://vt.tiktok.com/retry",
                          "video_title": "Video Retry",
                          "video_duration_sec": 30,
                          "video_size_bytes": 1024,
                          "caption_text": "cap",
                          "hashtags": [],
                          "is_immediate": false,
                          "scheduled_at": "2026-12-05T15:00:00Z",
                          "status": "scheduled",
                          "retry_count": 0,
                          "version": 2,
                          "products": [],
                          "created_at": "2026-12-05T08:00:00Z",
                          "updated_at": "2026-12-05T14:00:00Z"
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }

        // Offline random reschedule preserves localFilePath and updates scheduledAt
        vm.rescheduleRandom(qResched)
        withTimeout(5_000L) { vm.uiState.first { it.busyItemId == null && it.feedbackMessage != null } }
        val updatedResched = db.queueDao().getQueueWithProducts(qResched)!!.item
        assertEquals("/staging/keep.mp4", updatedResched.localFilePath)
        assertEquals("ready", updatedResched.status)
        assertNotEquals(origScheduledAt, updatedResched.scheduledAt)

        vm.clearFeedback()

        // Retry moves failed item back to scheduled in Room
        vm.retryItem(qRetry)
        withTimeout(5_000L) { vm.uiState.first { it.busyItemId == null && it.feedbackMessage != null } }
        val retriedItem = db.queueDao().getQueueWithProducts(qRetry)!!.item
        assertEquals("scheduled", retriedItem.status)
        assertEquals(2, retriedItem.version)
    }

    @Test
    fun refreshFromServerPrunesRemoteDeletedItemsWhilePreservingPendingOfflineMutations() = runBlocking {
        seedQueueItem("q-keep", 1L, deviceA53, "ready")
        seedQueueItem("q-deleted-on-a54", 2L, deviceA54, "scheduled")
        seedQueueItem("q-pending-local", 3L, deviceA53, "ready")

        db.pendingSyncDao().enqueue(
            PendingSyncEntity(
                clientMutationId = "mut-keep-local-1",
                mutationType = ShoFastRepository.MUTATION_QUEUE_RESCHEDULE,
                queueItemId = "q-pending-local",
                expectedVersion = 1,
                payloadJson = "{}",
                occurredAt = CanonicalTimestamp.nowUtc(),
            ),
        )

        val vm = buildViewModel { request ->
            when (request.url.encodedPath) {
                "/api/v1/devices" -> respond(
                    content = """{"items":[]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/queue" -> respond(
                    content = """
                        {
                          "items": [
                            {
                              "id": "q-keep",
                              "sequence_number": 1,
                              "owner_id": "o1",
                              "target_device_id": "$deviceA53",
                              "tiktok_url": "https://vt.tiktok.com/q-keep",
                              "video_title": "Video 1",
                              "video_duration_sec": 40,
                              "video_size_bytes": 1000,
                              "caption_text": "",
                              "hashtags": [],
                              "is_immediate": false,
                              "scheduled_at": "2026-12-05T13:00:00Z",
                              "status": "ready",
                              "retry_count": 0,
                              "version": 1,
                              "products": [],
                              "created_at": "2026-12-05T08:00:00Z",
                              "updated_at": "2026-12-05T08:00:00Z"
                            }
                          ],
                          "total": 1,
                          "counts_by_tab": {"scheduled": 1, "processing": 0, "completed": 0, "failed": 0},
                          "server_time": "2026-12-05T09:00:00Z"
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }

        vm.refreshFromServer()
        withTimeout(5_000L) { vm.uiState.first { !it.isRefreshing && db.queueDao().getQueueWithProducts("q-deleted-on-a54") == null } }

        assertNull("Item deleted on another phone must be pruned from Room", db.queueDao().getQueueWithProducts("q-deleted-on-a54"))
        assertTrue("Still-present server item must remain", db.queueDao().getQueueWithProducts("q-keep") != null)
        assertTrue("Item with pending offline mutation must NOT be pruned", db.queueDao().getQueueWithProducts("q-pending-local") != null)
    }

    @Test
    fun deviceMapDisplaysRevokedDeviceNamesAndOfflineRescheduleRejectsOtherDevice() = runBlocking {
        val revokedId = "cccccccc-cccc-cccc-cccc-cccccccccccc"
        deviceCache.saveDevices(
            listOf(
                PairedDeviceSummary(deviceA53, "Samsung A53", "Akun 1", isActive = true),
                PairedDeviceSummary(deviceA54, "Samsung A54", "Akun 2", isActive = true),
                PairedDeviceSummary(revokedId, "Samsung A52 Lama", "Akun Lama", isActive = false),
            ),
        )
        val origSchedule = CanonicalTimestamp.normalizeToUtc("2026-12-05T14:00:00+07:00")
        seedQueueItem("q-revoked-history", 30L, revokedId, "completed")
        seedQueueItem("q-other-offline", 31L, deviceA54, "scheduled", scheduledAt = origSchedule)

        val vm = buildViewModel { error("PC offline") }
        val state = withTimeout(5_000L) {
            vm.uiState.first { it.deviceMap.containsKey(revokedId) }
        }
        assertEquals("A52 Lama", state.deviceMap[revokedId]?.shortBadgeLabel)

        // Offline reschedule of A54's item from A53 must surface a clear Indonesian error and leave Room clean
        vm.rescheduleRandom("q-other-offline")
        val afterErr = withTimeout(5_000L) {
            vm.uiState.first { it.busyItemId == null && it.errorMessage != null }
        }
        assertTrue(afterErr.errorMessage!!.contains("perangkat ini", ignoreCase = true))
        assertEquals(origSchedule, db.queueDao().getQueueWithProducts("q-other-offline")!!.item.scheduledAt)
        assertTrue(db.pendingSyncDao().getPendingBatch().isEmpty())
    }

    private suspend fun seedQueueItem(
        id: String,
        seq: Long,
        deviceId: String,
        status: String,
        localFilePath: String? = null,
        localThumbPath: String? = null,
        scheduledAt: String = CanonicalTimestamp.normalizeToUtc("2026-12-05T13:00:00+07:00"),
    ) {
        val entity = QueueEntity(
            id = id,
            sequenceNumber = seq,
            ownerId = "o1",
            targetDeviceId = deviceId,
            tiktokUrl = "https://vt.tiktok.com/$id",
            videoTitle = "Video $seq",
            videoDurationSec = 40,
            localFilePath = localFilePath,
            localThumbnailPath = localThumbPath,
            scheduledAt = scheduledAt,
            status = status,
            createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
            updatedAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
        )
        db.queueDao().replaceQueueItemWithProducts(
            entity,
            listOf(
                ProductEntity(
                    id = "p-$id",
                    queueItemId = id,
                    shopeeUrl = "https://s.shopee.co.id/$id",
                    productName = "Produk $seq",
                    sortOrder = 1,
                    createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
                ),
            ),
        )
    }

    private fun buildViewModel(
        bridge: AutopilotActionBridge = Phase5AutopilotActionBridge(DevicePermissionChecker(), prefs),
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): QueueViewModel {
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
        return QueueViewModel(
            repository = repo,
            securePrefs = prefs,
            autopilotActionBridge = bridge,
        )
    }
}
