package com.shofast.app.data.worker

import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import com.shofast.app.R
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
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
import com.shofast.app.domain.autopilot.AutopilotNotificationHelper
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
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
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

    @Test
    fun recoversFromLazyRefetchSha256RotationWithoutDiscardingDownload() = runBlocking {
        val oldSha = sha256("OLD_EXPIRED_FFMPEG_BYTES".toByteArray())
        val refetchedBytes = "NEW_LAZY_REFETCHED_FFMPEG_MP4_BYTES".toByteArray()
        val newSha = sha256(refetchedBytes)

        LoopbackTestHttpServer { req ->
            when (req.path) {
                "/api/v1/videos/download/task_lazy_00000001" -> LoopbackHttpResponse(
                    statusCode = 200,
                    headers = mapOf("Content-Type" to "video/mp4"),
                    body = refetchedBytes,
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
                    id = "q-lazy-1",
                    sequenceNumber = 21L,
                    targetDeviceId = deviceA53,
                    backendTaskId = "task_lazy_00000001",
                    fileHashSha256 = oldSha,
                ),
            )

            val patchedVersions = CopyOnWriteArrayList<Int>()
            val apiClient = buildApiClient { req ->
                when {
                    req.url.encodedPath == "/api/v1/queue/q-lazy-1" && req.method == HttpMethod.Get -> respond(
                        content = """
                            {
                              "id": "q-lazy-1",
                              "sequence_number": 21,
                              "owner_id": "owner-1",
                              "target_device_id": "$deviceA53",
                              "tiktok_url": "https://www.tiktok.com/@creator/video/74000000000021",
                              "video_title": "Video Test #21",
                              "video_duration_sec": 12,
                              "video_size_bytes": ${refetchedBytes.size},
                              "backend_task_id": "task_lazy_00000001",
                              "file_hash_sha256": "$newSha",
                              "caption_text": "",
                              "hashtags": [],
                              "is_immediate": false,
                              "scheduled_at": "2026-12-20T03:00:00Z",
                              "status": "scheduled",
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

                    req.url.encodedPath == "/api/v1/queue/q-lazy-1/status" && req.method == HttpMethod.Patch -> {
                        val bodyText = (req.body as TextContent).text
                        val ver = json.parseToJsonElement(bodyText).jsonObject["expected_version"]!!.jsonPrimitive.content.toInt()
                        patchedVersions.add(ver)
                        respond(
                            content = """
                                {
                                  "id": "q-lazy-1",
                                  "sequence_number": 21,
                                  "owner_id": "owner-1",
                                  "target_device_id": "$deviceA53",
                                  "tiktok_url": "https://www.tiktok.com/@creator/video/74000000000021",
                                  "video_title": "Video Test #21",
                                  "video_duration_sec": 12,
                                  "video_size_bytes": ${refetchedBytes.size},
                                  "backend_task_id": "task_lazy_00000001",
                                  "file_hash_sha256": "$newSha",
                                  "caption_text": "",
                                  "hashtags": [],
                                  "is_immediate": false,
                                  "scheduled_at": "2026-12-20T03:00:00Z",
                                  "status": "ready",
                                  "retry_count": 0,
                                  "version": 3,
                                  "products": [],
                                  "created_at": "2026-12-16T01:00:00Z",
                                  "updated_at": "2026-12-16T01:06:00Z"
                                }
                            """.trimIndent(),
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }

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
            assertTrue("Lazy re-fetch hash rotation should succeed immediately, got $outcome", outcome is PreDownloadRunOutcome.Completed)
            assertEquals(1, (outcome as PreDownloadRunOutcome.Completed).summary.downloadedCount)
            assertEquals(listOf(2), patchedVersions)

            val saved = db.queueDao().getQueueWithProducts("q-lazy-1")!!.item
            assertEquals("ready", saved.status)
            assertEquals(newSha, saved.fileHashSha256)
            assertEquals(3, saved.version)
            assertArrayEquals(refetchedBytes, File(saved.localFilePath!!).readBytes())

            // Zero false SHA-256 mismatch warning logs recorded
            val logs = db.logDao().observeRecentLogs(10).first()
            assertFalse(logs.any { it.stepName == VideoPreDownloadCoordinator.STEP_PRE_DOWNLOAD_SHA256_MISMATCH })
        }
    }

    @Test
    fun abortsCleanlyWithoutOrphanWhenItemDeletedOrEditedMidDownload() = runBlocking {
        val videoBytes = "MID_DOWNLOAD_CONCURRENT_EDIT".toByteArray()
        val videoSha = sha256(videoBytes)

        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.30:8000",
            deviceToken = deviceToken,
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )

        db.queueDao().upsertQueueItems(
            listOf(
                sampleQueueEntity("q-del-mid", 30L, deviceA53, "task_del_00000001", videoSha),
                sampleQueueEntity("q-edit-mid", 31L, deviceA53, "task_edit_00000001", videoSha),
            ),
        )

        var patchCalls = 0
        val apiClient = buildApiClient { req ->
            if (req.url.encodedPath.endsWith("/status")) patchCalls++
            respond("{}", HttpStatusCode.InternalServerError)
        }

        // Custom download client that simulates concurrent delete/edit right while bytes are streaming
        val mutatingDownloadClient = object : MediaDownloadClient {
            override suspend fun downloadFileResumable(
                url: String,
                targetPartFile: File,
                allowRangeResume: Boolean,
            ): MediaDownloadOutcome {
                targetPartFile.parentFile?.mkdirs()
                targetPartFile.writeBytes(videoBytes)
                if (url.contains("task_del_00000001")) {
                    db.queueDao().deleteQueueItem("q-del-mid")
                } else if (url.contains("task_edit_00000001")) {
                    val edited = db.queueDao().getQueueWithProducts("q-edit-mid")!!.item.copy(
                        backendTaskId = "task_edit_NEW_0002",
                        status = "scheduled",
                    )
                    db.queueDao().upsertQueueItem(edited)
                }
                return MediaDownloadOutcome.Success(videoBytes.size.toLong(), "video/mp4", 0L)
            }
        }

        val coordinator = VideoPreDownloadCoordinator(
            repository = buildRepository(apiClient),
            apiClient = apiClient,
            queueDao = db.queueDao(),
            securePrefs = prefs,
            mediaStoreHelper = mediaStoreHelper,
            downloadClient = mutatingDownloadClient,
            alarmReconciler = RecordingAlarmReconciler(),
        )

        val outcome = coordinator.runSyncAndPreDownload()
        assertTrue(outcome is PreDownloadRunOutcome.Completed)
        assertEquals(0, (outcome as PreDownloadRunOutcome.Completed).summary.downloadedCount)
        assertEquals(0, patchCalls)
        assertFalse(mediaStoreHelper.resolveStagingVideoFile("q-del-mid").exists())
        assertFalse(mediaStoreHelper.resolveStagingPartFile("q-del-mid").exists())
        assertFalse(mediaStoreHelper.resolveStagingVideoFile("q-edit-mid").exists())
        assertFalse(mediaStoreHelper.resolveStagingPartFile("q-edit-mid").exists())
        assertEquals("scheduled", db.queueDao().getQueueWithProducts("q-edit-mid")!!.item.status)
        assertTrue(db.pendingSyncDao().getPendingBatch(10).isEmpty())
    }

    @Test
    fun permanent404StatusPatchDoesNotPoisonPendingSyncQueue() = runBlocking {
        val videoBytes = "VALID_BYTES_FOR_404_PATCH".toByteArray()
        val videoSha = sha256(videoBytes)

        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.31:8000",
            deviceToken = deviceToken,
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        db.queueDao().upsertQueueItem(
            sampleQueueEntity("q-404-patch", 32L, deviceA53, "task_404_00000001", videoSha),
        )

        val apiClient = buildApiClient { req ->
            when {
                req.url.encodedPath == "/api/v1/queue/q-404-patch/status" -> respond(
                    content = """{"error":{"code":"NOT_FOUND","message":"Queue item not found"}}""",
                    status = HttpStatusCode.NotFound,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> respond("{}", HttpStatusCode.InternalServerError)
            }
        }
        val fakeDownloader = object : MediaDownloadClient {
            override suspend fun downloadFileResumable(url: String, targetPartFile: File, allowRangeResume: Boolean): MediaDownloadOutcome {
                targetPartFile.parentFile?.mkdirs()
                targetPartFile.writeBytes(videoBytes)
                return MediaDownloadOutcome.Success(videoBytes.size.toLong(), "video/mp4", 0L)
            }
        }

        val coordinator = VideoPreDownloadCoordinator(
            repository = buildRepository(apiClient),
            apiClient = apiClient,
            queueDao = db.queueDao(),
            securePrefs = prefs,
            mediaStoreHelper = mediaStoreHelper,
            downloadClient = fakeDownloader,
            alarmReconciler = RecordingAlarmReconciler(),
        )

        coordinator.runSyncAndPreDownload()
        assertTrue(
            "Permanent 404 on PATCH /status must NOT enqueue PendingSyncEntity",
            db.pendingSyncDao().getPendingBatch(10).isEmpty(),
        )
    }

    @Test
    fun mediaDownloadClientRecoversFromHttp416AndRejectsCrossOriginUrl() = runBlocking {
        val fullBytes = "RECOVERED_AFTER_416_BYTES".toByteArray()
        var rangeRequests = 0
        var fullRequests = 0

        LoopbackTestHttpServer { req ->
            val range = req.headers["range"]
            if (range != null) {
                rangeRequests++
                LoopbackHttpResponse(
                    statusCode = 416,
                    reason = "Range Not Satisfiable",
                    headers = mapOf("Content-Range" to "bytes */${fullBytes.size}"),
                )
            } else {
                fullRequests++
                LoopbackHttpResponse(
                    statusCode = 200,
                    headers = mapOf("Content-Type" to "video/mp4"),
                    body = fullBytes,
                )
            }
        }.use { server ->
            prefs.savePairingConfig(
                serverBaseUrl = server.baseUrl,
                deviceToken = deviceToken,
                deviceId = deviceA53,
                deviceName = "Samsung A53",
                shopeeAccountLabel = "Akun 1",
            )
            val client = OkHttpMediaDownloadClient(prefs)

            // 1. Oversized stale .part triggers 416 -> client wipes .part and restarts clean from 0
            val partFile = mediaStoreHelper.resolveStagingPartFile("q-416-test").apply {
                writeBytes(ByteArray(fullBytes.size + 500) { 0x55 })
            }
            val result = client.downloadFileResumable(
                url = "${server.baseUrl}/api/v1/videos/download/task_416_00000001",
                targetPartFile = partFile,
                allowRangeResume = true,
            )
            assertTrue("Expected 416 recovery success, got $result", result is MediaDownloadOutcome.Success)
            assertEquals(1, rangeRequests)
            assertEquals(1, fullRequests)
            assertArrayEquals(fullBytes, partFile.readBytes())

            // 2. Cross-origin URL must be rejected before sending any request / Bearer token
            val evilResult = client.downloadFileResumable(
                url = "https://evil.example.com/api/v1/videos/download/task_416_00000001",
                targetPartFile = partFile,
                allowRangeResume = false,
            )
            assertTrue(evilResult is MediaDownloadOutcome.TransientFailure)
        }
    }

    @Test
    fun postSyncSweepRemovesOrphanedStagingFilesForRemotelyDeletedItems() = runBlocking {
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.32:8000",
            deviceToken = deviceToken,
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )

        // Orphan staging MP4 whose queue item no longer exists on server
        val orphanFile = mediaStoreHelper.resolveStagingVideoFile("q-remote-deleted").apply {
            writeBytes("ORPHAN_STAGING_MP4".toByteArray())
        }
        val apiClient = buildApiClient { req ->
            when {
                req.url.encodedPath == "/api/v1/devices" -> respond(
                    content = """{"items":[]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                req.url.encodedPath == "/api/v1/queue" -> respond(
                    content = """{"items":[],"total":0,"counts_by_tab":{"scheduled":0,"processing":0,"completed":0,"failed":0},"server_time":"2026-12-16T08:00:00Z"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> respond("{}", HttpStatusCode.OK)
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
        assertFalse("Orphan staging MP4 must be swept after online sync", orphanFile.exists())
    }

    @Test
    fun foregroundSseReconnectsWhenServerUrlChangesForSameDeviceId() = runBlocking {
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.40:8000",
            deviceToken = deviceToken,
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )

        val connectedHosts = CopyOnWriteArrayList<String>()
        val apiClient = buildApiClient { req ->
            if (req.url.encodedPath == "/api/v1/events/stream") {
                connectedHosts.add(req.url.host)
                respond(
                    content = "id: e1\nevent: queue.updated\ndata: {\"queue_item_id\":\"q1\"}\n\n",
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

        val collector = async {
            manager.collectWhileActive(debounceMs = 0L, reconnect = false)
        }
        repeat(30) {
            if (connectedHosts.contains("192.168.1.40")) return@repeat
            delay(20L)
        }
        assertTrue("Initial SSE connection expected", connectedHosts.contains("192.168.1.40"))

        // Migrate Server URL while keeping the EXACT SAME deviceId
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.99:8000",
            deviceToken = deviceToken,
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        repeat(30) {
            if (connectedHosts.contains("192.168.1.99")) return@repeat
            delay(20L)
        }
        collector.cancel()

        assertTrue(
            "SSE listener must reconnect to new server host even when deviceId did not change",
            connectedHosts.contains("192.168.1.99"),
        )
    }

    @Test
    fun notifyImmediatePostPersistedEnqueuesPreDownloadOnceWithoutDuplicateReplace() {
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.20:8000",
            deviceToken = deviceToken,
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        val scheduler = RecordingPreDownloadScheduler()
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
        val bridge = Phase6AutopilotActionBridge(
            permissionChecker = grantedChecker,
            securePrefs = prefs,
            preDownloadScheduler = scheduler,
            mediaStoreHelper = mediaStoreHelper,
        )
        val item = sampleQueueEntity(
            id = "q-imm-once",
            sequenceNumber = 4L,
            targetDeviceId = deviceA53,
            backendTaskId = "task_imm_00000001",
            fileHashSha256 = "c".repeat(64),
            localFilePath = null,
        )

        val result = bridge.notifyImmediatePostPersisted(context, item) { false }
        assertTrue(result is AutopilotLaunchResult.PendingLocalMedia)
        assertEquals("Must enqueue expedited pre-download exactly once (no duplicate REPLACE)", 1, scheduler.triggers.size)
        assertEquals("immediate_post_created", scheduler.triggers.first().reason)
    }

    @Test
    fun videoPreDownloadWorkerMapsOutcomesAndSchedulerEnforcesConnectedNetworkConstraints() = runBlocking {
        val wmConfig = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, wmConfig)

        val wmScheduler = WorkManagerPreDownloadScheduler(context)
        wmScheduler.ensurePeriodicSyncScheduled()
        wmScheduler.enqueueImmediateSyncAndPreDownload(queueId = "q-wm-1", expedited = true, reason = "urgent_test")

        val wm = WorkManager.getInstance(context)
        val periodicInfos = wm.getWorkInfosForUniqueWork(WorkManagerPreDownloadScheduler.UNIQUE_PERIODIC_WORK_NAME).get()
        assertEquals(1, periodicInfos.size)
        assertEquals(NetworkType.CONNECTED, periodicInfos.first().constraints.requiredNetworkType)

        val urgentInfos = wm.getWorkInfosForUniqueWork("${WorkManagerPreDownloadScheduler.UNIQUE_URGENT_WORK_PREFIX}q-wm-1").get()
        assertEquals(1, urgentInfos.size)
        assertEquals(NetworkType.CONNECTED, urgentInfos.first().constraints.requiredNetworkType)

        // Now directly instantiate & run VideoPreDownloadWorker via TestListenableWorkerBuilder
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.50:8000",
            deviceToken = deviceToken,
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        db.queueDao().upsertQueueItem(
            sampleQueueEntity("q-worker-retry", 50L, deviceA53, "task_wrk_00000001", "d".repeat(64)),
        )
        val offlineApi = buildApiClient { respond("{}", HttpStatusCode.ServiceUnavailable) }
        val failingDownloader = object : MediaDownloadClient {
            override suspend fun downloadFileResumable(url: String, targetPartFile: File, allowRangeResume: Boolean) =
                MediaDownloadOutcome.TransientFailure(503, "Offline")
        }
        val coordinator = VideoPreDownloadCoordinator(
            repository = buildRepository(offlineApi),
            apiClient = offlineApi,
            queueDao = db.queueDao(),
            securePrefs = prefs,
            mediaStoreHelper = mediaStoreHelper,
            downloadClient = failingDownloader,
            alarmReconciler = RecordingAlarmReconciler(),
        )
        val factory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker = VideoPreDownloadWorker(
                appContext = appContext,
                workerParams = workerParameters,
                coordinator = coordinator,
                notificationHelper = AutopilotNotificationHelper(appContext),
            )
        }

        // Attempt 0 (< 5) -> Result.retry()
        val retryWorker = TestListenableWorkerBuilder<VideoPreDownloadWorker>(context)
            .setWorkerFactory(factory)
            .setInputData(workDataOf(VideoPreDownloadWorker.KEY_TARGET_QUEUE_ID to "q-worker-retry"))
            .setRunAttemptCount(0)
            .build()
        assertEquals(ListenableWorker.Result.retry(), retryWorker.doWork())

        // Attempt 4 (5th and final attempt) -> RetriesExhausted -> Result.success() (keeps scheduled + warning log)
        val exhaustedWorker = TestListenableWorkerBuilder<VideoPreDownloadWorker>(context)
            .setWorkerFactory(factory)
            .setInputData(workDataOf(VideoPreDownloadWorker.KEY_TARGET_QUEUE_ID to "q-worker-retry"))
            .setRunAttemptCount(4)
            .build()
        assertEquals(ListenableWorker.Result.success(), exhaustedWorker.doWork())
        assertEquals("scheduled", db.queueDao().getQueueWithProducts("q-worker-retry")!!.item.status)

        wmScheduler.cancelAllWork()
    }

    private fun buildTestPreDownloadWorker(): VideoPreDownloadWorker {
        val offlineApi = buildApiClient { respond("{}", HttpStatusCode.ServiceUnavailable) }
        val noopDownloader = object : MediaDownloadClient {
            override suspend fun downloadFileResumable(url: String, targetPartFile: File, allowRangeResume: Boolean) =
                MediaDownloadOutcome.TransientFailure(503, "Offline")
        }
        val coordinator = VideoPreDownloadCoordinator(
            repository = buildRepository(offlineApi),
            apiClient = offlineApi,
            queueDao = db.queueDao(),
            securePrefs = prefs,
            mediaStoreHelper = mediaStoreHelper,
            downloadClient = noopDownloader,
            alarmReconciler = RecordingAlarmReconciler(),
        )
        val factory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker = VideoPreDownloadWorker(
                appContext = appContext,
                workerParams = workerParameters,
                coordinator = coordinator,
                notificationHelper = AutopilotNotificationHelper(appContext),
            )
        }
        return TestListenableWorkerBuilder<VideoPreDownloadWorker>(context)
            .setWorkerFactory(factory)
            .build()
    }

    private fun assertValidPreDownloadForegroundInfo(
        worker: VideoPreDownloadWorker,
        expectedServiceType: Int,
    ) = runBlocking {
        val info = worker.getForegroundInfo()
        val asyncInfo = worker.getForegroundInfoAsync().get(5, TimeUnit.SECONDS)

        listOf(info, asyncInfo).forEach { fg ->
            assertEquals(AutopilotNotificationHelper.NOTIFICATION_ID_PRE_DOWNLOAD_FGS, fg.notificationId)
            assertEquals(expectedServiceType, fg.foregroundServiceType)
            assertNotNull(fg.notification)
            assertEquals(AutopilotNotificationHelper.CHANNEL_AUTOPILOT_FGS, fg.notification.channelId)
            assertEquals(
                "Notification smallIcon must be a monochrome vector drawable, not adaptive ic_launcher",
                R.drawable.ic_notification_shofast,
                fg.notification.smallIcon.resId,
            )
        }

        val notifManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertNotNull(
            "CHANNEL_AUTOPILOT_FGS must be created before returning ForegroundInfo on cold start",
            notifManager.getNotificationChannel(AutopilotNotificationHelper.CHANNEL_AUTOPILOT_FGS),
        )
    }

    @Test
    fun videoPreDownloadWorkerProvidesDataSyncForegroundInfoOnApi34() {
        assertValidPreDownloadForegroundInfo(
            worker = buildTestPreDownloadWorker(),
            expectedServiceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    @Test
    @Config(sdk = [30])
    fun videoPreDownloadWorkerProvidesDataSyncForegroundInfoOnApi30ForExpeditedWork() {
        assertValidPreDownloadForegroundInfo(
            worker = buildTestPreDownloadWorker(),
            expectedServiceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    @Test
    @Config(sdk = [28])
    fun videoPreDownloadWorkerProvidesForegroundInfoOnApi28WithoutServiceTypeCrash() {
        assertValidPreDownloadForegroundInfo(
            worker = buildTestPreDownloadWorker(),
            expectedServiceType = 0,
        )
    }

    @Test
    @Config(sdk = [26])
    fun videoPreDownloadWorkerProvidesForegroundInfoOnMinSdkApi26WithChannelAndVectorIcon() {
        assertValidPreDownloadForegroundInfo(
            worker = buildTestPreDownloadWorker(),
            expectedServiceType = 0,
        )
    }

    @Test
    fun okHttpMediaDownloadClientHas180sReadTimeoutAndCancelsInFlightCallsCooperatively() = runBlocking {
        val configuredClient = OkHttpMediaDownloadClient.buildStreamingOkHttpClient(
            serverBaseUrlProvider = { "http://127.0.0.1:8000" },
            deviceTokenProvider = { deviceToken },
        )
        assertEquals(180_000, configuredClient.readTimeoutMillis)

        // 1. Cancel while blocked waiting for slow backend headers (e.g., yt-dlp + FFmpeg lazy re-fetch)
        val headerRequestArrived = CountDownLatch(1)
        val releaseHeaderServer = CountDownLatch(1)
        try {
            LoopbackTestHttpServer {
                headerRequestArrived.countDown()
                releaseHeaderServer.await(15, TimeUnit.SECONDS)
                LoopbackHttpResponse(
                    statusCode = 200,
                    headers = mapOf("Content-Type" to "video/mp4"),
                    body = "TOO_LATE".toByteArray(),
                )
            }.use { stalledServer ->
                prefs.savePairingConfig(
                    serverBaseUrl = stalledServer.baseUrl,
                    deviceToken = deviceToken,
                    deviceId = deviceA53,
                    deviceName = "Samsung A53",
                    shopeeAccountLabel = "Akun 1",
                )
                val downloadClient = OkHttpMediaDownloadClient(prefs)
                val partFile = mediaStoreHelper.resolveStagingPartFile("q-cancel-headers")
                val sawCancellation = AtomicBoolean(false)

                val job = async(Dispatchers.Default) {
                    try {
                        downloadClient.downloadFileResumable(
                            url = "${stalledServer.baseUrl}/api/v1/videos/download/task_cancel_hdr01",
                            targetPartFile = partFile,
                            allowRangeResume = false,
                        )
                    } catch (ex: CancellationException) {
                        sawCancellation.set(true)
                        throw ex
                    }
                }

                assertTrue(
                    "HTTP request should reach stalled loopback server",
                    headerRequestArrived.await(5, TimeUnit.SECONDS),
                )
                job.cancel()
                withTimeout(3_000L) {
                    runCatching { job.await() }
                }
                assertTrue("Coroutine cancellation must propagate CancellationException, not TransientFailure", sawCancellation.get())
                assertTrue("Server must still be blocked when client cancelled cooperatively", releaseHeaderServer.count == 1L)
            }
        } finally {
            releaseHeaderServer.countDown()
        }

        // 2. Cancel mid-stream while body bytes are trickling in
        val bodyChunkSent = CountDownLatch(1)
        val releaseBodyServer = CountDownLatch(1)
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { serverSocket ->
            val port = serverSocket.localPort
            val serverThread = Thread {
                runCatching {
                    serverSocket.accept().use { clientSocket ->
                        val reader = clientSocket.getInputStream().bufferedReader(StandardCharsets.US_ASCII)
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val out = clientSocket.getOutputStream()
                        val headers = "HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nContent-Length: 1000000\r\nConnection: close\r\n\r\n"
                        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                        out.write(ByteArray(16 * 1024) { 0x2A })
                        out.flush()
                        bodyChunkSent.countDown()
                        releaseBodyServer.await(15, TimeUnit.SECONDS)
                    }
                }
            }.apply { isDaemon = true }
            serverThread.start()

            try {
                val baseUrl = "http://127.0.0.1:$port"
                prefs.savePairingConfig(
                    serverBaseUrl = baseUrl,
                    deviceToken = deviceToken,
                    deviceId = deviceA53,
                    deviceName = "Samsung A53",
                    shopeeAccountLabel = "Akun 1",
                )
                val downloadClient = OkHttpMediaDownloadClient(prefs)
                val partFile = mediaStoreHelper.resolveStagingPartFile("q-cancel-stream")
                val sawStreamCancellation = AtomicBoolean(false)

                val job = async(Dispatchers.Default) {
                    try {
                        downloadClient.downloadFileResumable(
                            url = "$baseUrl/api/v1/videos/download/task_cancel_body1",
                            targetPartFile = partFile,
                            allowRangeResume = false,
                        )
                    } catch (ex: CancellationException) {
                        sawStreamCancellation.set(true)
                        throw ex
                    }
                }

                assertTrue(
                    "First response chunk should be flushed to client",
                    bodyChunkSent.await(5, TimeUnit.SECONDS),
                )
                // Give IO stream a brief moment to read the first chunk and enter blocking read for next chunk
                delay(100L)
                job.cancel()
                withTimeout(3_000L) {
                    runCatching { job.await() }
                }
                assertTrue("Mid-stream cancellation must propagate CancellationException", sawStreamCancellation.get())
                assertTrue("Body server must still be waiting when client aborted stream", releaseBodyServer.count == 1L)
            } finally {
                releaseBodyServer.countDown()
                serverThread.join(1_000L)
            }
        }
    }

    @Test
    fun coordinatorCancellationMidDownloadRevertsLocalDownloadingToScheduled() = runBlocking {
        val requestArrived = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        try {
            LoopbackTestHttpServer {
                requestArrived.countDown()
                releaseServer.await(15, TimeUnit.SECONDS)
                LoopbackHttpResponse(statusCode = 200, body = "LATE".toByteArray())
            }.use { stalledServer ->
                prefs.savePairingConfig(
                    serverBaseUrl = stalledServer.baseUrl,
                    deviceToken = deviceToken,
                    deviceId = deviceA53,
                    deviceName = "Samsung A53",
                    shopeeAccountLabel = "Akun 1",
                )
                db.queueDao().upsertQueueItem(
                    sampleQueueEntity("q-cancel-coord", 77L, deviceA53, "task_canc_00000001", "e".repeat(64)),
                )
                val offlineApi = buildApiClient { respond("{}", HttpStatusCode.ServiceUnavailable) }
                val coordinator = VideoPreDownloadCoordinator(
                    repository = buildRepository(offlineApi),
                    apiClient = offlineApi,
                    queueDao = db.queueDao(),
                    securePrefs = prefs,
                    mediaStoreHelper = mediaStoreHelper,
                    downloadClient = OkHttpMediaDownloadClient(prefs),
                    alarmReconciler = RecordingAlarmReconciler(),
                )

                val sawCancellation = AtomicBoolean(false)
                val job = async(Dispatchers.Default) {
                    try {
                        coordinator.runSyncAndPreDownload(targetQueueId = "q-cancel-coord", triggerReason = "cancel_test")
                    } catch (ex: CancellationException) {
                        sawCancellation.set(true)
                        throw ex
                    }
                }

                assertTrue(requestArrived.await(5, TimeUnit.SECONDS))
                assertEquals("downloading", db.queueDao().getQueueWithProducts("q-cancel-coord")!!.item.status)

                job.cancel()
                withTimeout(3_000L) {
                    runCatching { job.await() }
                }

                assertTrue("Coordinator must propagate CancellationException", sawCancellation.get())
                assertEquals(
                    "Cancelled in-flight download must revert local status from downloading back to scheduled",
                    "scheduled",
                    db.queueDao().getQueueWithProducts("q-cancel-coord")!!.item.status,
                )
            }
        } finally {
            releaseServer.countDown()
        }
    }

    @Test
    fun okHttpMediaDownloadClientCancelsCleanRetryCooperativelyAfterHttp416() = runBlocking {
        val requestCount = AtomicInteger(0)
        val retryRequestArrived = CountDownLatch(1)
        val releaseRetryServer = CountDownLatch(1)
        try {
            LoopbackTestHttpServer { req ->
                val attempt = requestCount.incrementAndGet()
                if (attempt == 1 && req.headers["range"] != null) {
                    LoopbackHttpResponse(statusCode = 416, reason = "Range Not Satisfiable")
                } else {
                    retryRequestArrived.countDown()
                    releaseRetryServer.await(15, TimeUnit.SECONDS)
                    LoopbackHttpResponse(
                        statusCode = 200,
                        headers = mapOf("Content-Type" to "video/mp4"),
                        body = "LATE_CLEAN_RETRY".toByteArray(),
                    )
                }
            }.use { server ->
                prefs.savePairingConfig(
                    serverBaseUrl = server.baseUrl,
                    deviceToken = deviceToken,
                    deviceId = deviceA53,
                    deviceName = "Samsung A53",
                    shopeeAccountLabel = "Akun 1",
                )
                val partFile = mediaStoreHelper.resolveStagingPartFile("q-cancel-416")
                partFile.writeBytes("STALE_OVERSIZED_PART".toByteArray())

                val downloadClient = OkHttpMediaDownloadClient(prefs)
                val sawCancellation = AtomicBoolean(false)
                val job = async(Dispatchers.Default) {
                    try {
                        downloadClient.downloadFileResumable(
                            url = "${server.baseUrl}/api/v1/videos/download/task_cancel_416a",
                            targetPartFile = partFile,
                            allowRangeResume = true,
                        )
                    } catch (ex: CancellationException) {
                        sawCancellation.set(true)
                        throw ex
                    }
                }

                assertTrue(
                    "Second clean-retry request after 416 should reach server",
                    retryRequestArrived.await(5, TimeUnit.SECONDS),
                )
                job.cancel()
                withTimeout(3_000L) {
                    runCatching { job.await() }
                }

                assertEquals(2, requestCount.get())
                assertTrue("Cancellation during post-416 clean retry must throw CancellationException", sawCancellation.get())
                assertTrue("Retry server must still be waiting when client cancelled", releaseRetryServer.count == 1L)
            }
        } finally {
            releaseRetryServer.countDown()
        }
    }

    @Test
    fun coordinatorPropagatesCancellationDuringAlarmReconciliation() = runBlocking {
        prefs.savePairingConfig(
            serverBaseUrl = "http://127.0.0.1:8000",
            deviceToken = deviceToken,
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        val offlineApi = buildApiClient { respond("{}", HttpStatusCode.ServiceUnavailable) }
        val noopDownloader = object : MediaDownloadClient {
            override suspend fun downloadFileResumable(url: String, targetPartFile: File, allowRangeResume: Boolean) =
                MediaDownloadOutcome.TransientFailure(503, "Offline")
        }
        val enteredReconciler = CountDownLatch(1)
        val blockingReconciler = object : QueueAlarmReconciler {
            override suspend fun reconcileAlarmsForCurrentDevice(reason: String) {
                enteredReconciler.countDown()
                delay(15_000L)
            }
        }
        val coordinator = VideoPreDownloadCoordinator(
            repository = buildRepository(offlineApi),
            apiClient = offlineApi,
            queueDao = db.queueDao(),
            securePrefs = prefs,
            mediaStoreHelper = mediaStoreHelper,
            downloadClient = noopDownloader,
            alarmReconciler = blockingReconciler,
        )

        val sawCancellation = AtomicBoolean(false)
        val job = async(Dispatchers.Default) {
            try {
                coordinator.runSyncAndPreDownload(triggerReason = "cancel_reconcile_test")
            } catch (ex: CancellationException) {
                sawCancellation.set(true)
                throw ex
            }
        }

        assertTrue(enteredReconciler.await(5, TimeUnit.SECONDS))
        job.cancel()
        withTimeout(3_000L) {
            runCatching { job.await() }
        }

        assertTrue(
            "Coordinator must not swallow CancellationException inside alarm reconciliation",
            sawCancellation.get(),
        )
    }
}
