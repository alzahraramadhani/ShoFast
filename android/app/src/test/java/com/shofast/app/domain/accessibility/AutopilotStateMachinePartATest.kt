package com.shofast.app.domain.accessibility

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.DeviceSettingsEntity
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.local.ShoFastDatabase
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.media.MediaStorePlatformAdapter
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.data.worker.NoOpPreDownloadScheduler
import com.shofast.app.domain.autopilot.AutopilotNotificationHelper
import com.shofast.app.domain.autopilot.ExactAlarmPlatformAdapter
import com.shofast.app.domain.autopilot.ExactAlarmScheduler
import com.shofast.app.domain.autopilot.StateMachineExecutionResult
import com.shofast.app.domain.autopilot.TransientRetryCoordinator
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutopilotStateMachinePartATest {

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

    private class FakeMediaStorePlatform(private val legacyDir: File) : MediaStorePlatformAdapter {
        override val sdkInt: Int = 34
        val published = LinkedHashMap<Uri, String>()
        private var nextId = 10L

        override fun insertPendingVideo(values: ContentValues): Uri {
            val uri = Uri.parse("content://media/external_primary/video/media/${nextId++}")
            published[uri] = values.getAsString("_display_name") ?: ""
            return uri
        }

        override fun openOutputStream(uri: Uri): OutputStream = ByteArrayOutputStream()
        override fun updateVideo(uri: Uri, values: ContentValues): Int = 1
        override fun deleteUri(uri: Uri): Int = if (published.remove(uri) != null) 1 else 0
        override fun queryShoFastPublishedUris(displayNamePrefix: String): List<Pair<Uri, String>> =
            published.entries.filter { it.value.startsWith(displayNamePrefix) }.map { it.key to it.value }

        override fun resolveLegacyShoFastDirectory(): File = legacyDir
        override suspend fun scanFile(path: String, mimeType: String): Uri? = null
    }

    /**
     * Stateful synthetic Shopee `com.shopee.id` UI simulator matching Indonesian screens
     * for STATE_1 (Home + Promo Popup -> Video Tab -> Create +) -> STATE_2 (Camera -> Galeri ->
     * Video Tab -> Top-Left #1 -> Lanjutkan) -> STATE_3 (Editor Suara Asli -> Lanjutkan) ->
     * STATE_4 (Caption EditText + IME covering bottom -> Back).
     */
    private class SyntheticShopeePartABridge(
        private val mediaStoreHelper: MediaStoreHelper,
        private val queueId: String,
    ) : ShopeeAutomationBridge {
        var connected = true
        var screen = "LAUNCHER"
        var keyboardVisible = true
        var jitPublishedBeforeGalleryTap = false
        val clickedNodePaths = CopyOnWriteArrayList<String>()
        val enteredTexts = CopyOnWriteArrayList<Pair<String, String>>()
        var backPressCount = 0

        override fun isServiceConnected(): Boolean = connected

        override fun launchShopeeApp(): Boolean {
            screen = "HOME_WITH_PROMO_POPUP"
            return true
        }

        override fun getCurrentSnapshot(): UiNodeSnapshot? = when (screen) {
            "HOME_WITH_PROMO_POPUP" -> UiNodeSnapshot(
                nodePath = "0",
                className = "android.widget.FrameLayout",
                children = listOf(
                    UiNodeSnapshot(
                        nodePath = "0.0",
                        className = "android.widget.ImageView",
                        contentDescription = "Tutup",
                        isClickable = true,
                        bounds = NodeBounds(920, 320, 1020, 420),
                    ),
                    UiNodeSnapshot(
                        nodePath = "0.1",
                        className = "android.widget.TextView",
                        text = "Live & Video",
                        isClickable = true,
                        bounds = NodeBounds(420, 2140, 620, 2240),
                    ),
                ),
            )

            "HOME_CLEAN" -> UiNodeSnapshot(
                nodePath = "0",
                className = "android.widget.FrameLayout",
                children = listOf(
                    UiNodeSnapshot(
                        nodePath = "0.0",
                        className = "android.widget.LinearLayout",
                        isClickable = true,
                        bounds = NodeBounds(420, 2140, 620, 2240),
                        children = listOf(
                            UiNodeSnapshot(
                                nodePath = "0.0.0",
                                className = "android.widget.TextView",
                                text = "Live & Video",
                                isClickable = false,
                            ),
                        ),
                    ),
                ),
            )

            "VIDEO_FEED" -> UiNodeSnapshot(
                nodePath = "0",
                className = "android.widget.FrameLayout",
                children = listOf(
                    UiNodeSnapshot(
                        nodePath = "0.0",
                        className = "android.widget.ImageButton",
                        contentDescription = "Buat Video",
                        viewIdResourceName = "com.shopee.id:id/btn_create",
                        isClickable = true,
                        bounds = NodeBounds(920, 120, 1040, 240),
                    ),
                ),
            )

            "CAMERA_SCREEN" -> UiNodeSnapshot(
                nodePath = "0",
                className = "android.widget.FrameLayout",
                children = listOf(
                    UiNodeSnapshot(
                        nodePath = "0.0",
                        className = "android.widget.TextView",
                        text = "Galeri",
                        isClickable = true,
                        bounds = NodeBounds(800, 1960, 980, 2100),
                    ),
                ),
            )

            "GALLERY_ALL" -> UiNodeSnapshot(
                nodePath = "0",
                className = "android.widget.FrameLayout",
                children = listOf(
                    UiNodeSnapshot(
                        nodePath = "0.0",
                        className = "android.widget.TextView",
                        text = "Video",
                        isClickable = true,
                        bounds = NodeBounds(320, 180, 520, 260),
                    ),
                    buildGalleryGrid(),
                ),
            )

            "GALLERY_VIDEO_TAB" -> UiNodeSnapshot(
                nodePath = "0",
                className = "android.widget.FrameLayout",
                children = listOf(buildGalleryGrid()),
            )

            "GALLERY_SELECTED" -> UiNodeSnapshot(
                nodePath = "0",
                className = "android.widget.FrameLayout",
                children = listOf(
                    buildGalleryGrid(),
                    UiNodeSnapshot(
                        nodePath = "0.1",
                        className = "android.widget.Button",
                        text = "Berikutnya",
                        isClickable = true,
                        bounds = NodeBounds(760, 2040, 1040, 2160),
                    ),
                ),
            )

            "VIDEO_EDITOR" -> UiNodeSnapshot(
                nodePath = "0",
                className = "android.widget.FrameLayout",
                children = listOf(
                    UiNodeSnapshot(
                        nodePath = "0.0",
                        className = "android.widget.TextView",
                        text = "Suara Asli",
                        isClickable = true,
                        bounds = NodeBounds(360, 120, 720, 200),
                    ),
                    UiNodeSnapshot(
                        nodePath = "0.1",
                        className = "android.widget.Button",
                        text = "Lanjutkan",
                        isClickable = true,
                        bounds = NodeBounds(760, 2040, 1040, 2160),
                    ),
                ),
            )

            "POST_DETAILS" -> UiNodeSnapshot(
                nodePath = "0",
                className = "android.widget.FrameLayout",
                children = buildList {
                    add(
                        UiNodeSnapshot(
                            nodePath = "0.0",
                            className = "android.widget.EditText",
                            hintText = "Tambahkan deskripsi video...",
                            isEditable = true,
                            isClickable = true,
                            bounds = NodeBounds(40, 320, 1040, 620),
                        ),
                    )
                    if (!keyboardVisible) {
                        add(
                            UiNodeSnapshot(
                                nodePath = "0.1",
                                className = "android.widget.TextView",
                                text = "Tambah Produk",
                                isClickable = true,
                                bounds = NodeBounds(40, 900, 1040, 1020),
                            ),
                        )
                    }
                },
            )

            else -> null
        }

        private fun buildGalleryGrid(): UiNodeSnapshot = UiNodeSnapshot(
            nodePath = "0.9",
            className = "androidx.recyclerview.widget.RecyclerView",
            children = listOf(
                // Intentionally unsorted in child list so bounds sorting (top, left) is proven!
                UiNodeSnapshot(
                    nodePath = "0.9.0",
                    className = "android.widget.FrameLayout",
                    contentDescription = "Video lama kanan",
                    isClickable = true,
                    bounds = NodeBounds(360, 300, 700, 640),
                ),
                UiNodeSnapshot(
                    nodePath = "0.9.1",
                    className = "android.widget.FrameLayout",
                    contentDescription = "Video terbaru #1",
                    isClickable = true,
                    bounds = NodeBounds(0, 300, 340, 640),
                ),
            ),
        )

        override suspend fun clickNode(node: UiNodeSnapshot): Boolean {
            clickedNodePaths.add("$screen:${node.nodePath}")
            when (screen) {
                "HOME_WITH_PROMO_POPUP" -> if (node.nodePath == "0.0") screen = "HOME_CLEAN"
                "HOME_CLEAN" -> if (node.nodePath == "0.0") screen = "VIDEO_FEED"
                "VIDEO_FEED" -> if (node.nodePath == "0.0") screen = "CAMERA_SCREEN"
                "CAMERA_SCREEN" -> if (node.nodePath == "0.0") {
                    jitPublishedBeforeGalleryTap = mediaStoreHelper.getPublishedMediaUri(queueId) != null
                    screen = "GALLERY_ALL"
                }
                "GALLERY_ALL" -> if (node.nodePath == "0.0") screen = "GALLERY_VIDEO_TAB"
                "GALLERY_VIDEO_TAB" -> if (node.nodePath == "0.9.1") screen = "GALLERY_SELECTED"
                "GALLERY_SELECTED" -> if (node.nodePath == "0.1") screen = "VIDEO_EDITOR"
                "VIDEO_EDITOR" -> {
                    // Fail loudly if state machine ever touches Suara Asli (0.0)
                    assertFalse("Must NEVER touch Suara Asli button!", node.nodePath == "0.0")
                    if (node.nodePath == "0.1") screen = "POST_DETAILS"
                }
            }
            return true
        }

        override suspend fun tapBoundsWithJitter(bounds: NodeBounds): Boolean = true

        override suspend fun setTextOnNode(node: UiNodeSnapshot, text: String): Boolean {
            enteredTexts.add(node.nodePath to text)
            return true
        }

        override fun performBack(): Boolean {
            backPressCount++
            keyboardVisible = false
            return true
        }

        override fun performHome(): Boolean = true
        override suspend fun awaitNextScreenUpdate(timeoutMs: Long) {
            delay(5L)
        }
    }

    private lateinit var context: Context
    private lateinit var db: ShoFastDatabase
    private lateinit var prefs: SecurePrefsManager
    private lateinit var mediaPlatform: FakeMediaStorePlatform
    private lateinit var mediaStoreHelper: MediaStoreHelper

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val deviceA53 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val fixedNow = Instant.parse("2026-12-16T04:00:00Z")

    @Before
    fun setUp() {
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        prefs = SecurePrefsManager(aead, MapBackend(), ServerUrlValidator())
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = "shofast_sm_part_a_token_0123456789abcdef",
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, ShoFastDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        mediaPlatform = FakeMediaStorePlatform(File(context.cacheDir, "legacy_sm_part_a"))
        val testPrefs = context.getSharedPreferences("test_media_sm_a", Context.MODE_PRIVATE)
        testPrefs.edit().clear().apply()
        mediaStoreHelper = MediaStoreHelper(
            context = context,
            platform = mediaPlatform,
            publishedPrefs = testPrefs,
            clockEpochMsProvider = { fixedNow.toEpochMilli() },
        )
        mediaStoreHelper.getStagingVideoDirectory().listFiles()?.forEach { it.delete() }
    }

    @After
    fun tearDown() {
        db.close()
        mediaStoreHelper.getStagingVideoDirectory().listFiles()?.forEach { it.delete() }
    }

    private fun buildRepository(mockEngine: MockEngine): ShoFastRepository {
        val http = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(json)
            }
        }
        val client = ShoFastApiClient(http, prefs, ServerUrlValidator())
        return ShoFastRepository(
            apiClient = client,
            queueDao = db.queueDao(),
            deviceSettingsDao = db.deviceSettingsDao(),
            logDao = db.logDao(),
            pendingSyncDao = db.pendingSyncDao(),
            securePrefs = prefs,
            localRescheduler = LocalRandomRescheduler(),
            json = json,
        )
    }

    @Test
    fun state1To4CompletesFullIndonesianShopeeFlowWithJitPublishUntouchedAudioAndHumanDelays() = runBlocking {
        val queueId = "q-sm-a-1"
        val stagingFile = mediaStoreHelper.resolveStagingVideoFile(queueId).apply {
            writeBytes("VALID_MP4_BYTES_FOR_STATE_2".toByteArray())
        }
        val item = QueueEntity(
            id = queueId,
            sequenceNumber = 42L,
            ownerId = "owner-1",
            targetDeviceId = deviceA53,
            tiktokUrl = "https://www.tiktok.com/@creator/video/740000000042",
            videoTitle = "Raket Nyamuk Lipat",
            localFilePath = stagingFile.absolutePath,
            captionText = "Raket nyamuk super awet, cek keranjang kuning!",
            hashtags = listOf("racunshopee", "#shopeefinds", "racunshopee"),
            scheduledAt = CanonicalTimestamp.formatUtc(fixedNow),
            status = "ready",
            createdAt = CanonicalTimestamp.formatUtc(fixedNow),
            updatedAt = CanonicalTimestamp.formatUtc(fixedNow),
        )
        val recordedDelays = CopyOnWriteArrayList<Long>()
        val progressSteps = CopyOnWriteArrayList<Int>()
        val humanizer = Humanizer(SecureRandom()) { ms -> recordedDelays.add(ms) }
        val bridge = SyntheticShopeePartABridge(mediaStoreHelper, queueId)
        val repo = buildRepository(MockEngine { respond("{}", HttpStatusCode.ServiceUnavailable) })

        val sm = AutopilotStateMachine(
            bridge = bridge,
            humanizer = humanizer,
            mediaStoreHelper = mediaStoreHelper,
            repository = repo,
            timeouts = StateMachineTimeouts(
                state1LaunchShopeeMs = 5_000L,
                state2PickGalleryMs = 5_000L,
                state3VideoEditorMs = 5_000L,
                state4InputCaptionMs = 5_000L,
                pollIntervalMs = 10L,
                jitSettleDelayMs = 0L,
            ),
        )

        val result = sm.executeUpload(
            itemWithProducts = QueueItemWithProducts(item, emptyList()),
            onStepProgress = { step, _, _ -> progressSteps.add(step) },
        )

        assertTrue(
            "STATE_1..4 should complete and STATE_5 must abort cleanly when 0 products are attached, got $result",
            result is StateMachineExecutionResult.ZeroProductsAborted,
        )
        assertEquals(listOf(1, 2, 3, 4, 5), progressSteps)
        assertTrue("JIT MediaStore publish MUST happen before tapping Galeri", bridge.jitPublishedBeforeGalleryTap)
        assertTrue("Top-left gallery video (0.9.1) must be picked by bounds", bridge.clickedNodePaths.contains("GALLERY_VIDEO_TAB:0.9.1"))
        assertEquals(1, bridge.enteredTexts.size)
        assertEquals(
            "Raket nyamuk super awet, cek keranjang kuning! #racunshopee #shopeefinds",
            bridge.enteredTexts.first().second,
        )
        assertEquals("Soft keyboard obscuring bottom actions must be dismissed via Back", 1, bridge.backPressCount)

        // Verify Anti-Bot Rule #4: all core UI action delays are randomized within 1800..4200ms
        assertTrue("Expected humanized delays on every step transition", recordedDelays.size >= 8)
        assertTrue(
            "Action delays must respect 1800..4200ms (plus 900..1500ms post-IME back delay)",
            recordedDelays.all { it in 900L..4200L },
        )
    }

    @Test
    fun stateWatchdogTimeoutReturnsTransientFailureWithRedactedNodeDump() = runBlocking {
        val queueId = "q-watchdog-1"
        val stagingFile = mediaStoreHelper.resolveStagingVideoFile(queueId).apply {
            writeBytes("MP4".toByteArray())
        }
        val item = QueueEntity(
            id = queueId,
            sequenceNumber = 43L,
            ownerId = "owner-1",
            targetDeviceId = deviceA53,
            tiktokUrl = "https://www.tiktok.com/@creator/video/740000000043",
            videoTitle = "Stuck Screen Video",
            localFilePath = stagingFile.absolutePath,
            scheduledAt = CanonicalTimestamp.formatUtc(fixedNow),
            status = "ready",
            createdAt = CanonicalTimestamp.formatUtc(fixedNow),
            updatedAt = CanonicalTimestamp.formatUtc(fixedNow),
        )
        val stuckBridge = object : ShopeeAutomationBridge {
            override fun isServiceConnected(): Boolean = true
            override fun launchShopeeApp(): Boolean = true
            override fun getCurrentSnapshot(): UiNodeSnapshot = UiNodeSnapshot(
                nodePath = "0",
                className = "android.widget.FrameLayout",
                children = listOf(
                    UiNodeSnapshot(
                        nodePath = "0.0",
                        className = "android.widget.TextView",
                        text = "Banner Tak Dikenal Rp 990.000",
                    ),
                ),
            )

            override suspend fun clickNode(node: UiNodeSnapshot): Boolean = false
            override suspend fun tapBoundsWithJitter(bounds: NodeBounds): Boolean = false
            override suspend fun setTextOnNode(node: UiNodeSnapshot, text: String): Boolean = false
            override fun performBack(): Boolean = true
            override fun performHome(): Boolean = true
            override suspend fun awaitNextScreenUpdate(timeoutMs: Long) {
                delay(20L)
            }
        }
        val repo = buildRepository(MockEngine { respond("{}", HttpStatusCode.ServiceUnavailable) })
        val sm = AutopilotStateMachine(
            bridge = stuckBridge,
            humanizer = Humanizer(SecureRandom()) { /* fast */ },
            mediaStoreHelper = mediaStoreHelper,
            repository = repo,
            timeouts = StateMachineTimeouts(
                state1LaunchShopeeMs = 120L,
                pollIntervalMs = 15L,
                jitSettleDelayMs = 0L,
            ),
        )

        val result = sm.executeUpload(QueueItemWithProducts(item, emptyList())) { _, _, _ -> }
        assertTrue(result is StateMachineExecutionResult.TransientFailure)
        val failure = result as StateMachineExecutionResult.TransientFailure
        assertEquals(AutopilotStateMachine.STEP_STATE_1_LAUNCH_SHOPEE, failure.stepName)
        assertNotNull(failure.redactedNodeDump)
        assertFalse("PII amount must be redacted in watchdog failure dump", failure.redactedNodeDump!!.contains("990.000"))
        assertTrue(failure.redactedNodeDump!!.contains("[REDACTED_AMOUNT]"))
    }

    @Test
    fun activeQueueIdGuardsPreventServerRefreshAndAlarmReconcileFromClobberingProcessingItem() = runBlocking {
        val activeId = "q-active-proc-1"
        val stagingFile = mediaStoreHelper.resolveStagingVideoFile(activeId).apply {
            writeBytes("ACTIVE_MP4".toByteArray())
        }
        db.deviceSettingsDao().upsert(
            DeviceSettingsEntity(
                deviceId = deviceA53,
                settingsId = "set-a53",
                windowStartTime = "09:00:00",
                windowEndTime = "17:00:00",
                dailyVideoQuota = 5,
                minCooldownMinutes = 45,
                autoRetryMax = 2,
                updatedAt = CanonicalTimestamp.formatUtc(fixedNow),
            ),
        )
        db.queueDao().upsertQueueItem(
            QueueEntity(
                id = activeId,
                sequenceNumber = 50L,
                ownerId = "owner-1",
                targetDeviceId = deviceA53,
                tiktokUrl = "https://www.tiktok.com/@creator/video/740000000050",
                videoTitle = "Active Upload",
                localFilePath = stagingFile.absolutePath,
                scheduledAt = CanonicalTimestamp.formatUtc(fixedNow.minusSeconds(1800)), // overdue
                status = "processing",
                createdAt = CanonicalTimestamp.formatUtc(fixedNow),
                updatedAt = CanonicalTimestamp.formatUtc(fixedNow),
            ),
        )

        // Server returns the same item as 'ready' (since 'processing' is local-only)
        val serverQueueJson = """
            {
              "items": [
                {
                  "id": "$activeId",
                  "sequence_number": 50,
                  "owner_id": "owner-1",
                  "target_device_id": "$deviceA53",
                  "tiktok_url": "https://www.tiktok.com/@creator/video/740000000050",
                  "video_title": "Active Upload",
                  "video_duration_sec": 15,
                  "video_size_bytes": 1000,
                  "caption_text": "cap",
                  "hashtags": [],
                  "is_immediate": false,
                  "scheduled_at": "${CanonicalTimestamp.formatUtc(fixedNow.minusSeconds(1800))}",
                  "status": "ready",
                  "retry_count": 0,
                  "version": 1,
                  "created_at": "${CanonicalTimestamp.formatUtc(fixedNow)}",
                  "updated_at": "${CanonicalTimestamp.formatUtc(fixedNow)}",
                  "products": []
                }
              ],
              "total": 1,
              "counts_by_tab": { "scheduled": 1, "processing": 0, "completed": 0, "failed": 0 },
              "server_time": "${CanonicalTimestamp.formatUtc(fixedNow)}"
            }
        """.trimIndent()

        val repo = buildRepository(
            MockEngine {
                respond(
                    content = serverQueueJson,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            },
        ).apply {
            activeQueueIdProvider = { activeId }
        }

        // 1. Concurrent server refresh MUST NOT overwrite local status='processing'
        repo.refreshQueueFromServer(deviceA53)
        assertEquals(
            "Local processing status must be protected from server refresh while active",
            "processing",
            db.queueDao().getQueueWithProducts(activeId)!!.item.status,
        )

        // 2. Concurrent ExactAlarmScheduler reconcile MUST NOT reschedule or cancel active item
        val canceled = CopyOnWriteArrayList<String>()
        val alarmPlatform = object : ExactAlarmPlatformAdapter {
            override fun scheduleExact(queueId: String, triggerAtMillis: Long): Boolean = true
            override fun cancel(queueId: String) {
                canceled.add(queueId)
            }
        }
        val scheduler = ExactAlarmScheduler(
            queueDao = db.queueDao(),
            deviceSettingsDao = db.deviceSettingsDao(),
            repository = repo,
            securePrefs = prefs,
            mediaStoreHelper = mediaStoreHelper,
            preDownloadScheduler = NoOpPreDownloadScheduler,
            alarmPlatform = alarmPlatform,
            clockProvider = { fixedNow.plusSeconds(600) },
            activeQueueIdProvider = { activeId },
            transientRetryCoordinator = TransientRetryCoordinator(
                deviceSettingsDao = db.deviceSettingsDao(),
                repository = repo,
                mediaStoreHelper = mediaStoreHelper,
                notificationHelper = AutopilotNotificationHelper(context),
                clockProvider = { fixedNow.plusSeconds(600) },
                random = java.util.Random(1L),
            ),
        )
        scheduler.scheduleExactAlarm(activeId, fixedNow.toEpochMilli())
        val report = scheduler.reconcileWithReport("concurrent_sse_reconcile")

        assertEquals(0, report.recoveredStuckCount)
        assertEquals(0, report.overdueRescheduledCount)
        assertFalse("Active upload alarm must not be canceled mid-upload", canceled.contains(activeId))
        assertEquals("processing", db.queueDao().getQueueWithProducts(activeId)!!.item.status)
    }
}
