package com.shofast.app.domain.accessibility

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.view.View
import android.view.WindowManager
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
import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.local.ShoFastDatabase
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.media.MediaStorePlatformAdapter
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.data.worker.PreDownloadScheduler
import com.shofast.app.domain.autopilot.AutopilotNotificationHelper
import com.shofast.app.domain.autopilot.ExactAlarmPlatformAdapter
import com.shofast.app.domain.autopilot.ExactAlarmScheduler
import com.shofast.app.domain.autopilot.OverlayCountdownManager
import com.shofast.app.domain.autopilot.OverlayWindowHost
import com.shofast.app.domain.autopilot.Phase7AutopilotExecutionHandler
import com.shofast.app.domain.autopilot.StateMachineExecutionResult
import com.shofast.app.domain.autopilot.TransientRetryCoordinator
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.security.SecureRandom
import java.time.Instant
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutopilotStateMachinePartBTest {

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
        private var nextId = 50L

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

    private class RecordingAlarmPlatform : ExactAlarmPlatformAdapter {
        val armed = LinkedHashMap<String, Long>()
        val canceled = CopyOnWriteArrayList<String>()

        override fun scheduleExact(queueId: String, triggerAtMillis: Long): Boolean {
            armed[queueId] = triggerAtMillis
            return true
        }

        override fun cancel(queueId: String) {
            canceled.add(queueId)
            armed.remove(queueId)
        }
    }

    private class RecordingPreDownloadScheduler : PreDownloadScheduler {
        val reasons = CopyOnWriteArrayList<String>()
        override fun enqueueImmediateSyncAndPreDownload(queueId: String?, expedited: Boolean, reason: String) {
            reasons.add(reason)
        }

        override fun ensurePeriodicSyncScheduled() {}
        override fun cancelAllWork() {}
    }

    /**
     * Full stateful synthetic `com.shopee.id` UI simulator for STATE_1..7 supporting:
     * - Configurable matching product queries (simulating 4/4, 3/4 OOS partial failure, 0/4 failure,
     *   keyword-fallback match, or picker load timeout).
     * - Configurable WhatsApp/Instagram social-share toggles (including sticky toggle refusal test).
     * - Final Posting button + Upload Success confirmation toast/banner.
     */
    private class SyntheticShopeeFullFlowBridge(
        private val matchPredicate: (query: String) -> Boolean,
        private val pickerLoadsCleanly: Boolean = true,
        private var whatsappChecked: Boolean = true,
        private var instagramChecked: Boolean = true,
        private val allowSocialToggleOff: Boolean = true,
    ) : ShopeeAutomationBridge {
        var screen = "LAUNCHER"
        var lastSearchQuery: String = ""
        var searchHasResult: Boolean = false
        var tappedPostButton: Boolean = false
        var homePressedCount: Int = 0
        val searchedQueries = CopyOnWriteArrayList<String>()

        override fun isServiceConnected(): Boolean = true
        override fun launchShopeeApp(): Boolean {
            // Jump straight into Camera screen for fast end-to-end STATE_1..7 tests (STATE_1 exits when Galeri visible)
            screen = "CAMERA_SCREEN"
            return true
        }

        override fun getCurrentSnapshot(): UiNodeSnapshot? = when (screen) {
            "CAMERA_SCREEN" -> UiNodeSnapshot(
                nodePath = "0",
                children = listOf(
                    UiNodeSnapshot(nodePath = "0.0", text = "Galeri", isClickable = true),
                ),
            )

            "GALLERY_GRID" -> UiNodeSnapshot(
                nodePath = "0",
                children = listOf(
                    UiNodeSnapshot(
                        nodePath = "0.0",
                        className = "androidx.recyclerview.widget.RecyclerView",
                        children = listOf(
                            UiNodeSnapshot(
                                nodePath = "0.0.0",
                                isClickable = true,
                                bounds = NodeBounds(0, 200, 340, 540),
                            ),
                        ),
                    ),
                ),
            )

            "GALLERY_SELECTED" -> UiNodeSnapshot(
                nodePath = "0",
                children = listOf(
                    UiNodeSnapshot(nodePath = "0.0", text = "Lanjutkan", isClickable = true),
                ),
            )

            "VIDEO_EDITOR" -> UiNodeSnapshot(
                nodePath = "0",
                children = listOf(
                    UiNodeSnapshot(nodePath = "0.0", text = "Suara Asli", isClickable = true),
                    UiNodeSnapshot(nodePath = "0.1", text = "Lanjutkan", isClickable = true),
                ),
            )

            "POST_DETAILS" -> UiNodeSnapshot(
                nodePath = "0",
                children = listOf(
                    UiNodeSnapshot(
                        nodePath = "0.0",
                        className = "android.widget.EditText",
                        hintText = "Tambahkan deskripsi",
                        isEditable = true,
                        isClickable = true,
                    ),
                    UiNodeSnapshot(
                        nodePath = "0.1",
                        text = "Tambah Produk",
                        isClickable = true,
                    ),
                    UiNodeSnapshot(
                        nodePath = "0.2",
                        className = "android.widget.LinearLayout",
                        children = listOf(
                            UiNodeSnapshot(nodePath = "0.2.0", text = "Bagikan ke WhatsApp"),
                            UiNodeSnapshot(
                                nodePath = "0.2.1",
                                className = "android.widget.Switch",
                                isCheckable = true,
                                isChecked = whatsappChecked,
                                isClickable = true,
                            ),
                        ),
                    ),
                    UiNodeSnapshot(
                        nodePath = "0.3",
                        className = "android.widget.LinearLayout",
                        children = listOf(
                            UiNodeSnapshot(nodePath = "0.3.0", text = "Bagikan ke Instagram"),
                            UiNodeSnapshot(
                                nodePath = "0.3.1",
                                className = "android.widget.Switch",
                                isCheckable = true,
                                isChecked = instagramChecked,
                                isClickable = true,
                            ),
                        ),
                    ),
                    UiNodeSnapshot(
                        nodePath = "0.4",
                        text = "Posting",
                        isClickable = true,
                    ),
                ),
            )

            "PRODUCT_PICKER_LOADING" -> UiNodeSnapshot(
                nodePath = "0",
                children = listOf(
                    UiNodeSnapshot(nodePath = "0.0", text = "Memuat daftar produk..."),
                ),
            )

            "PRODUCT_PICKER" -> UiNodeSnapshot(
                nodePath = "0",
                children = buildList {
                    add(
                        UiNodeSnapshot(
                            nodePath = "0.0",
                            className = "android.widget.EditText",
                            hintText = "Cari produk atau tempel tautan",
                            isEditable = true,
                            isClickable = true,
                        ),
                    )
                    add(
                        UiNodeSnapshot(
                            nodePath = "0.1",
                            text = "Cari",
                            isClickable = true,
                        ),
                    )
                    if (searchHasResult) {
                        add(
                            UiNodeSnapshot(
                                nodePath = "0.2",
                                text = "Tambah",
                                viewIdResourceName = "com.shopee.id:id/btn_add_item",
                                isClickable = true,
                            ),
                        )
                    }
                    add(
                        UiNodeSnapshot(
                            nodePath = "0.3",
                            text = "Selesai",
                            isClickable = true,
                        ),
                    )
                },
            )

            "UPLOAD_SUCCESS" -> UiNodeSnapshot(
                nodePath = "0",
                children = listOf(
                    UiNodeSnapshot(nodePath = "0.0", text = "Video berhasil diunggah!"),
                ),
            )

            else -> null
        }

        override suspend fun clickNode(node: UiNodeSnapshot): Boolean {
            when (screen) {
                "CAMERA_SCREEN" -> if (node.nodePath == "0.0") screen = "GALLERY_GRID"
                "GALLERY_GRID" -> if (node.nodePath == "0.0.0") screen = "GALLERY_SELECTED"
                "GALLERY_SELECTED" -> if (node.nodePath == "0.0") screen = "VIDEO_EDITOR"
                "VIDEO_EDITOR" -> if (node.nodePath == "0.1") screen = "POST_DETAILS"
                "POST_DETAILS" -> when (node.nodePath) {
                    "0.1" -> screen = if (pickerLoadsCleanly) "PRODUCT_PICKER" else "PRODUCT_PICKER_LOADING"
                    "0.2.1" -> if (allowSocialToggleOff) whatsappChecked = false
                    "0.3.1" -> if (allowSocialToggleOff) instagramChecked = false
                    "0.4" -> {
                        tappedPostButton = true
                        screen = "UPLOAD_SUCCESS"
                    }
                }

                "PRODUCT_PICKER" -> when (node.nodePath) {
                    "0.1" -> searchHasResult = matchPredicate(lastSearchQuery)
                    "0.2" -> searchHasResult = false // Reset after attaching result
                    "0.3" -> screen = "POST_DETAILS"
                }
            }
            return true
        }

        override suspend fun tapBoundsWithJitter(bounds: NodeBounds): Boolean = true

        override suspend fun setTextOnNode(node: UiNodeSnapshot, text: String): Boolean {
            if (screen == "PRODUCT_PICKER") {
                lastSearchQuery = text
                searchedQueries.add(text)
                searchHasResult = matchPredicate(text)
            }
            return true
        }

        override fun performBack(): Boolean = true
        override fun performHome(): Boolean {
            homePressedCount++
            return true
        }

        override suspend fun awaitNextScreenUpdate(timeoutMs: Long) {
            delay(5L)
        }
    }

    private lateinit var context: Context
    private lateinit var db: ShoFastDatabase
    private lateinit var prefs: SecurePrefsManager
    private lateinit var mediaPlatform: FakeMediaStorePlatform
    private lateinit var mediaStoreHelper: MediaStoreHelper
    private lateinit var repository: ShoFastRepository
    private lateinit var alarmPlatform: RecordingAlarmPlatform
    private lateinit var exactAlarmScheduler: ExactAlarmScheduler
    private lateinit var preDownloadScheduler: RecordingPreDownloadScheduler
    private lateinit var notificationHelper: AutopilotNotificationHelper

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val deviceA53 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val fixedNow = Instant.parse("2026-12-16T05:30:00Z")

    @Before
    fun setUp() {
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        prefs = SecurePrefsManager(aead, MapBackend(), ServerUrlValidator())
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = "shofast_sm_part_b_token_0123456789abcdef",
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        db = Room.inMemoryDatabaseBuilder(context, ShoFastDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        mediaPlatform = FakeMediaStorePlatform(File(context.cacheDir, "legacy_sm_part_b"))
        val testPrefs = context.getSharedPreferences("test_media_sm_b", Context.MODE_PRIVATE)
        testPrefs.edit().clear().apply()
        mediaStoreHelper = MediaStoreHelper(
            context = context,
            platform = mediaPlatform,
            publishedPrefs = testPrefs,
            clockEpochMsProvider = { fixedNow.toEpochMilli() },
        )
        mediaStoreHelper.getStagingVideoDirectory().listFiles()?.forEach { it.delete() }
        mediaStoreHelper.getStagingThumbnailDirectory().listFiles()?.forEach { it.delete() }

        val mockHttp = HttpClient(MockEngine) {
            engine { addHandler { respond("{}", HttpStatusCode.ServiceUnavailable) } }
        }
        repository = ShoFastRepository(
            apiClient = ShoFastApiClient(mockHttp, prefs, ServerUrlValidator()),
            queueDao = db.queueDao(),
            deviceSettingsDao = db.deviceSettingsDao(),
            logDao = db.logDao(),
            pendingSyncDao = db.pendingSyncDao(),
            securePrefs = prefs,
            localRescheduler = LocalRandomRescheduler(),
            json = json,
        )
        alarmPlatform = RecordingAlarmPlatform()
        preDownloadScheduler = RecordingPreDownloadScheduler()
        notificationHelper = AutopilotNotificationHelper(context)
        val retryCoordinator = TransientRetryCoordinator(
            deviceSettingsDao = db.deviceSettingsDao(),
            repository = repository,
            mediaStoreHelper = mediaStoreHelper,
            notificationHelper = notificationHelper,
            clockProvider = { fixedNow },
            random = Random(1L),
        )
        exactAlarmScheduler = ExactAlarmScheduler(
            queueDao = db.queueDao(),
            deviceSettingsDao = db.deviceSettingsDao(),
            repository = repository,
            securePrefs = prefs,
            mediaStoreHelper = mediaStoreHelper,
            preDownloadScheduler = preDownloadScheduler,
            alarmPlatform = alarmPlatform,
            clockProvider = { fixedNow },
            activeQueueIdProvider = { null },
            transientRetryCoordinator = retryCoordinator,
        )
    }

    @After
    fun tearDown() {
        db.close()
        mediaStoreHelper.getStagingVideoDirectory().listFiles()?.forEach { it.delete() }
        mediaStoreHelper.getStagingThumbnailDirectory().listFiles()?.forEach { it.delete() }
    }

    private suspend fun seedItemWith4Products(queueId: String, seq: Long): QueueItemWithProducts {
        db.deviceSettingsDao().upsert(
            DeviceSettingsEntity(
                deviceId = deviceA53,
                settingsId = "set-a53",
                cleanupAfterPost = true,
                autoRetryMax = 2,
                updatedAt = CanonicalTimestamp.formatUtc(fixedNow),
            ),
        )
        val stagingMp4 = mediaStoreHelper.resolveStagingVideoFile(queueId).apply {
            writeBytes("STAGED_VIDEO_MP4_DATA".toByteArray())
        }
        val stagingThumb = mediaStoreHelper.resolveStagingThumbnailFile(queueId, "webp").apply {
            writeBytes("WEBP_THUMB".toByteArray())
        }
        val item = QueueEntity(
            id = queueId,
            sequenceNumber = seq,
            ownerId = "owner-1",
            targetDeviceId = deviceA53,
            tiktokUrl = "https://www.tiktok.com/@creator/video/740000000$seq",
            videoTitle = "Video Review Produk #$seq",
            localFilePath = stagingMp4.absolutePath,
            localThumbnailPath = stagingThumb.absolutePath,
            captionText = "Review jujur produk racun Shopee!",
            hashtags = listOf("racunshopee", "shopeevideo"),
            scheduledAt = CanonicalTimestamp.formatUtc(fixedNow),
            status = "ready",
            retryCount = 0,
            createdAt = CanonicalTimestamp.formatUtc(fixedNow),
            updatedAt = CanonicalTimestamp.formatUtc(fixedNow),
        )
        val products = (1..4).map { idx ->
            ProductEntity(
                id = "$queueId-prod-$idx",
                queueItemId = queueId,
                shopeeUrl = "https://s.shopee.co.id/p$idx",
                resolvedUrl = "https://shopee.co.id/Produk-Unggulan-$idx-i.100.$idx",
                productName = "Produk Unggulan Nomor $idx Kualitas Premium Original",
                sortOrder = idx,
                createdAt = CanonicalTimestamp.formatUtc(fixedNow),
            )
        }
        db.queueDao().replaceQueueItemWithProducts(item, products)
        return QueueItemWithProducts(item, products)
    }

    private fun buildStateMachine(bridge: ShopeeAutomationBridge): AutopilotStateMachine =
        AutopilotStateMachine(
            bridge = bridge,
            humanizer = Humanizer(SecureRandom()) { /* fast deterministic test */ },
            mediaStoreHelper = mediaStoreHelper,
            repository = repository,
            deviceSettingsDao = db.deviceSettingsDao(),
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = preDownloadScheduler,
            clockProvider = { fixedNow },
            timeouts = StateMachineTimeouts(
                state1LaunchShopeeMs = 3_000L,
                state2PickGalleryMs = 3_000L,
                state3VideoEditorMs = 3_000L,
                state4InputCaptionMs = 3_000L,
                state5OpenPickerMs = 200L,
                state5PerProductMs = 1_500L,
                state5SearchResultMinDelayMs = 10L,
                state5SearchResultMaxDelayMs = 20L,
                state6SafetyCheckMs = 200L,
                state7PostVerifyMs = 2_000L,
                pollIntervalMs = 10L,
                jitSettleDelayMs = 0L,
            ),
        )

    @Test
    fun state5To7All4ProductsSucceedForcesSocialSwitchesOffCompletesAndCleansUpFiles() = runBlocking {
        val itemWithProducts = seedItemWith4Products("q-4of4", 60L)
        val stagingMp4 = File(itemWithProducts.item.localFilePath!!)
        val stagingThumb = File(itemWithProducts.item.localThumbnailPath!!)
        exactAlarmScheduler.scheduleExactAlarm("q-4of4", fixedNow.plusSeconds(600).toEpochMilli())

        // Product #2 fails URL search and succeeds on 5-word product_name fallback!
        val bridge = SyntheticShopeeFullFlowBridge(
            matchPredicate = { query ->
                if (query.contains("Produk-Unggulan-2")) false else true
            },
            whatsappChecked = true,
            instagramChecked = true,
        )
        val steps = CopyOnWriteArrayList<Int>()
        val result = buildStateMachine(bridge).executeUpload(itemWithProducts) { step, _, _ -> steps.add(step) }

        assertEquals(StateMachineExecutionResult.Completed(4, 4), result)
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7), steps)
        assertTrue("Fallback 5-word product name search must be tried when URL returns empty",
            bridge.searchedQueries.contains("Produk Unggulan Nomor 2 Kualitas"),
        )
        assertTrue("Posting button must be tapped only after social switches are OFF", bridge.tappedPostButton)
        assertEquals(1, bridge.homePressedCount)

        // Verify Room status -> completed + postedAt set + alarm canceled
        val after = db.queueDao().getQueueWithProducts("q-4of4")!!.item
        assertEquals("completed", after.status)
        assertNotNull(after.postedAt)
        assertTrue(alarmPlatform.canceled.contains("q-4of4"))

        // Verify MediaStore AND staging MP4 deleted while thumbnail preserved for QueueScreen Selesai tab
        assertNull("Published MediaStore copy must be deleted after completed", mediaStoreHelper.getPublishedMediaUri("q-4of4"))
        assertFalse("Staging MP4 must be deleted when cleanupAfterPost=true", stagingMp4.exists())
        assertTrue("Local thumbnail should remain for QueueScreen Selesai card", stagingThumb.exists())

        val logs = db.logDao().observeRecentLogs(20).first()
        assertTrue(logs.any { it.stepName == AutopilotStateMachine.STEP_STATE_7_COMPLETED && it.status == "success" })
        assertTrue(preDownloadScheduler.reasons.contains("upload_completed"))
    }

    @Test
    fun state5PartialFailure3Of4ContinuesPostingAndRecordsWarningLogForSkippedProduct() = runBlocking {
        val itemWithProducts = seedItemWith4Products("q-3of4", 61L)
        // Product #3 is OOS / non-affiliate (fails both URL and keyword fallback)
        val bridge = SyntheticShopeeFullFlowBridge(
            matchPredicate = { query -> !query.contains("3") },
        )

        val result = buildStateMachine(bridge).executeUpload(itemWithProducts) { _, _, _ -> }

        assertEquals(StateMachineExecutionResult.Completed(3, 4), result)
        assertEquals("completed", db.queueDao().getQueueWithProducts("q-3of4")!!.item.status)

        val logs = db.logDao().observeRecentLogs(20).first()
        assertTrue(
            "Skipped OOS product must record a warning log",
            logs.any {
                it.stepName == AutopilotStateMachine.STEP_STATE_5_PRODUCT_SKIPPED &&
                    it.status == "warning" &&
                    it.message.contains("#3/4")
            },
        )
        assertTrue(
            "Completed log must report 3/4 products attached",
            logs.any {
                it.stepName == AutopilotStateMachine.STEP_STATE_7_COMPLETED &&
                    it.message.contains("3/4")
            },
        )
    }

    @Test
    fun state5ZeroProductsAttachedMarksFailedImmediatelyWithNoAutoRetryPreservesMp4AndNotifies() = runBlocking {
        val itemWithProducts = seedItemWith4Products("q-0of4", 62L)
        val stagingMp4 = File(itemWithProducts.item.localFilePath!!)
        val bridge = SyntheticShopeeFullFlowBridge(
            matchPredicate = { false }, // Search UI loads cleanly, all 4 products unavailable
        )
        val sm = buildStateMachine(bridge)

        // Drive via Phase7AutopilotExecutionHandler to verify end-to-end ZeroProductsAborted handling
        val windowHost = object : OverlayWindowHost {
            override fun canDrawOverlays(): Boolean = true
            override fun attachView(view: View, params: WindowManager.LayoutParams): Boolean {
                if (view.tag == OverlayCountdownManager.TAG_COUNTDOWN_ROOT) {
                    view.findViewWithTag<View>(OverlayCountdownManager.TAG_BTN_PROCEED)?.performClick()
                }
                return true
            }

            override fun detachView(view: View) {}
        }
        val handler = Phase7AutopilotExecutionHandler(
            overlayManager = OverlayCountdownManager(context, windowHost, Dispatchers.Unconfined),
            stateMachineRunner = sm,
            repository = repository,
            mediaStoreHelper = mediaStoreHelper,
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = preDownloadScheduler,
            notificationHelper = notificationHelper,
            clockProvider = { fixedNow },
            random = Random(9L),
            wakeLockReleaser = {},
            transientRetryCoordinator = TransientRetryCoordinator(
                deviceSettingsDao = db.deviceSettingsDao(),
                repository = repository,
                mediaStoreHelper = mediaStoreHelper,
                notificationHelper = notificationHelper,
                clockProvider = { fixedNow },
                random = Random(9L),
            ),
            countdownSeconds = 10,
            countdownTickMs = 10L,
        )

        handler.onReadyToExecute(itemWithProducts, "exact_alarm")

        assertFalse("Posting button must NEVER be tapped when 0 products attached", bridge.tappedPostButton)
        val after = db.queueDao().getQueueWithProducts("q-0of4")!!.item
        assertEquals("failed", after.status)
        assertEquals("0-product abort must NOT increment retryCount (no auto-retry)", 0, after.retryCount)
        assertTrue(after.errorMessage.orEmpty().contains("ZERO_PRODUCTS_ATTACHED"))
        assertNull("JIT MediaStore copy must be deleted on 0-product abort", mediaStoreHelper.getPublishedMediaUri("q-0of4"))
        assertTrue("Staged MP4 MUST be preserved so user can fix product links in Studio", stagingMp4.exists())
        assertTrue("Alarm must be canceled on hard fail", alarmPlatform.canceled.contains("q-0of4"))

        val logs = db.logDao().observeRecentLogs(20).first()
        assertTrue(logs.any { it.stepName == Phase7AutopilotExecutionHandler.STEP_ZERO_PRODUCTS_ABORTED && it.status == "error" })

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertTrue(
            "High-priority error notification must be posted on 0-product abort",
            shadowOf(nm).allNotifications.isNotEmpty(),
        )
    }

    @Test
    fun state5PickerLoadTimeoutReturnsTransientFailureEligibleForRetry() = runBlocking {
        val itemWithProducts = seedItemWith4Products("q-picker-timeout", 63L)
        val bridge = SyntheticShopeeFullFlowBridge(
            matchPredicate = { true },
            pickerLoadsCleanly = false, // Stuck loading spinner / network timeout
        )

        val result = buildStateMachine(bridge).executeUpload(itemWithProducts) { _, _, _ -> }

        assertTrue(
            "Picker UI/network timeout must return TransientFailure (not ZeroProductsAborted), got $result",
            result is StateMachineExecutionResult.TransientFailure,
        )
        assertFalse(bridge.tappedPostButton)
    }

    @Test
    fun state6AbortsBeforePostingIfExternalSocialShareToggleCannotBeTurnedOff() = runBlocking {
        val itemWithProducts = seedItemWith4Products("q-social-stuck", 64L)
        val bridge = SyntheticShopeeFullFlowBridge(
            matchPredicate = { true },
            whatsappChecked = true,
            allowSocialToggleOff = false, // Switch refuses to turn OFF
        )

        val result = buildStateMachine(bridge).executeUpload(itemWithProducts) { _, _, _ -> }

        assertTrue(result is StateMachineExecutionResult.TransientFailure)
        assertEquals(AutopilotStateMachine.STEP_STATE_6_SAFETY_CHECK, (result as StateMachineExecutionResult.TransientFailure).stepName)
        assertFalse("Must NEVER tap Posting while external social-share toggle is ON", bridge.tappedPostButton)
    }
}
