package com.shofast.app.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.shofast.app.data.local.DeviceSettingsEntity
import com.shofast.app.data.local.ProductEntity
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.local.ShoFastDatabase
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.content.TextContent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.ZonedDateTime
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShoFastRepositorySyncTest {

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
    private val deviceA54 = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"

    @Before
    fun setUp() {
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        prefs = SecurePrefsManager(aead, MapBackend(), ServerUrlValidator())
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = "shofast_room_sync_test_token_0123456789",
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, ShoFastDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun offlineOverlayCancelReschedulesLocallyPreservingStagedMp4AndEnqueuesMutation() = runTest {
        db.deviceSettingsDao().upsert(
            DeviceSettingsEntity(
                deviceId = deviceA53,
                settingsId = "set-a53",
                windowStartTime = "09:00:00",
                windowEndTime = "17:00:00",
                dailyVideoQuota = 3,
                minCooldownMinutes = 45,
                updatedAt = "2026-12-05T08:00:00+07:00",
            ),
        )

        val existingItem = sampleQueueEntity(
            id = "q-existing",
            seq = 1L,
            deviceId = deviceA53,
            scheduledAt = "2026-12-05T11:00:00+07:00",
            localFilePath = "/staging/existing.mp4",
            status = "ready",
        )
        val cancelledOverlayItem = sampleQueueEntity(
            id = "q-overlay",
            seq = 2L,
            deviceId = deviceA53,
            scheduledAt = "2026-12-05T09:15:00+07:00",
            localFilePath = "/staging/video_2.mp4",
            status = "ready",
        )
        val otherDeviceItem = sampleQueueEntity(
            id = "q-a54",
            seq = 3L,
            deviceId = deviceA54,
            scheduledAt = "2026-12-05T12:00:00+07:00",
            localFilePath = null,
            status = "scheduled",
        )

        db.queueDao().replaceQueueItemWithProducts(existingItem, listOf(sampleProduct("p1", "q-existing", 1)))
        db.queueDao().replaceQueueItemWithProducts(cancelledOverlayItem, listOf(sampleProduct("p2", "q-overlay", 1)))
        db.queueDao().replaceQueueItemWithProducts(otherDeviceItem, listOf(sampleProduct("p3", "q-a54", 1)))

        val repo = createRepository(MockEngine { error("No network during offline cancel") })
        val nowWib = ZonedDateTime.of(2026, 12, 5, 9, 15, 0, 0, LocalRandomRescheduler.WIB_ZONE)

        val newSlot = repo.rescheduleLocallyOnOverlayCancel("q-overlay", nowWib = nowWib)

        // New slot must respect >=45m cooldown from q-existing (11:00 WIB)
        val existingZdt = ZonedDateTime.of(2026, 12, 5, 11, 0, 0, 0, LocalRandomRescheduler.WIB_ZONE)
        assertTrue(abs(Duration.between(newSlot, existingZdt).seconds) >= 45L * 60L)

        // Room item preserves MP4 staging path and remains "ready" (NOT cancelled!)
        val updated = db.queueDao().getQueueWithProducts("q-overlay")
        assertNotNull(updated)
        assertEquals("/staging/video_2.mp4", updated!!.item.localFilePath)
        assertEquals("ready", updated.item.status)
        assertNotEquals("2026-12-05T09:15:00+07:00", updated.item.scheduledAt)

        // Current device queue isolates A53 from A54
        val a53Queue = repo.observeCurrentDeviceQueue().first()
        assertEquals(2, a53Queue.size)

        // PendingSync mutation enqueued for future PC reconnection
        val pending = db.pendingSyncDao().getPendingBatch()
        assertEquals(1, pending.size)
        assertEquals(ShoFastRepository.MUTATION_QUEUE_RESCHEDULE, pending[0].mutationType)
        assertEquals("q-overlay", pending[0].queueItemId)
    }

    @Test
    fun syncPendingMutationsHandlesAppliedDuplicateConflictAndTransientError() = runTest {
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-1",
                seq = 10L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T10:00:00+07:00",
                status = "ready",
                version = 1,
            ),
        )
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-2",
                seq = 11L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T13:00:00+07:00",
                status = "ready",
                version = 1,
            ),
        )

        val offlineRepo = createRepository(MockEngine { error("Offline") })
        offlineRepo.updateQueueStatusOfflineFirst("q-1", "completed", postedAtIso = "2026-12-05T10:02:00+07:00")
        offlineRepo.updateQueueStatusOfflineFirst("q-2", "failed", errorMessage = "Bearer secret_token_12345678 failed")
        offlineRepo.recordLocalLogOfflineFirst("CLICK_POST", "success", "Uploaded ok", queueItemId = "q-1")

        // Verify token was redacted in Room before sync
        val storedQ2 = db.queueDao().getQueueWithProducts("q-2")!!.item
        assertTrue(storedQ2.errorMessage!!.contains("Bearer [REDACTED]"))

        val pendingBefore = db.pendingSyncDao().getPendingBatch()
        assertEquals(3, pendingBefore.size)
        val m1 = pendingBefore[0].clientMutationId
        val m2 = pendingBefore[1].clientMutationId
        val m3 = pendingBefore[2].clientMutationId

        val engine = MockEngine { request ->
            when {
                request.url.encodedPath == "/api/v1/sync/offline-batch" -> {
                    respond(
                        content = """
                            {
                              "results": [
                                {"client_mutation_id": "$m1", "outcome": "applied", "new_version": 2},
                                {"client_mutation_id": "$m2", "outcome": "version_conflict", "message": "stale version"},
                                {"client_mutation_id": "$m3", "outcome": "error", "message": "temporary db lock"}
                              ],
                              "server_time": "2026-12-05T10:05:00+07:00"
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                request.url.encodedPath == "/api/v1/queue/q-2" -> {
                    respond(
                        content = """
                            {
                              "id": "q-2",
                              "sequence_number": 11,
                              "owner_id": "owner-1",
                              "target_device_id": "$deviceA53",
                              "tiktok_url": "https://vt.tiktok.com/abc",
                              "video_title": "Server Authoritative Title",
                              "video_duration_sec": 30,
                              "video_size_bytes": 1000,
                              "caption_text": "Caption",
                              "hashtags": ["#Shopee"],
                              "is_immediate": false,
                              "scheduled_at": "2026-12-05T15:00:00+07:00",
                              "status": "scheduled",
                              "retry_count": 0,
                              "version": 4,
                              "products": [],
                              "created_at": "2026-12-05T08:00:00+07:00",
                              "updated_at": "2026-12-05T10:04:00+07:00"
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                else -> error("Unexpected request: ${request.url}")
            }
        }

        val onlineRepo = createRepository(engine)
        val summary = onlineRepo.syncPendingMutations()

        assertEquals(1, summary.appliedCount)
        assertEquals(1, summary.versionConflictCount)
        assertEquals(1, summary.errorCount)

        // q-1 version bumped to 2 from applied result
        assertEquals(2, db.queueDao().getQueueWithProducts("q-1")!!.item.version)

        // q-2 reconciled with authoritative server version 4
        val reconciledQ2 = db.queueDao().getQueueWithProducts("q-2")!!.item
        assertEquals(4, reconciledQ2.version)
        assertEquals("Server Authoritative Title", reconciledQ2.videoTitle)

        // Only transient error m3 remains in PendingSync with attempts == 1
        val remaining = db.pendingSyncDao().getPendingBatch()
        assertEquals(1, remaining.size)
        assertEquals(m3, remaining[0].clientMutationId)
        assertEquals(1, remaining[0].attempts)
    }

    @Test
    fun chainedOfflineMutationsOnSameItemReplayAcrossWavesWithoutFalseVersionConflict() = runTest {
        db.deviceSettingsDao().upsert(
            DeviceSettingsEntity(
                deviceId = deviceA53,
                settingsId = "set-a53",
                windowStartTime = "09:00:00",
                windowEndTime = "17:00:00",
                dailyVideoQuota = 5,
                minCooldownMinutes = 45,
                updatedAt = "2026-12-05T08:00:00+07:00",
            ),
        )
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-chain",
                seq = 20L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T09:15:00+07:00",
                localFilePath = "/staging/video_chain.mp4",
                status = "ready",
                version = 1,
            ).copy(isImmediate = true),
        )

        val offlineRepo = createRepository(MockEngine { error("PC offline") })
        val nowWib = ZonedDateTime.of(2026, 12, 5, 9, 15, 0, 0, LocalRandomRescheduler.WIB_ZONE)

        // 1) User taps [Batal] on Overlay offline -> reschedule (expected v1)
        offlineRepo.rescheduleLocallyOnOverlayCancel("q-chain", nowWib = nowWib)
        assertFalse(db.queueDao().getQueueWithProducts("q-chain")!!.item.isImmediate)

        // 2) Later at the new slot (PC still off), Autopilot marks processing -> completed
        offlineRepo.updateQueueStatusOfflineFirst("q-chain", "processing")
        offlineRepo.updateQueueStatusOfflineFirst(
            queueId = "q-chain",
            newStatus = "completed",
            postedAtIso = "2026-12-05T13:30:00+07:00",
        )

        // Completed item must refuse further offline reschedule
        var rejectedCompletedReschedule = false
        try {
            offlineRepo.rescheduleLocallyOnOverlayCancel("q-chain", nowWib = nowWib)
        } catch (_: IllegalArgumentException) {
            rejectedCompletedReschedule = true
        }
        assertTrue(rejectedCompletedReschedule)

        // Simulate real PostgreSQL trg_queue_items_bump_version (NEW.version = OLD.version + 1)
        var serverVersion = 1
        var waveCount = 0
        val receivedExpectedVersions = mutableListOf<Int?>()

        val engine = MockEngine { request ->
            assertEquals("/api/v1/sync/offline-batch", request.url.encodedPath)
            waveCount++
            val bodyText = (request.body as TextContent).text
            val mutations = json.parseToJsonElement(bodyText).jsonObject["mutations"]!!.jsonArray
            val resultJsonList = mutations.map { elem ->
                val obj = elem.jsonObject
                val id = obj["client_mutation_id"]!!.jsonPrimitive.content
                val expVer = obj["expected_version"]?.jsonPrimitive?.intOrNull
                receivedExpectedVersions.add(expVer)
                if (expVer != null && expVer != serverVersion) {
                    """{"client_mutation_id":"$id","outcome":"version_conflict","new_version":$serverVersion}"""
                } else {
                    serverVersion++
                    """{"client_mutation_id":"$id","outcome":"applied","new_version":$serverVersion}"""
                }
            }
            respond(
                content = """{"results":[${resultJsonList.joinToString(",")}],"server_time":"2026-12-05T14:00:00+07:00"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }

        val onlineRepo = createRepository(engine)
        val summary = onlineRepo.syncPendingMutations()

        assertEquals(3, waveCount)
        assertEquals(listOf(1, 2, 3), receivedExpectedVersions)
        assertEquals(3, summary.appliedCount)
        assertEquals(0, summary.versionConflictCount)
        assertEquals(0, summary.errorCount)
        assertEquals(0, db.pendingSyncDao().getPendingBatch().size)

        val finalItem = db.queueDao().getQueueWithProducts("q-chain")!!.item
        assertEquals("completed", finalItem.status)
        assertEquals(4, finalItem.version)
    }

    @Test
    fun observeCurrentDeviceQueueReactsToPairingChangesAndRefreshProtectsUnsyncedItems() = runTest {
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-a53",
                seq = 30L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T10:00:00+07:00",
                status = "ready",
                version = 1,
            ),
        )
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-a54",
                seq = 31L,
                deviceId = deviceA54,
                scheduledAt = "2026-12-05T11:00:00+07:00",
                status = "scheduled",
                version = 1,
            ),
        )

        val repo = createRepository(
            MockEngine { request ->
                assertEquals("/api/v1/queue", request.url.encodedPath)
                respond(
                    content = """
                        {
                          "items": [
                            {
                              "id": "q-a53",
                              "sequence_number": 30,
                              "owner_id": "owner-1",
                              "target_device_id": "$deviceA53",
                              "tiktok_url": "https://vt.tiktok.com/q-a53",
                              "video_title": "Stale Server Copy",
                              "video_duration_sec": 15,
                              "video_size_bytes": 500,
                              "caption_text": "cap",
                              "hashtags": [],
                              "is_immediate": false,
                              "scheduled_at": "2026-12-05T10:00:00+07:00",
                              "status": "ready",
                              "retry_count": 0,
                              "version": 1,
                              "products": [],
                              "created_at": "2026-12-05T08:00:00+07:00",
                              "updated_at": "2026-12-05T08:00:00+07:00"
                            }
                          ],
                          "total": 1,
                          "counts_by_tab": {"scheduled": 1, "processing": 0, "completed": 0, "failed": 0},
                          "server_time": "2026-12-05T10:30:00+07:00"
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            },
        )

        // Mark q-a53 completed offline before refresh runs
        repo.updateQueueStatusOfflineFirst("q-a53", "completed", postedAtIso = "2026-12-05T10:05:00+07:00")
        repo.refreshQueueFromServer(deviceId = deviceA53)

        // Local unsynced 'completed' status MUST NOT be clobbered by stale server 'ready'
        assertEquals("completed", db.queueDao().getQueueWithProducts("q-a53")!!.item.status)

        // Reactive currentDeviceIdFlow switches observed queue without recreating Flow
        val flow = repo.observeCurrentDeviceQueue()
        assertEquals(listOf("q-a53"), flow.first().map { it.item.id })

        prefs.setDeviceId(deviceA54)
        assertEquals(listOf("q-a54"), flow.first().map { it.item.id })

        prefs.clearAll()
        assertTrue(flow.first().isEmpty())
    }

    private fun createRepository(engine: MockEngine): ShoFastRepository {
        val httpClient = HttpClient(engine) {
            install(ContentNegotiation) { json(json) }
            install(HttpTimeout)
        }
        val api = ShoFastApiClient(httpClient, prefs, ServerUrlValidator())
        return ShoFastRepository(
            apiClient = api,
            queueDao = db.queueDao(),
            deviceSettingsDao = db.deviceSettingsDao(),
            logDao = db.logDao(),
            pendingSyncDao = db.pendingSyncDao(),
            securePrefs = prefs,
            localRescheduler = LocalRandomRescheduler(),
            json = json,
        )
    }

    private fun sampleQueueEntity(
        id: String,
        seq: Long,
        deviceId: String,
        scheduledAt: String,
        localFilePath: String? = null,
        status: String = "scheduled",
        version: Int = 1,
    ) = QueueEntity(
        id = id,
        sequenceNumber = seq,
        ownerId = "owner-1",
        targetDeviceId = deviceId,
        tiktokUrl = "https://vt.tiktok.com/$id",
        videoTitle = "Video $seq",
        localFilePath = localFilePath,
        scheduledAt = scheduledAt,
        status = status,
        version = version,
        createdAt = "2026-12-05T08:00:00+07:00",
        updatedAt = "2026-12-05T08:00:00+07:00",
    )

    private fun sampleProduct(id: String, queueId: String, order: Int) = ProductEntity(
        id = id,
        queueItemId = queueId,
        shopeeUrl = "https://s.shopee.co.id/$id",
        productName = "Produk $order",
        sortOrder = order,
        createdAt = "2026-12-05T08:00:00+07:00",
    )
}
