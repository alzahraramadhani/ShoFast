package com.shofast.app.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.shofast.app.data.local.CanonicalTimestamp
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
import org.junit.Assert.assertNull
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

    @Test
    fun observeNextScheduledOrdersLocallyRescheduledWibSlotBeforeLaterServerUtcItem() = runTest {
        // Window 10:25–10:35 WIB (dailyQuota=1) guarantees local reschedule lands around ~10:30 WIB
        // (03:25–03:35 UTC), which is earlier than the server UTC slot 04:00:00Z (11:00 WIB).
        db.deviceSettingsDao().upsert(
            DeviceSettingsEntity(
                deviceId = deviceA53,
                settingsId = "set-a53",
                windowStartTime = "10:25:00",
                windowEndTime = "10:35:00",
                dailyVideoQuota = 1,
                minCooldownMinutes = 45,
                updatedAt = "2026-12-05T01:00:00.000000Z",
            ),
        )
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-wib-resched",
                seq = 40L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T02:00:00.000000Z", // 09:00 WIB
                localFilePath = "/staging/wib.mp4",
                status = "ready",
                version = 1,
            ),
        )

        val engine = MockEngine { request ->
            assertEquals("/api/v1/queue", request.url.encodedPath)
            respond(
                content = """
                    {
                      "items": [
                        {
                          "id": "q-utc-later",
                          "sequence_number": 41,
                          "owner_id": "owner-1",
                          "target_device_id": "$deviceA53",
                          "tiktok_url": "https://vt.tiktok.com/q-utc-later",
                          "video_title": "Server 11:00 WIB (04:00Z)",
                          "video_duration_sec": 20,
                          "video_size_bytes": 1024,
                          "caption_text": "cap",
                          "hashtags": [],
                          "is_immediate": false,
                          "scheduled_at": "2026-12-05T04:00:00Z",
                          "status": "scheduled",
                          "retry_count": 0,
                          "version": 1,
                          "products": [],
                          "created_at": "2026-12-05T04:00:00Z",
                          "updated_at": "2026-12-05T04:00:00.123Z"
                        }
                      ],
                      "total": 1,
                      "counts_by_tab": {"scheduled": 1, "processing": 0, "completed": 0, "failed": 0},
                      "server_time": "2026-12-05T03:00:00Z"
                    }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        val repo = createRepository(engine)

        // Locally reschedule q-wib-resched to ~10:30 WIB (03:25..03:35 UTC)
        val nowWib = ZonedDateTime.of(2026, 12, 5, 9, 30, 0, 0, LocalRandomRescheduler.WIB_ZONE)
        val newSlotWib = repo.rescheduleLocallyOnOverlayCancel("q-wib-resched", nowWib = nowWib)
        assertEquals(10, newSlotWib.hour)
        assertTrue(newSlotWib.minute in 25..35)

        // Sync server item scheduled at 04:00:00Z (11:00 WIB)
        repo.refreshQueueFromServer(deviceId = deviceA53)

        val canonicalPattern = Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{6}Z$")
        val reschedEntity = db.queueDao().getQueueWithProducts("q-wib-resched")!!.item
        val serverEntity = db.queueDao().getQueueWithProducts("q-utc-later")!!.item
        assertTrue("Expected canonical UTC format: ${reschedEntity.scheduledAt}", canonicalPattern.matches(reschedEntity.scheduledAt))
        assertEquals("2026-12-05T04:00:00.000000Z", serverEntity.scheduledAt)
        assertEquals("2026-12-05T04:00:00.000000Z", serverEntity.createdAt)
        assertEquals("2026-12-05T04:00:00.123000Z", serverEntity.updatedAt)

        // Regression assertion: 10:30 WIB (03:30 UTC) MUST sort BEFORE 04:00:00Z (11:00 WIB)
        val nextFromDao = db.queueDao().observeNextScheduledForDevice(deviceA53).first()
        assertNotNull(nextFromDao)
        assertEquals("q-wib-resched", nextFromDao!!.item.id)

        val nextFromRepo = repo.observeNextScheduledForCurrentDevice().first()
        assertNotNull(nextFromRepo)
        assertEquals("q-wib-resched", nextFromRepo!!.item.id)

        val orderedIds = repo.observeCurrentDeviceQueue().first().map { it.item.id }
        assertEquals(listOf("q-wib-resched", "q-utc-later"), orderedIds)

        val pending = db.pendingSyncDao().getPendingBatch()
        assertEquals(1, pending.size)
        assertTrue("Expected canonical UTC occurredAt: ${pending[0].occurredAt}", canonicalPattern.matches(pending[0].occurredAt))
    }

    @Test
    fun canonicalTimestampNormalizesMixedOffsetsAndSubSecondPrecisionForSqliteOrdering() = runTest {
        val engine = MockEngine { request ->
            assertEquals("/api/v1/logs", request.url.encodedPath)
            respond(
                content = """
                    {
                      "items": [
                        {
                          "id": "log-0-exact-sec",
                          "client_event_id": "evt-0",
                          "device_id": "$deviceA53",
                          "step_name": "STEP_0",
                          "status": "info",
                          "message": "exact second without fraction",
                          "is_read": false,
                          "created_at": "2026-12-05T04:00:00Z"
                        },
                        {
                          "id": "log-1-wib-50ms",
                          "client_event_id": "evt-1",
                          "device_id": "$deviceA53",
                          "step_name": "STEP_1",
                          "status": "info",
                          "message": "same second +50ms in WIB offset",
                          "is_read": false,
                          "created_at": "2026-12-05T11:00:00.050+07:00"
                        },
                        {
                          "id": "log-2-utc-123ms",
                          "client_event_id": "evt-2",
                          "device_id": "$deviceA53",
                          "step_name": "STEP_2",
                          "status": "info",
                          "message": "same second +123.456ms in +00:00 offset",
                          "is_read": false,
                          "created_at": "2026-12-05T04:00:00.123456+00:00"
                        }
                      ],
                      "unread_error_count": 0
                    }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        val repo = createRepository(engine)
        repo.refreshLogsFromServer(deviceId = deviceA53)

        // ORDER BY created_at DESC must place +123.456ms -> +50ms -> exact second
        val recentLogIds = repo.observeRecentLogs(limit = 10).first().map { it.id }
        assertEquals(
            listOf("log-2-utc-123ms", "log-1-wib-50ms", "log-0-exact-sec"),
            recentLogIds,
        )

        // Direct CanonicalTimestamp edge cases (PostgreSQL 2-digit offset, basic ISO-8601 offset,
        // RFC 3339 lowercase t/z, bracketed zone, blank nullable, naive & malformed rejection)
        assertEquals(
            "2026-12-05T03:30:00.000000Z",
            CanonicalTimestamp.normalizeToUtc("2026-12-05T10:30:00+07:00[Asia/Jakarta]"),
        )
        assertEquals(
            "2026-12-05T04:00:00.000000Z",
            CanonicalTimestamp.normalizeToUtc("2026-12-05 04:00:00+00:00"),
        )
        assertEquals(
            "2026-12-05T04:00:00.000000Z",
            CanonicalTimestamp.normalizeToUtc("2026-12-05 04:00:00+00"),
        )
        assertEquals(
            "2026-12-05T03:30:00.000000Z",
            CanonicalTimestamp.normalizeToUtc("2026-12-05 10:30:00+07"),
        )
        assertEquals(
            "2026-12-05T03:30:00.000000Z",
            CanonicalTimestamp.normalizeToUtc("2026-12-05T10:30:00+0700"),
        )
        assertEquals(
            "2026-12-05T04:00:00.000000Z",
            CanonicalTimestamp.normalizeToUtc("2026-12-05t04:00:00z"),
        )
        assertEquals(
            "2026-12-05T04:00:00.123456Z",
            CanonicalTimestamp.normalizeToUtc("2026-12-05T04:00:00.123456789Z"),
        )
        assertNull(CanonicalTimestamp.normalizeNullableToUtc(null))
        assertNull(CanonicalTimestamp.normalizeNullableToUtc(""))
        assertNull(CanonicalTimestamp.normalizeNullableToUtc("   "))
        assertNull(CanonicalTimestamp.parseInstantOrNull("2026-12-05T04:00:00"))
        assertNull(CanonicalTimestamp.parseInstantOrNull("2026-12-05T 04:00:00Z"))
        assertEquals("not-a-timestamp", CanonicalTimestamp.normalizeToUtc(" not-a-timestamp "))
    }

    @Test
    fun blankPostedAtDoesNotEmitEmptyStringToOfflineSyncPayloadAndTiedLogsOrderNewestFirst() = runTest {
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-blank-posted",
                seq = 50L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T04:00:00.000000Z",
                status = "ready",
                version = 1,
            ),
        )
        val repo = createRepository(MockEngine { error("Offline") })
        repo.updateQueueStatusOfflineFirst(
            queueId = "q-blank-posted",
            newStatus = "completed",
            postedAtIso = "   ",
        )

        val stored = db.queueDao().getQueueWithProducts("q-blank-posted")!!.item
        assertNull(stored.postedAt)

        val pending = db.pendingSyncDao().getPendingBatch()
        assertEquals(1, pending.size)
        val payloadObj = json.parseToJsonElement(pending[0].payloadJson).jsonObject
        assertFalse("Blank postedAtIso must not serialize empty posted_at", payloadObj.containsKey("posted_at"))

        // Tied created_at logs must deterministically return newest insert first (rowid DESC)
        val tiedTimestamp = "2026-12-05T04:00:00.000000Z"
        db.logDao().insertLog(
            com.shofast.app.data.local.LogEntity(
                id = "log-tied-first",
                clientEventId = "tied-1",
                deviceId = deviceA53,
                stepName = "STEP_1",
                status = "info",
                message = "first",
                createdAt = tiedTimestamp,
            ),
        )
        db.logDao().insertLog(
            com.shofast.app.data.local.LogEntity(
                id = "log-tied-second",
                clientEventId = "tied-2",
                deviceId = deviceA53,
                stepName = "STEP_2",
                status = "info",
                message = "second",
                createdAt = tiedTimestamp,
            ),
        )
        val tiedOrder = repo.observeRecentLogs(limit = 10).first().map { it.id }
        assertEquals(listOf("log-tied-second", "log-tied-first"), tiedOrder)
    }

    @Test
    fun refreshAndDetailInvalidateStaleLocalMediaWhenTaskDeviceOrUrlChangesAndPreserveWhenUnchanged() = runTest {
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-same",
                seq = 60L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T10:00:00+07:00",
                localFilePath = "/staging/same.mp4",
                status = "ready",
                version = 1,
            ).copy(backendTaskId = "sf_task_same_0001", localThumbnailPath = "/staging/same.webp"),
        )
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-new-task",
                seq = 61L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T11:00:00+07:00",
                localFilePath = "/staging/old_task.mp4",
                status = "ready",
                version = 1,
            ).copy(backendTaskId = "sf_task_old_0001", localThumbnailPath = "/staging/old_task.webp"),
        )
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-reassigned",
                seq = 62L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T12:00:00+07:00",
                localFilePath = "/staging/reassigned.mp4",
                status = "ready",
                version = 1,
            ).copy(backendTaskId = "sf_task_reassigned1", localThumbnailPath = "/staging/reassigned.webp"),
        )
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-url-changed",
                seq = 63L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T13:00:00+07:00",
                localFilePath = "/staging/old_url.mp4",
                status = "ready",
                version = 1,
            ).copy(backendTaskId = "sf_task_url_00001", localThumbnailPath = "/staging/old_url.webp"),
        )

        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v1/queue" -> respond(
                    content = """
                        {
                          "items": [
                            {
                              "id": "q-same",
                              "sequence_number": 60,
                              "owner_id": "owner-1",
                              "target_device_id": "$deviceA53",
                              "tiktok_url": "https://vt.tiktok.com/q-same",
                              "video_title": "Updated Caption Only",
                              "video_duration_sec": 30,
                              "video_size_bytes": 1000,
                              "backend_task_id": "sf_task_same_0001",
                              "caption_text": "Edited caption",
                              "hashtags": ["#Promo"],
                              "is_immediate": false,
                              "scheduled_at": "2026-12-05T10:30:00+07:00",
                              "status": "ready",
                              "retry_count": 0,
                              "version": 2,
                              "products": [],
                              "created_at": "2026-12-05T08:00:00Z",
                              "updated_at": "2026-12-05T09:00:00Z"
                            },
                            {
                              "id": "q-new-task",
                              "sequence_number": 61,
                              "owner_id": "owner-1",
                              "target_device_id": "$deviceA53",
                              "tiktok_url": "https://vt.tiktok.com/q-new-task",
                              "video_title": "Replaced Video",
                              "video_duration_sec": 30,
                              "video_size_bytes": 1000,
                              "backend_task_id": "sf_task_new_0002",
                              "local_file_path": "/stale/server_path.mp4",
                              "caption_text": "cap",
                              "hashtags": [],
                              "is_immediate": false,
                              "scheduled_at": "2026-12-05T11:00:00+07:00",
                              "status": "scheduled",
                              "retry_count": 0,
                              "version": 2,
                              "products": [],
                              "created_at": "2026-12-05T08:00:00Z",
                              "updated_at": "2026-12-05T09:00:00Z"
                            },
                            {
                              "id": "q-reassigned",
                              "sequence_number": 62,
                              "owner_id": "owner-1",
                              "target_device_id": "$deviceA54",
                              "tiktok_url": "https://vt.tiktok.com/q-reassigned",
                              "video_title": "Moved to A54",
                              "video_duration_sec": 30,
                              "video_size_bytes": 1000,
                              "backend_task_id": "sf_task_reassigned1",
                              "caption_text": "cap",
                              "hashtags": [],
                              "is_immediate": false,
                              "scheduled_at": "2026-12-05T12:00:00+07:00",
                              "status": "scheduled",
                              "retry_count": 0,
                              "version": 2,
                              "products": [],
                              "created_at": "2026-12-05T08:00:00Z",
                              "updated_at": "2026-12-05T09:00:00Z"
                            }
                          ],
                          "total": 3,
                          "counts_by_tab": {"scheduled": 3, "processing": 0, "completed": 0, "failed": 0},
                          "server_time": "2026-12-05T09:00:00Z"
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/queue/q-url-changed" -> respond(
                    content = """
                        {
                          "id": "q-url-changed",
                          "sequence_number": 63,
                          "owner_id": "owner-1",
                          "target_device_id": "$deviceA53",
                          "tiktok_url": "https://vt.tiktok.com/brand-new-url",
                          "video_title": "New URL",
                          "video_duration_sec": 30,
                          "video_size_bytes": 1000,
                          "backend_task_id": "sf_task_url_00001",
                          "caption_text": "cap",
                          "hashtags": [],
                          "is_immediate": false,
                          "scheduled_at": "2026-12-05T13:00:00+07:00",
                          "status": "scheduled",
                          "retry_count": 0,
                          "version": 2,
                          "products": [],
                          "created_at": "2026-12-05T08:00:00Z",
                          "updated_at": "2026-12-05T09:00:00Z"
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> error("Unexpected request: ${request.url}")
            }
        }

        val repo = createRepository(engine)
        repo.refreshQueueFromServer()

        val same = db.queueDao().getQueueWithProducts("q-same")!!.item
        assertEquals("/staging/same.mp4", same.localFilePath)
        assertEquals("/staging/same.webp", same.localThumbnailPath)
        assertEquals("Edited caption", same.captionText)

        val newTask = db.queueDao().getQueueWithProducts("q-new-task")!!.item
        assertNull("Changed backendTaskId must invalidate localFilePath", newTask.localFilePath)
        assertNull("Changed backendTaskId must invalidate localThumbnailPath", newTask.localThumbnailPath)

        val reassigned = db.queueDao().getQueueWithProducts("q-reassigned")!!.item
        assertNull("Changed targetDeviceId must invalidate localFilePath", reassigned.localFilePath)
        assertNull("Changed targetDeviceId must invalidate localThumbnailPath", reassigned.localThumbnailPath)

        // Now test fetchQueueItemDetail with changed tiktokUrl (re-insert first since refresh pruned it)
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-url-changed",
                seq = 63L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T13:00:00+07:00",
                localFilePath = "/staging/old_url.mp4",
                status = "ready",
                version = 1,
            ).copy(backendTaskId = "sf_task_url_00001", localThumbnailPath = "/staging/old_url.webp"),
        )
        val detail = repo.fetchQueueItemDetail("q-url-changed").item
        assertNull("Changed tiktokUrl on detail must invalidate localFilePath", detail.localFilePath)
        assertNull("Changed tiktokUrl on detail must invalidate localThumbnailPath", detail.localThumbnailPath)
    }

    @Test
    fun offlineRescheduleRejectsOtherDeviceItemToAvoid403SyncTrap() = runTest {
        val originalSchedule = CanonicalTimestamp.normalizeToUtc("2026-12-05T12:00:00+07:00")
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-other-device",
                seq = 70L,
                deviceId = deviceA54,
                scheduledAt = originalSchedule,
                status = "scheduled",
                version = 1,
            ),
        )

        val offlineRepo = createRepository(MockEngine { error("PC offline") })

        var thrown: Throwable? = null
        try {
            offlineRepo.rescheduleQueueItemRandom("q-other-device")
        } catch (ex: Throwable) {
            thrown = ex
        }
        assertNotNull("Offline reschedule for another device must fail", thrown)
        assertTrue(thrown is IllegalStateException)
        assertTrue(thrown!!.message!!.contains("perangkat ini", ignoreCase = true))

        // Must NOT touch Room schedule and must NOT enqueue a doomed 403 PendingSync mutation
        val untouched = db.queueDao().getQueueWithProducts("q-other-device")!!.item
        assertEquals(originalSchedule, untouched.scheduledAt)
        assertTrue(db.pendingSyncDao().getPendingBatch().isEmpty())

        // Online reschedule for another device via FastAPI MUST still succeed
        val onlineRepo = createRepository(
            MockEngine { request ->
                assertEquals("/api/v1/queue/q-other-device/reschedule", request.url.encodedPath)
                respond(
                    content = """
                        {
                          "id": "q-other-device",
                          "sequence_number": 70,
                          "owner_id": "owner-1",
                          "target_device_id": "$deviceA54",
                          "tiktok_url": "https://vt.tiktok.com/q-other-device",
                          "video_title": "Video 70",
                          "video_duration_sec": 30,
                          "video_size_bytes": 1000,
                          "caption_text": "",
                          "hashtags": [],
                          "is_immediate": false,
                          "scheduled_at": "2026-12-05T08:30:00Z",
                          "status": "scheduled",
                          "retry_count": 0,
                          "version": 2,
                          "products": [],
                          "created_at": "2026-12-05T08:00:00Z",
                          "updated_at": "2026-12-05T08:10:00Z"
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            },
        )
        val onlineSlot = onlineRepo.rescheduleQueueItemRandom("q-other-device")
        assertEquals(15, onlineSlot.hour)
        assertEquals(30, onlineSlot.minute)
        assertEquals(2, db.queueDao().getQueueWithProducts("q-other-device")!!.item.version)
    }

    @Test
    fun refreshDevicesCachesRevokedDevicesForLabelsWhilePickersStayActiveOnly() = runTest {
        val revokedDeviceId = "cccccccc-cccc-cccc-cccc-cccccccccccc"
        val repo = createRepository(
            MockEngine { request ->
                assertEquals("/api/v1/devices", request.url.encodedPath)
                respond(
                    content = """
                        {
                          "items": [
                            {
                              "id": "$deviceA53",
                              "owner_id": "owner-1",
                              "device_name": "Samsung A53",
                              "shopee_account_label": "Akun 1",
                              "is_active": true,
                              "created_at": "2026-12-01T08:00:00Z"
                            },
                            {
                              "id": "$deviceA54",
                              "owner_id": "owner-1",
                              "device_name": "Samsung A54",
                              "shopee_account_label": "Akun 2",
                              "is_active": true,
                              "created_at": "2026-12-01T08:00:00Z"
                            },
                            {
                              "id": "$revokedDeviceId",
                              "owner_id": "owner-1",
                              "device_name": "Samsung A52 Lama",
                              "shopee_account_label": "Akun Lama",
                              "is_active": false,
                              "created_at": "2026-11-01T08:00:00Z"
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            },
        )

        repo.refreshDevicesFromServer()

        val pickerDevices = repo.observeAvailableDevices().first()
        assertEquals(listOf(deviceA53, deviceA54), pickerDevices.map { it.id })
        assertTrue(pickerDevices.all { it.isActive })

        val allKnownDevices = repo.observeAllKnownDevices().first()
        assertEquals(3, allKnownDevices.size)
        val revoked = allKnownDevices.firstOrNull { it.id == revokedDeviceId }
        assertNotNull("Revoked device must remain in observeAllKnownDevices for QueueScreen badges", revoked)
        assertFalse(revoked!!.isActive)
        assertEquals("A52 Lama", revoked.shortBadgeLabel)
    }

    @Test
    fun refreshQueuePaginatesBeyond100ItemsReconcilesDeletionsAndCapsAt10Pages() = runTest {
        // Seed a stale item that was deleted on server
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-stale-deleted",
                seq = 999L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T10:00:00+07:00",
                status = "scheduled",
            ),
        )

        val totalItems = 230
        val observedOffsets = mutableListOf<Int>()
        val engine = MockEngine { request ->
            assertEquals("/api/v1/queue", request.url.encodedPath)
            val limit = request.url.parameters["limit"]!!.toInt()
            val offset = request.url.parameters["offset"]!!.toInt()
            observedOffsets.add(offset)
            val end = minOf(offset + limit, totalItems)
            val itemsJson = (offset until end).joinToString(",") { idx ->
                """
                    {
                      "id": "q-page-$idx",
                      "sequence_number": ${idx + 1},
                      "owner_id": "owner-1",
                      "target_device_id": "$deviceA53",
                      "tiktok_url": "https://vt.tiktok.com/p$idx",
                      "video_title": "Video $idx",
                      "video_duration_sec": 20,
                      "video_size_bytes": 512,
                      "caption_text": "",
                      "hashtags": [],
                      "is_immediate": false,
                      "scheduled_at": "2026-12-05T04:00:00Z",
                      "status": "scheduled",
                      "retry_count": 0,
                      "version": 1,
                      "products": [],
                      "created_at": "2026-12-05T03:00:00Z",
                      "updated_at": "2026-12-05T03:00:00Z"
                    }
                """.trimIndent()
            }
            respond(
                content = """
                    {
                      "items": [$itemsJson],
                      "total": $totalItems,
                      "counts_by_tab": {"scheduled": $totalItems, "processing": 0, "completed": 0, "failed": 0},
                      "server_time": "2026-12-05T03:05:00Z"
                    }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }

        val repo = createRepository(engine)
        val synced = repo.refreshQueueFromServer()

        assertEquals(listOf(0, 100, 200), observedOffsets)
        assertEquals(totalItems, synced.size)
        assertEquals(totalItems, db.queueDao().getAllQueueIds().size)
        assertNull("Stale item must be reconciled once all pages finish", db.queueDao().getQueueWithProducts("q-stale-deleted"))

        // Now verify page cap (10 pages = 1000 items) does NOT falsely prune unreached items when total > 1000
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-unreached-page-11",
                seq = 1200L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T10:00:00+07:00",
                status = "scheduled",
            ),
        )
        var cappedRequestCount = 0
        val cappedRepo = createRepository(
            MockEngine { request ->
                cappedRequestCount++
                val offset = request.url.parameters["offset"]!!.toInt()
                val itemsJson = (offset until offset + 100).joinToString(",") { idx ->
                    """
                        {
                          "id": "q-cap-$idx",
                          "sequence_number": ${idx + 1},
                          "owner_id": "owner-1",
                          "target_device_id": "$deviceA53",
                          "tiktok_url": "https://vt.tiktok.com/c$idx",
                          "video_title": "Cap $idx",
                          "video_duration_sec": 20,
                          "video_size_bytes": 512,
                          "caption_text": "",
                          "hashtags": [],
                          "is_immediate": false,
                          "scheduled_at": "2026-12-05T04:00:00Z",
                          "status": "scheduled",
                          "retry_count": 0,
                          "version": 1,
                          "products": [],
                          "created_at": "2026-12-05T03:00:00Z",
                          "updated_at": "2026-12-05T03:00:00Z"
                        }
                    """.trimIndent()
                }
                respond(
                    content = """
                        {
                          "items": [$itemsJson],
                          "total": 1150,
                          "counts_by_tab": {"scheduled": 1150, "processing": 0, "completed": 0, "failed": 0},
                          "server_time": "2026-12-05T03:05:00Z"
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            },
        )

        val cappedSynced = cappedRepo.refreshQueueFromServer()
        assertEquals(ShoFastRepository.MAX_QUEUE_REFRESH_PAGES, cappedRequestCount)
        assertEquals(1000, cappedSynced.size)
        assertNotNull(
            "When capped before total, unreached Room items must NOT be pruned",
            db.queueDao().getQueueWithProducts("q-unreached-page-11"),
        )
    }

    @Test
    fun refreshNeverImportsOtherDeviceLocalFilePathAndInvalidatesOnHashOrThumbnailTaskChange() = runTest {
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-hash-changed",
                seq = 80L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T10:00:00+07:00",
                localFilePath = "/staging/old_hash.mp4",
                status = "ready",
                version = 1,
            ).copy(
                backendTaskId = "sf_task_hash_0001",
                thumbnailTaskId = "sf_thumb_hash_001",
                fileHashSha256 = "a".repeat(64),
                localThumbnailPath = "/staging/old_hash.webp",
            ),
        )
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-thumb-changed",
                seq = 81L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T11:00:00+07:00",
                localFilePath = "/staging/keep_video.mp4",
                status = "ready",
                version = 1,
            ).copy(
                backendTaskId = "sf_task_thumb_001",
                thumbnailTaskId = "sf_thumb_old_0001",
                fileHashSha256 = "c".repeat(64),
                localThumbnailPath = "/staging/old_thumb.webp",
            ),
        )

        val engine = MockEngine { request ->
            assertEquals("/api/v1/queue", request.url.encodedPath)
            respond(
                content = """
                    {
                      "items": [
                        {
                          "id": "q-a54-foreign-path",
                          "sequence_number": 79,
                          "owner_id": "owner-1",
                          "target_device_id": "$deviceA54",
                          "tiktok_url": "https://vt.tiktok.com/a54-video",
                          "video_title": "Video A54",
                          "video_duration_sec": 25,
                          "video_size_bytes": 1024,
                          "backend_task_id": "sf_task_a54_00001",
                          "local_file_path": "/storage/emulated/0/Android/data/com.shofast.app/files/staging/a54_only.mp4",
                          "caption_text": "",
                          "hashtags": [],
                          "is_immediate": false,
                          "scheduled_at": "2026-12-05T09:00:00+07:00",
                          "status": "ready",
                          "retry_count": 0,
                          "version": 1,
                          "products": [],
                          "created_at": "2026-12-05T08:00:00Z",
                          "updated_at": "2026-12-05T08:00:00Z"
                        },
                        {
                          "id": "q-hash-changed",
                          "sequence_number": 80,
                          "owner_id": "owner-1",
                          "target_device_id": "$deviceA53",
                          "tiktok_url": "https://vt.tiktok.com/q-hash-changed",
                          "video_title": "Reprocessed Hash",
                          "video_duration_sec": 30,
                          "video_size_bytes": 1000,
                          "backend_task_id": "sf_task_hash_0001",
                          "thumbnail_task_id": "sf_thumb_hash_001",
                          "file_hash_sha256": "${"b".repeat(64)}",
                          "local_file_path": "/staging/old_hash.mp4",
                          "caption_text": "",
                          "hashtags": [],
                          "is_immediate": false,
                          "scheduled_at": "2026-12-05T10:00:00+07:00",
                          "status": "scheduled",
                          "retry_count": 0,
                          "version": 2,
                          "products": [],
                          "created_at": "2026-12-05T08:00:00Z",
                          "updated_at": "2026-12-05T09:00:00Z"
                        },
                        {
                          "id": "q-thumb-changed",
                          "sequence_number": 81,
                          "owner_id": "owner-1",
                          "target_device_id": "$deviceA53",
                          "tiktok_url": "https://vt.tiktok.com/q-thumb-changed",
                          "video_title": "Thumb Replaced",
                          "video_duration_sec": 30,
                          "video_size_bytes": 1000,
                          "backend_task_id": "sf_task_thumb_001",
                          "thumbnail_task_id": "sf_thumb_new_0002",
                          "file_hash_sha256": "${"c".repeat(64)}",
                          "caption_text": "",
                          "hashtags": [],
                          "is_immediate": false,
                          "scheduled_at": "2026-12-05T11:00:00+07:00",
                          "status": "ready",
                          "retry_count": 0,
                          "version": 2,
                          "products": [],
                          "created_at": "2026-12-05T08:00:00Z",
                          "updated_at": "2026-12-05T09:00:00Z"
                        }
                      ],
                      "total": 3,
                      "counts_by_tab": {"scheduled": 3, "processing": 0, "completed": 0, "failed": 0},
                      "server_time": "2026-12-05T09:05:00Z"
                    }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }

        val repo = createRepository(engine)
        repo.refreshQueueFromServer()

        val foreignItem = db.queueDao().getQueueWithProducts("q-a54-foreign-path")!!.item
        assertNull("Another device's local_file_path must never be stored in this phone's Room", foreignItem.localFilePath)

        val hashChanged = db.queueDao().getQueueWithProducts("q-hash-changed")!!.item
        assertNull("Changed fileHashSha256 must invalidate localFilePath", hashChanged.localFilePath)
        assertNull("Changed fileHashSha256 must invalidate localThumbnailPath", hashChanged.localThumbnailPath)

        val thumbChanged = db.queueDao().getQueueWithProducts("q-thumb-changed")!!.item
        assertEquals("/staging/keep_video.mp4", thumbChanged.localFilePath)
        assertNull("Changed thumbnailTaskId must invalidate localThumbnailPath", thumbChanged.localThumbnailPath)
    }

    @Test
    fun refreshSkipsStaleDeletionPruningWhenServerTotalShiftsMidPagination() = runTest {
        // Item #100 exists in Room and shifts across page boundary when another phone deletes item #0 mid-sync
        db.queueDao().upsertQueueItem(
            sampleQueueEntity(
                id = "q-shifted-100",
                seq = 101L,
                deviceId = deviceA53,
                scheduledAt = "2026-12-05T10:00:00+07:00",
                status = "scheduled",
            ),
        )

        val engine = MockEngine { request ->
            val offset = request.url.parameters["offset"]!!.toInt()
            if (offset == 0) {
                val itemsJson = (0 until 100).joinToString(",") { idx ->
                    """
                        {
                          "id": "q-shift-$idx",
                          "sequence_number": ${idx + 1},
                          "owner_id": "owner-1",
                          "target_device_id": "$deviceA53",
                          "tiktok_url": "https://vt.tiktok.com/s$idx",
                          "video_title": "Shift $idx",
                          "video_duration_sec": 20,
                          "video_size_bytes": 512,
                          "caption_text": "",
                          "hashtags": [],
                          "is_immediate": false,
                          "scheduled_at": "2026-12-05T04:00:00Z",
                          "status": "scheduled",
                          "retry_count": 0,
                          "version": 1,
                          "products": [],
                          "created_at": "2026-12-05T03:00:00Z",
                          "updated_at": "2026-12-05T03:00:00Z"
                        }
                    """.trimIndent()
                }
                respond(
                    content = """
                        {
                          "items": [$itemsJson],
                          "total": 150,
                          "counts_by_tab": {"scheduled": 150, "processing": 0, "completed": 0, "failed": 0},
                          "server_time": "2026-12-05T03:05:00Z"
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            } else {
                // Concurrent deletion shrank total from 150 -> 149, shifting q-shifted-100 out of offset=100..149
                val itemsJson = (101 until 150).joinToString(",") { idx ->
                    """
                        {
                          "id": "q-shift-$idx",
                          "sequence_number": ${idx + 1},
                          "owner_id": "owner-1",
                          "target_device_id": "$deviceA53",
                          "tiktok_url": "https://vt.tiktok.com/s$idx",
                          "video_title": "Shift $idx",
                          "video_duration_sec": 20,
                          "video_size_bytes": 512,
                          "caption_text": "",
                          "hashtags": [],
                          "is_immediate": false,
                          "scheduled_at": "2026-12-05T04:00:00Z",
                          "status": "scheduled",
                          "retry_count": 0,
                          "version": 1,
                          "products": [],
                          "created_at": "2026-12-05T03:00:00Z",
                          "updated_at": "2026-12-05T03:00:00Z"
                        }
                    """.trimIndent()
                }
                respond(
                    content = """
                        {
                          "items": [$itemsJson],
                          "total": 149,
                          "counts_by_tab": {"scheduled": 149, "processing": 0, "completed": 0, "failed": 0},
                          "server_time": "2026-12-05T03:05:01Z"
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        }

        val repo = createRepository(engine)
        repo.refreshQueueFromServer()

        assertNotNull(
            "Shifted item must NOT be falsely pruned when server total changed mid-pagination",
            db.queueDao().getQueueWithProducts("q-shifted-100"),
        )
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
        scheduledAt = CanonicalTimestamp.normalizeToUtc(scheduledAt),
        status = status,
        version = version,
        createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
        updatedAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
    )

    private fun sampleProduct(id: String, queueId: String, order: Int) = ProductEntity(
        id = id,
        queueItemId = queueId,
        shopeeUrl = "https://s.shopee.co.id/$id",
        productName = "Produk $order",
        sortOrder = order,
        createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
    )
}
