package com.shofast.app.data.worker

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.local.ShoFastDatabase
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.domain.autopilot.AutopilotLaunchResult
import com.shofast.app.domain.autopilot.Phase6AutopilotActionBridge
import com.shofast.app.domain.permissions.DevicePermissionChecker
import com.shofast.app.domain.permissions.ShoFastPermissionType
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import com.shofast.app.testutil.LoopbackHttpResponse
import com.shofast.app.testutil.LoopbackTestHttpServer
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VideoPreDownloadWorkerTest {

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

    private class RecordingPreDownloadScheduler : PreDownloadScheduler {
        data class Trigger(val queueId: String?, val expedited: Boolean, val reason: String)

        val triggers = CopyOnWriteArrayList<Trigger>()
        var periodicEnsured = 0

        override fun enqueueImmediateSyncAndPreDownload(
            queueId: String?,
            expedited: Boolean,
            reason: String,
        ) {
            triggers.add(Trigger(queueId, expedited, reason))
        }

        override fun ensurePeriodicSyncScheduled() {
            periodicEnsured++
        }

        override fun cancelAllWork() {
            triggers.clear()
        }
    }

    private class RecordingAlarmReconciler : QueueAlarmReconciler {
        val reasons = CopyOnWriteArrayList<String>()
        override suspend fun reconcileAlarmsForCurrentDevice(reason: String) {
            reasons.add(reason)
        }
    }

    private lateinit var context: Context
    private lateinit var db: ShoFastDatabase
    private lateinit var prefs: SecurePrefsManager
    private lateinit var mediaStoreHelper: MediaStoreHelper

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val deviceA53 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val deviceA54 = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val deviceToken = "shofast_predownload_test_token_0123456789abcdef"

    @Before
    fun setUp() {
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        prefs = SecurePrefsManager(aead, MapBackend(), ServerUrlValidator())
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, ShoFastDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        mediaStoreHelper = MediaStoreHelper(context)
        mediaStoreHelper.getStagingVideoDirectory().listFiles()?.forEach { it.delete() }
        mediaStoreHelper.getStagingThumbnailDirectory().listFiles()?.forEach { it.delete() }
    }

    @After
    fun tearDown() {
        db.close()
        mediaStoreHelper.getStagingVideoDirectory().listFiles()?.forEach { it.delete() }
        mediaStoreHelper.getStagingThumbnailDirectory().listFiles()?.forEach { it.delete() }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun buildApiClient(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): ShoFastApiClient {
        val http = HttpClient(MockEngine) {
            engine { addHandler(handler) }
            install(ContentNegotiation) { json(json) }
            install(HttpTimeout)
        }
        return ShoFastApiClient(http, prefs, ServerUrlValidator())
    }

    private fun buildRepository(apiClient: ShoFastApiClient): ShoFastRepository =
        ShoFastRepository(
            apiClient = apiClient,
            queueDao = db.queueDao(),
            deviceSettingsDao = db.deviceSettingsDao(),
            logDao = db.logDao(),
            pendingSyncDao = db.pendingSyncDao(),
            securePrefs = prefs,
            localRescheduler = LocalRandomRescheduler(),
            json = json,
        )

    private fun sampleQueueEntity(
        id: String,
        sequenceNumber: Long,
        targetDeviceId: String,
        backendTaskId: String,
        fileHashSha256: String?,
        status: String = "scheduled",
        localFilePath: String? = null,
        version: Int = 1,
    ): QueueEntity = QueueEntity(
        id = id,
        sequenceNumber = sequenceNumber,
        ownerId = "owner-1",
        targetDeviceId = targetDeviceId,
        tiktokUrl = "https://www.tiktok.com/@creator/video/740000000000$sequenceNumber",
        videoTitle = "Video Test #$sequenceNumber",
        thumbnailTaskId = backendTaskId,
        thumbnailUrl = "/api/v1/thumbnails/$backendTaskId",
        backendTaskId = backendTaskId,
        processedDownloadUrl = "/api/v1/videos/download/$backendTaskId",
        localFilePath = localFilePath,
        fileHashSha256 = fileHashSha256,
        scheduledAt = CanonicalTimestamp.normalizeToUtc("2026-12-20T10:00:00+07:00"),
        status = status,
        version = version,
        createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-16T08:00:00+07:00"),
        updatedAt = CanonicalTimestamp.normalizeToUtc("2026-12-16T08:00:00+07:00"),
    )

    @Test
    fun downloadsOnlyCurrentDeviceVerifiesSha256PatchesReadyOnceAndDeletesServerCache() = runBlocking {
        val videoBytes = ByteArray(128 * 1024) { idx -> (idx % 251).toByte() }
        val videoSha = sha256(videoBytes)
        val thumbBytes = "FAKE_WEBP_THUMB_BYTES".toByteArray()

        val requestedMediaPaths = CopyOnWriteArrayList<String>()
        val seenAuthHeaders = CopyOnWriteArrayList<String>()

        LoopbackTestHttpServer { req ->
            requestedMediaPaths.add(req.path)
            req.headers["authorization"]?.let { seenAuthHeaders.add(it) }
            when (req.path) {
                "/api/v1/videos/download/task_a53_0000000001" -> LoopbackHttpResponse(
                    statusCode = 200,
                    headers = mapOf("Content-Type" to "video/mp4"),
                    body = videoBytes,
                )

                "/api/v1/thumbnails/task_a53_0000000001" -> LoopbackHttpResponse(
                    statusCode = 200,
                    headers = mapOf("Content-Type" to "image/webp"),
                    body = thumbBytes,
                )

                else -> LoopbackHttpResponse(statusCode = 404, reason = "Not Found")
            }
        }.use { mediaServer ->
            prefs.savePairingConfig(
                serverBaseUrl = mediaServer.baseUrl,
                deviceToken = deviceToken,
                deviceId = deviceA53,
                deviceName = "Samsung A53",
                shopeeAccountLabel = "Akun 1",
            )

            val itemA53 = sampleQueueEntity(
                id = "q-a53-1",
                sequenceNumber = 1L,
                targetDeviceId = deviceA53,
                backendTaskId = "task_a53_0000000001",
                fileHashSha256 = videoSha,
            )
            val itemA54 = sampleQueueEntity(
                id = "q-a54-2",
                sequenceNumber = 2L,
                targetDeviceId = deviceA54,
                backendTaskId = "task_a54_0000000002",
                fileHashSha256 = videoSha,
            )
            db.queueDao().upsertQueueItems(listOf(itemA53, itemA54))

            val patchedStatuses = CopyOnWriteArrayList<String>()
            val deletedCacheTasks = CopyOnWriteArrayList<String>()

            val apiClient = buildApiClient { req ->
                when {
                    req.url.encodedPath == "/api/v1/devices" -> respond(
                        content = """{"items":[]}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )

                    req.url.encodedPath == "/api/v1/devices/me" -> respond(
                        content = """{"detail":"skip"}""",
                        status = HttpStatusCode.InternalServerError,
                    )

                    req.url.encodedPath == "/api/v1/queue" && req.method == HttpMethod.Get -> respond(
                        content = """{"items":[],"total":0,"counts_by_tab":{"scheduled":0,"processing":0,"completed":0,"failed":0},"server_time":"2026-12-16T08:00:00Z"}""",
                        status = HttpStatusCode.InternalServerError, // keep pre-seeded Room items
                    )

                    req.url.encodedPath == "/api/v1/queue/q-a53-1/status" && req.method == HttpMethod.Patch -> {
                        val bodyText = (req.body as TextContent).text
                        val statusSent = json.parseToJsonElement(bodyText).jsonObject["status"]!!.jsonPrimitive.content
                        patchedStatuses.add(statusSent)
                        respond(
                            content = """
                                {
                                  "id": "q-a53-1",
                                  "sequence_number": 1,
                                  "owner_id": "owner-1",
                                  "target_device_id": "$deviceA53",
                                  "tiktok_url": "https://www.tiktok.com/@creator/video/7400000000001",
                                  "video_title": "Video Test #1",
                                  "video_duration_sec": 15,
                                  "video_size_bytes": ${videoBytes.size},
                                  "backend_task_id": "task_a53_0000000001",
                                  "file_hash_sha256": "$videoSha",
                                  "caption_text": "",
                                  "hashtags": [],
                                  "is_immediate": false,
                                  "scheduled_at": "2026-12-20T03:00:00Z",
                                  "status": "ready",
                                  "retry_count": 0,
                                  "version": 2,
                                  "products": [],
                                  "created_at": "2026-12-16T01:00:00Z",
                                  "updated_at": "2026-12-16T01:05:00Z"
                                }
                            """.trimIndent(),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }

                    req.url.encodedPath.startsWith("/api/v1/videos/cache/") && req.method == HttpMethod.Delete -> {
                        deletedCacheTasks.add(req.url.encodedPath.substringAfterLast('/'))
                        respond(content = "", status = HttpStatusCode.NoContent)
                    }

                    else -> respond(content = "{}", status = HttpStatusCode.OK)
                }
            }

            val reconciler = RecordingAlarmReconciler()
            val coordinator = VideoPreDownloadCoordinator(
                repository = buildRepository(apiClient),
                apiClient = apiClient,
                queueDao = db.queueDao(),
                securePrefs = prefs,
                mediaStoreHelper = mediaStoreHelper,
                downloadClient = OkHttpMediaDownloadClient(prefs),
                alarmReconciler = reconciler,
            )

            val outcome = coordinator.runSyncAndPreDownload(triggerReason = "unit_test")
            assertTrue("Expected Completed but got $outcome", outcome is PreDownloadRunOutcome.Completed)
            val summary = (outcome as PreDownloadRunOutcome.Completed).summary
            assertEquals(1, summary.downloadedCount)
            assertTrue(summary.failedQueueIds.isEmpty())

            // Device isolation: A54 video was NEVER requested
            assertTrue(requestedMediaPaths.contains("/api/v1/videos/download/task_a53_0000000001"))
            assertTrue(requestedMediaPaths.contains("/api/v1/thumbnails/task_a53_0000000001"))
            assertFalse(requestedMediaPaths.any { it.contains("task_a54") })

            // Bearer auth was sent to ShoFast origin
            assertTrue(seenAuthHeaders.all { it == "Bearer $deviceToken" })

            // 'downloading' kept local-only; ONLY 'ready' PATCHed once to server
            assertEquals(listOf("ready"), patchedStatuses)
            assertEquals(listOf("task_a53_0000000001"), deletedCacheTasks)
            assertEquals(1, reconciler.reasons.size)

            val savedA53 = db.queueDao().getQueueWithProducts("q-a53-1")!!.item
            assertEquals("ready", savedA53.status)
            assertEquals(2, savedA53.version)
            assertNotNull(savedA53.localFilePath)
            assertTrue(File(savedA53.localFilePath!!).exists())
            assertArrayEquals(videoBytes, File(savedA53.localFilePath!!).readBytes())
            assertNotNull(savedA53.localThumbnailPath)
            assertArrayEquals(thumbBytes, File(savedA53.localThumbnailPath!!).readBytes())

            // A54 item remains untouched in Room
            val savedA54 = db.queueDao().getQueueWithProducts("q-a54-2")!!.item
            assertEquals("scheduled", savedA54.status)
            assertEquals(null, savedA54.localFilePath)
        }
    }

    @Test
    fun rejectsCorruptedSha256DeletesPartKeepsScheduledAndRequestsRetry() = runBlocking {
        val corruptedBytes = "CORRUPTED_TRUNCATED_BYTES".toByteArray()
        val expectedSha = sha256("REAL_UNCORRUPTED_VIDEO_BYTES".toByteArray())

        LoopbackTestHttpServer { req ->
            when (req.path) {
                "/api/v1/videos/download/task_bad_0000000001" -> LoopbackHttpResponse(
                    statusCode = 200,
                    headers = mapOf("Content-Type" to "video/mp4"),
                    body = corruptedBytes,
                )

                else -> LoopbackHttpResponse(statusCode = 404, reason = "Not Found")
            }
        }.use { mediaServer ->
            prefs.savePairingConfig(
                serverBaseUrl = mediaServer.baseUrl,
                deviceToken = deviceToken,
                deviceId = deviceA53,
                deviceName = "Samsung A53",
                shopeeAccountLabel = "Akun 1",
            )

            db.queueDao().upsertQueueItem(
                sampleQueueEntity(
                    id = "q-corrupt-1",
                    sequenceNumber = 5L,
                    targetDeviceId = deviceA53,
                    backendTaskId = "task_bad_0000000001",
                    fileHashSha256 = expectedSha,
                ),
            )

            var statusPatched = false
            var cacheDeleted = false
            val apiClient = buildApiClient { req ->
                if (req.url.encodedPath.endsWith("/status")) statusPatched = true
                if (req.url.encodedPath.contains("/videos/cache/")) cacheDeleted = true
                respond(content = "{}", status = HttpStatusCode.InternalServerError)
            }

            val coordinator = VideoPreDownloadCoordinator(
                repository = buildRepository(apiClient),
                apiClient = apiClient,
                queueDao = db.queueDao(),
                securePrefs = prefs,
                mediaStoreHelper = mediaStoreHelper,
                downloadClient = OkHttpMediaDownloadClient(prefs),
                alarmReconciler = RecordingAlarmReconciler(),
            )

            val outcome = coordinator.runSyncAndPreDownload(attemptNumber = 0, maxAttempts = 5)
            assertTrue("Expected RetryNeeded on SHA-256 mismatch", outcome is PreDownloadRunOutcome.RetryNeeded)
            assertFalse("Server status must NOT be patched on corrupt SHA-256", statusPatched)
            assertFalse("Server cache must NOT be deleted on corrupt SHA-256", cacheDeleted)

            assertFalse(mediaStoreHelper.resolveStagingPartFile("q-corrupt-1").exists())
            assertFalse(mediaStoreHelper.resolveStagingVideoFile("q-corrupt-1").exists())

            val item = db.queueDao().getQueueWithProducts("q-corrupt-1")!!.item
            assertEquals("scheduled", item.status)

            val logs = db.logDao().observeRecentLogs(10).first()
            assertTrue(logs.any { it.stepName == VideoPreDownloadCoordinator.STEP_PRE_DOWNLOAD_SHA256_MISMATCH && it.status == "warning" })
        }
    }

    @Test
    fun resumesInterruptedDownloadUsingHttpRange206AndVerifiesFullSha256() = runBlocking {
        val fullVideo = ByteArray(100_000) { idx -> ((idx * 7) % 256).toByte() }
        val splitPoint = 40_000
        val expectedSha = sha256(fullVideo)
        val seenRangeHeaders = CopyOnWriteArrayList<String>()

        LoopbackTestHttpServer { req ->
            when (req.path) {
                "/api/v1/videos/download/task_rng_0000000001" -> {
                    val range = req.headers["range"]
                    if (range != null) seenRangeHeaders.add(range)
                    if (range == "bytes=$splitPoint-") {
                        val remaining = fullVideo.copyOfRange(splitPoint, fullVideo.size)
                        LoopbackHttpResponse(
                            statusCode = 206,
                            reason = "Partial Content",
                            headers = mapOf(
                                "Content-Type" to "video/mp4",
                                "Content-Range" to "bytes $splitPoint-${fullVideo.size - 1}/${fullVideo.size}",
                            ),
                            body = remaining,
                        )
                    } else {
                        LoopbackHttpResponse(statusCode = 400, reason = "Expected Range header")
                    }
                }

                else -> LoopbackHttpResponse(statusCode = 404, reason = "Not Found")
            }
        }.use { mediaServer ->
            prefs.savePairingConfig(
                serverBaseUrl = mediaServer.baseUrl,
                deviceToken = deviceToken,
                deviceId = deviceA53,
                deviceName = "Samsung A53",
                shopeeAccountLabel = "Akun 1",
            )

            // Pre-seed interrupted .part file
            mediaStoreHelper.resolveStagingPartFile("q-range-1")
                .writeBytes(fullVideo.copyOfRange(0, splitPoint))

            db.queueDao().upsertQueueItem(
                sampleQueueEntity(
                    id = "q-range-1",
                    sequenceNumber = 7L,
                    targetDeviceId = deviceA53,
                    backendTaskId = "task_rng_0000000001",
                    fileHashSha256 = expectedSha,
                ),
            )

            val apiClient = buildApiClient { req ->
                when {
                    req.url.encodedPath.endsWith("/status") -> respond(
                        content = """
                            {
                              "id": "q-range-1",
                              "sequence_number": 7,
                              "owner_id": "owner-1",
                              "target_device_id": "$deviceA53",
                              "tiktok_url": "https://www.tiktok.com/@creator/video/7400000000007",
                              "video_title": "Video Test #7",
                              "video_duration_sec": 12,
                              "video_size_bytes": ${fullVideo.size},
                              "backend_task_id": "task_rng_0000000001",
                              "file_hash_sha256": "$expectedSha",
                              "caption_text": "",
                              "hashtags": [],
                              "is_immediate": false,
                              "scheduled_at": "2026-12-20T03:00:00Z",
                              "status": "ready",
                              "retry_count": 0,
                              "version": 2,
                              "products": [],
                              "created_at": "2026-12-16T01:00:00Z",
                              "updated_at": "2026-12-16T01:05:00Z"
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )

                    req.url.encodedPath.contains("/videos/cache/") -> respond("", HttpStatusCode.NoContent)
                    else -> respond("{}", HttpStatusCode.InternalServerError)
                }
            }

            val coordinator = VideoPreDownloadCoordinator(
                repository = buildRepository(apiClient),
                apiClient = apiClient,
                queueDao = db.queueDao(),
                securePrefs = prefs,
                mediaStoreHelper = mediaStoreHelper,
                downloadClient = OkHttpMediaDownloadClient(prefs),
                alarmReconciler = RecordingAlarmReconciler(),
            )

            val outcome = coordinator.runSyncAndPreDownload()
            assertTrue("Expected Completed after Range resume, got $outcome", outcome is PreDownloadRunOutcome.Completed)
            assertEquals(listOf("bytes=$splitPoint-"), seenRangeHeaders)

            val staging = mediaStoreHelper.resolveStagingVideoFile("q-range-1")
            assertTrue(staging.exists())
            assertArrayEquals(fullVideo, staging.readBytes())
            assertEquals("ready", db.queueDao().getQueueWithProducts("q-range-1")!!.item.status)
        }
    }

    @Test
    fun retryExhaustionKeepsStatusScheduledAndRecordsWarningLog() = runBlocking {
        LoopbackTestHttpServer {
            LoopbackHttpResponse(statusCode = 503, reason = "Service Unavailable")
        }.use { mediaServer ->
            prefs.savePairingConfig(
                serverBaseUrl = mediaServer.baseUrl,
                deviceToken = deviceToken,
                deviceId = deviceA53,
                deviceName = "Samsung A53",
                shopeeAccountLabel = "Akun 1",
            )

            db.queueDao().upsertQueueItem(
                sampleQueueEntity(
                    id = "q-exhaust-1",
                    sequenceNumber = 9L,
                    targetDeviceId = deviceA53,
                    backendTaskId = "task_exh_0000000001",
                    fileHashSha256 = "a".repeat(64),
                ),
            )

            val apiClient = buildApiClient {
                respond(content = "{}", status = HttpStatusCode.ServiceUnavailable)
            }

            val coordinator = VideoPreDownloadCoordinator(
                repository = buildRepository(apiClient),
                apiClient = apiClient,
                queueDao = db.queueDao(),
                securePrefs = prefs,
                mediaStoreHelper = mediaStoreHelper,
                downloadClient = OkHttpMediaDownloadClient(prefs),
                alarmReconciler = RecordingAlarmReconciler(),
            )

            // 5th attempt (0-indexed attemptNumber = 4)
            val outcome = coordinator.runSyncAndPreDownload(attemptNumber = 4, maxAttempts = 5)
            assertTrue("Expected RetriesExhausted on 5th attempt", outcome is PreDownloadRunOutcome.RetriesExhausted)

            val item = db.queueDao().getQueueWithProducts("q-exhaust-1")!!.item
            assertEquals("Exhausted item must remain 'scheduled' for next sync cycle", "scheduled", item.status)

            val logs = db.logDao().observeRecentLogs(10).first()
            assertTrue(logs.any { it.stepName == VideoPreDownloadCoordinator.STEP_PRE_DOWNLOAD_RETRY_EXHAUSTED && it.status == "warning" })
        }
    }

    @Test
    fun fallbackRedownloadsWhenReadyItemLocalMp4IsMissingOnDisk() = runBlocking {
        val videoBytes = "FALLBACK_REFETCHED_MP4".toByteArray()
        val videoSha = sha256(videoBytes)

        LoopbackTestHttpServer { req ->
            when (req.path) {
                "/api/v1/videos/download/task_fbk_0000000001" -> LoopbackHttpResponse(
                    statusCode = 200,
                    headers = mapOf("Content-Type" to "video/mp4"),
                    body = videoBytes,
                )

                else -> LoopbackHttpResponse(statusCode = 404, reason = "Not Found")
            }
        }.use { mediaServer ->
            prefs.savePairingConfig(
                serverBaseUrl = mediaServer.baseUrl,
                deviceToken = deviceToken,
                deviceId = deviceA53,
                deviceName = "Samsung A53",
                shopeeAccountLabel = "Akun 1",
            )

            // Item says 'ready' with a path whose file no longer exists on disk
            val missingPath = mediaStoreHelper.resolveStagingVideoFile("q-missing-1").absolutePath
            db.queueDao().upsertQueueItem(
                sampleQueueEntity(
                    id = "q-missing-1",
                    sequenceNumber = 11L,
                    targetDeviceId = deviceA53,
                    backendTaskId = "task_fbk_0000000001",
                    fileHashSha256 = videoSha,
                    status = "ready",
                    localFilePath = missingPath,
                ),
            )

            val apiClient = buildApiClient { req ->
                when {
                    req.url.encodedPath.endsWith("/status") -> respond(
                        content = """
                            {
                              "id": "q-missing-1",
                              "sequence_number": 11,
                              "owner_id": "owner-1",
                              "target_device_id": "$deviceA53",
                              "tiktok_url": "https://www.tiktok.com/@creator/video/7400000000011",
                              "video_title": "Video Test #11",
                              "video_duration_sec": 10,
                              "video_size_bytes": ${videoBytes.size},
                              "backend_task_id": "task_fbk_0000000001",
                              "file_hash_sha256": "$videoSha",
                              "caption_text": "",
                              "hashtags": [],
                              "is_immediate": false,
                              "scheduled_at": "2026-12-20T03:00:00Z",
                              "status": "ready",
                              "retry_count": 0,
                              "version": 2,
                              "products": [],
                              "created_at": "2026-12-16T01:00:00Z",
                              "updated_at": "2026-12-16T01:05:00Z"
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )

                    req.url.encodedPath.contains("/videos/cache/") -> respond("", HttpStatusCode.NoContent)
                    else -> respond("{}", HttpStatusCode.InternalServerError)
                }
            }

            val coordinator = VideoPreDownloadCoordinator(
                repository = buildRepository(apiClient),
                apiClient = apiClient,
                queueDao = db.queueDao(),
                securePrefs = prefs,
                mediaStoreHelper = mediaStoreHelper,
                downloadClient = OkHttpMediaDownloadClient(prefs),
                alarmReconciler = RecordingAlarmReconciler(),
            )

            val outcome = coordinator.runSyncAndPreDownload()
            assertTrue(outcome is PreDownloadRunOutcome.Completed)
            assertEquals(1, (outcome as PreDownloadRunOutcome.Completed).summary.downloadedCount)
            assertTrue(File(missingPath).exists())
            assertArrayEquals(videoBytes, File(missingPath).readBytes())
        }
    }

    @Test
    fun foregroundSseTriggersPreDownloadOnQueueCreatedEvent() = runTest {
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.20:8000",
            deviceToken = deviceToken,
            deviceId = deviceA54,
            deviceName = "Samsung A54",
            shopeeAccountLabel = "Akun 2",
        )

        val sseBody = buildString {
            append("id: evt-101\n")
            append("event: queue.created\n")
            append("data: {\"queue_item_id\":\"q-for-a54\",\"target_device_id\":\"$deviceA54\"}\n\n")
        }
        val apiClient = buildApiClient { req ->
            if (req.url.encodedPath == "/api/v1/events/stream") {
                respond(
                    content = sseBody,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
                )
            } else {
                respond("{}", HttpStatusCode.OK)
            }
        }
        val scheduler = RecordingPreDownloadScheduler()
        val manager = ForegroundSseSyncManager(
            apiClient = apiClient,
            repository = buildRepository(apiClient),
            securePrefs = prefs,
            preDownloadScheduler = scheduler,
        )

        manager.collectStreamForDevice(deviceId = deviceA54, debounceMs = 0L, reconnect = false)

        assertTrue(scheduler.periodicEnsured >= 1)
        assertEquals(1, scheduler.triggers.size)
        assertEquals("sse_queue.created", scheduler.triggers.first().reason)
    }

    @Test
    fun manualRunWithMissingLocalMp4EnqueuesExpeditedPreDownloadAfterPermissionCheck() {
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.20:8000",
            deviceToken = deviceToken,
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        val scheduler = RecordingPreDownloadScheduler()
        val item = sampleQueueEntity(
            id = "q-manual-1",
            sequenceNumber = 3L,
            targetDeviceId = deviceA53,
            backendTaskId = "task_man_0000000001",
            fileHashSha256 = "b".repeat(64),
            localFilePath = null,
        )

        // 1. Missing ACCESSIBILITY + OVERLAY still returns MissingPermissions (Phase 5 parity)
        val defaultBridge = Phase6AutopilotActionBridge(
            permissionChecker = DevicePermissionChecker(),
            securePrefs = prefs,
            preDownloadScheduler = scheduler,
            mediaStoreHelper = mediaStoreHelper,
        )
        val blockedResult = defaultBridge.requestManualExecution(context, item) { false }
        assertTrue(blockedResult is AutopilotLaunchResult.MissingPermissions)
        assertTrue(
            (blockedResult as AutopilotLaunchResult.MissingPermissions).missing.containsAll(
                listOf(ShoFastPermissionType.ACCESSIBILITY, ShoFastPermissionType.OVERLAY),
            ),
        )
        assertTrue("Should not enqueue download before permissions are satisfied", scheduler.triggers.isEmpty())

        // 2. When permissions are granted and local MP4 is missing -> expedited download triggered!
        val grantedChecker = object : DevicePermissionChecker() {
            override fun inspect(context: Context) = com.shofast.app.domain.permissions.DevicePermissionEvaluator.evaluate(
                com.shofast.app.domain.permissions.PermissionHealthSnapshot(
                    accessibilityGranted = true,
                    overlayGranted = true,
                    exactAlarmGranted = true,
                    batteryUnrestrictedGranted = true,
                    notificationsGranted = true,
                    sdkInt = 34,
                    manufacturer = "samsung",
                ),
            )
        }
        val grantedBridge = Phase6AutopilotActionBridge(
            permissionChecker = grantedChecker,
            securePrefs = prefs,
            preDownloadScheduler = scheduler,
            mediaStoreHelper = mediaStoreHelper,
        )
        val pendingResult = grantedBridge.requestManualExecution(context, item) { false }
        assertTrue(pendingResult is AutopilotLaunchResult.PendingLocalMedia)
        assertEquals(1, scheduler.triggers.size)
        assertEquals("q-manual-1", scheduler.triggers.first().queueId)
        assertTrue(scheduler.triggers.first().expedited)
    }
}
