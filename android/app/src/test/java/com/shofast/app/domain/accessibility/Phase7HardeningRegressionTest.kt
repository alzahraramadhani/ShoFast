package com.shofast.app.domain.accessibility

import android.Manifest
import android.app.Application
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
import com.shofast.app.data.local.LogEntity
import com.shofast.app.data.local.ProductEntity
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.local.ShoFastDatabase
import com.shofast.app.ui.home.formatLogForClipboard
import com.shofast.app.ui.queue.formatQueueErrorForClipboard
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.media.MediaStorePlatformAdapter
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.data.worker.NoOpPreDownloadScheduler
import com.shofast.app.domain.autopilot.AutopilotNotificationHelper
import com.shofast.app.domain.autopilot.AutopilotStateMachineRunner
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase7HardeningRegressionTest {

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
        private var nextId = 200L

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

    private lateinit var context: Context
    private lateinit var db: ShoFastDatabase
    private lateinit var prefs: SecurePrefsManager
    private lateinit var mediaPlatform: FakeMediaStorePlatform
    private lateinit var mediaStoreHelper: MediaStoreHelper
    private lateinit var repository: ShoFastRepository
    private lateinit var alarmPlatform: RecordingAlarmPlatform
    private lateinit var exactAlarmScheduler: ExactAlarmScheduler
    private lateinit var notificationHelper: AutopilotNotificationHelper
    private lateinit var retryCoordinator: TransientRetryCoordinator

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val deviceA53 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val fixedNow = Instant.parse("2026-12-16T06:00:00Z")

    @Before
    fun setUp() {
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        prefs = SecurePrefsManager(aead, MapBackend(), ServerUrlValidator())
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = "shofast_hardening_test_token_0123456789abcdef",
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        db = Room.inMemoryDatabaseBuilder(context, ShoFastDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        mediaPlatform = FakeMediaStorePlatform(File(context.cacheDir, "legacy_hardening"))
        val testPrefs = context.getSharedPreferences("test_media_hardening", Context.MODE_PRIVATE)
        testPrefs.edit().clear().apply()
        mediaStoreHelper = MediaStoreHelper(
            context = context,
            platform = mediaPlatform,
            publishedPrefs = testPrefs,
            clockEpochMsProvider = { fixedNow.toEpochMilli() },
        )
        mediaStoreHelper.getStagingVideoDirectory().listFiles()?.forEach { it.delete() }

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
        notificationHelper = AutopilotNotificationHelper(context)
        retryCoordinator = TransientRetryCoordinator(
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
            preDownloadScheduler = NoOpPreDownloadScheduler,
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
    }

    private suspend fun seedItemWithProducts(
        queueId: String,
        seq: Long,
        productCount: Int = 2,
    ): QueueItemWithProducts {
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
        val stagingFile = mediaStoreHelper.resolveStagingVideoFile(queueId).apply {
            writeBytes("STAGED_VIDEO_HARDENING".toByteArray())
        }
        val item = QueueEntity(
            id = queueId,
            sequenceNumber = seq,
            ownerId = "owner-1",
            targetDeviceId = deviceA53,
            tiktokUrl = "https://www.tiktok.com/@creator/video/7400009$seq",
            videoTitle = "Video #$seq",
            localFilePath = stagingFile.absolutePath,
            scheduledAt = CanonicalTimestamp.formatUtc(fixedNow),
            status = "ready",
            createdAt = CanonicalTimestamp.formatUtc(fixedNow),
            updatedAt = CanonicalTimestamp.formatUtc(fixedNow),
        )
        val products = (1..productCount).map { idx ->
            ProductEntity(
                id = "$queueId-p$idx",
                queueItemId = queueId,
                shopeeUrl = "https://s.shopee.co.id/p$idx",
                resolvedUrl = "https://shopee.co.id/product-$idx-i.10.$idx",
                productName = "Produk Affiliate Uji #$idx",
                sortOrder = idx - 1,
                createdAt = CanonicalTimestamp.formatUtc(fixedNow),
            )
        }
        db.queueDao().replaceQueueItemWithProducts(item, products)
        return QueueItemWithProducts(item, products)
    }

    @Test
    fun state5NeverMatchesHeaderTambahProdukOrAlreadyCheckedBoxesWhenZeroResultsFound() = runBlocking {
        val emptyResultsPicker = UiNodeSnapshot(
            nodePath = "0",
            children = listOf(
                // Screen header that previously collided with "Tambah" substring!
                UiNodeSnapshot(nodePath = "0.0", text = "Tambah Produk", isClickable = false),
                UiNodeSnapshot(
                    nodePath = "0.1",
                    className = "android.widget.EditText",
                    hintText = "Cari produk",
                    isEditable = true,
                    isClickable = true,
                ),
                // Already-added product button & already-checked checkbox
                UiNodeSnapshot(nodePath = "0.2", text = "Ditambahkan", isClickable = true),
                UiNodeSnapshot(
                    nodePath = "0.3",
                    className = "android.widget.CheckBox",
                    viewIdResourceName = "com.shopee.id:id/cb_select",
                    isCheckable = true,
                    isChecked = true,
                    isClickable = true,
                ),
                UiNodeSnapshot(nodePath = "0.4", text = "Selesai", isClickable = true),
            ),
        )

        assertNull(
            "PRODUCT_ADD_RESULT_BUTTON must NEVER match header 'Tambah Produk', 'Ditambahkan', or already-checked checkbox",
            NodeFinder.findFirst(emptyResultsPicker, ShopeeSelectorRegistry.PRODUCT_ADD_RESULT_BUTTON),
        )

        val bridge = object : ShopeeAutomationBridge {
            override fun isServiceConnected(): Boolean = true
            override fun launchShopeeApp(): Boolean = true
            override fun getCurrentSnapshot(): UiNodeSnapshot = emptyResultsPicker
            override suspend fun clickNode(node: UiNodeSnapshot): Boolean = true
            override suspend fun tapBoundsWithJitter(bounds: NodeBounds): Boolean = true
            override suspend fun setTextOnNode(node: UiNodeSnapshot, text: String): Boolean = true
            override fun performBack(): Boolean = true
            override fun performHome(): Boolean = true
            override suspend fun awaitNextScreenUpdate(timeoutMs: Long) {}
        }

        val sm = AutopilotStateMachine(
            bridge = bridge,
            humanizer = Humanizer(SecureRandom()) {},
            mediaStoreHelper = mediaStoreHelper,
            repository = repository,
            timeouts = StateMachineTimeouts(
                state5OpenPickerMs = 500L,
                state5PerProductMs = 500L,
                state5SearchResultMinDelayMs = 0L,
                state5SearchResultMaxDelayMs = 0L,
                pollIntervalMs = 10L,
            ),
        )

        val item = seedItemWithProducts("q-zero-collision", seq = 51L, productCount = 2)
        val outcome = sm.runState5AttachProducts(item.item.id, item.item.sequenceNumber, item.products)
        assertTrue(
            "Expected ZeroProductsAborted when only header/already-added nodes exist, got $outcome",
            outcome is AutopilotStateMachine.State5Outcome.Failure &&
                outcome.result is StateMachineExecutionResult.ZeroProductsAborted,
        )
    }

    @Test
    fun state1Ignores99PlusBadgeProductTutupTitleAndUnggahVideoDoesNotPrematurelyExitAsGallery() = runBlocking {
        val clickedNodes = CopyOnWriteArrayList<String>()
        var screen = "HOME_NOISY"

        val bridge = object : ShopeeAutomationBridge {
            override fun isServiceConnected(): Boolean = true
            override fun launchShopeeApp(): Boolean = true
            override fun getCurrentSnapshot(): UiNodeSnapshot = when (screen) {
                "HOME_NOISY" -> UiNodeSnapshot(
                    nodePath = "0",
                    children = listOf(
                        // Cart badge "99+" must NOT match "+" in VIDEO_CREATE_BUTTON
                        UiNodeSnapshot(nodePath = "0.0", text = "99+", isClickable = true),
                        // Product title containing "Tutup" & "×" must NOT match PROMO_POPUP_DISMISS
                        UiNodeSnapshot(nodePath = "0.1", text = "Botol Minum Tutup Flip 10 × 20 cm", isClickable = true),
                        UiNodeSnapshot(nodePath = "0.2", text = "10RB+ Terjual", isClickable = true),
                        UiNodeSnapshot(nodePath = "0.3", text = "Live & Video", isClickable = true),
                    ),
                )

                "VIDEO_FEED" -> UiNodeSnapshot(
                    nodePath = "0",
                    children = listOf(
                        // "Unggah Video" must trigger VIDEO_CREATE_BUTTON, NOT CAMERA_GALLERY_BUTTON!
                        UiNodeSnapshot(nodePath = "0.0", text = "Unggah Video", isClickable = true),
                    ),
                )

                else -> UiNodeSnapshot(
                    nodePath = "0",
                    children = listOf(
                        UiNodeSnapshot(nodePath = "0.0", text = "Galeri", isClickable = true),
                    ),
                )
            }

            override suspend fun clickNode(node: UiNodeSnapshot): Boolean {
                clickedNodes.add("$screen:${node.text}")
                when (screen) {
                    "HOME_NOISY" -> if (node.text == "Live & Video") screen = "VIDEO_FEED"
                    "VIDEO_FEED" -> if (node.text == "Unggah Video") screen = "CAMERA"
                }
                return true
            }

            override suspend fun tapBoundsWithJitter(bounds: NodeBounds): Boolean = true
            override suspend fun setTextOnNode(node: UiNodeSnapshot, text: String): Boolean = true
            override fun performBack(): Boolean = true
            override fun performHome(): Boolean = true
            override suspend fun awaitNextScreenUpdate(timeoutMs: Long) {}
        }

        val sm = AutopilotStateMachine(
            bridge = bridge,
            humanizer = Humanizer(SecureRandom()) {},
            mediaStoreHelper = mediaStoreHelper,
            repository = repository,
            timeouts = StateMachineTimeouts(state1LaunchShopeeMs = 1_500L, pollIntervalMs = 10L),
        )

        val failure = sm.runState1LaunchShopee()
        assertNull("STATE_1 should complete cleanly without clicking 99+ or product titles, got $failure", failure)
        assertEquals(listOf("HOME_NOISY:Live & Video", "VIDEO_FEED:Unggah Video"), clickedNodes.toList())
        assertEquals("CAMERA", screen)
    }

    @Test
    fun captchaAppearingMidHumanDelayCausesZeroTouchInstantAbort() = runBlocking {
        var captchaVisible = false
        val touchCount = AtomicInteger(0)

        val bridge = object : ShopeeAutomationBridge {
            override fun isServiceConnected(): Boolean = true
            override fun launchShopeeApp(): Boolean = true
            override fun getCurrentSnapshot(): UiNodeSnapshot = if (captchaVisible) {
                UiNodeSnapshot(
                    nodePath = "0",
                    children = listOf(
                        UiNodeSnapshot(nodePath = "0.0", text = "Geser untuk melengkapi gambar"),
                    ),
                )
            } else {
                UiNodeSnapshot(
                    nodePath = "0",
                    children = listOf(
                        UiNodeSnapshot(nodePath = "0.0", text = "Live & Video", isClickable = true),
                    ),
                )
            }

            override suspend fun clickNode(node: UiNodeSnapshot): Boolean {
                touchCount.incrementAndGet()
                return true
            }

            override suspend fun tapBoundsWithJitter(bounds: NodeBounds): Boolean = true
            override suspend fun setTextOnNode(node: UiNodeSnapshot, text: String): Boolean = true
            override fun performBack(): Boolean = true
            override fun performHome(): Boolean = true
            override suspend fun awaitNextScreenUpdate(timeoutMs: Long) {}
        }

        // Simulate Captcha appearing RIGHT DURING humanDelay()!
        val humanizer = Humanizer(SecureRandom()) {
            captchaVisible = true
        }

        val sm = AutopilotStateMachine(
            bridge = bridge,
            humanizer = humanizer,
            mediaStoreHelper = mediaStoreHelper,
            repository = repository,
            timeouts = StateMachineTimeouts(state1LaunchShopeeMs = 1_500L, pollIntervalMs = 10L),
        )

        val item = seedItemWithProducts("q-mid-delay-captcha", seq = 52L, productCount = 1)
        val result = sm.executeUpload(item) { _, _, _ -> }

        assertTrue(
            "Expected CaptchaOrLoginAborted when Captcha pops up during humanDelay, got $result",
            result is StateMachineExecutionResult.CaptchaOrLoginAborted,
        )
        assertEquals("MUST perform ZERO touches once Captcha appears mid-humanDelay", 0, touchCount.get())

        // Also verify CaptchaLoginDetector catches Indonesian "No. Handphone" + "Masuk" login screen
        val loginScreen = UiNodeSnapshot(
            nodePath = "0",
            children = listOf(
                UiNodeSnapshot(nodePath = "0.0", text = "No. Handphone / Email"),
                UiNodeSnapshot(nodePath = "0.1", text = "Masuk", isClickable = true),
            ),
        )
        val loginHit = CaptchaLoginDetector.detect(loginScreen)
        assertNotNull("Login screen with 'No. Handphone' + 'Masuk' must be detected", loginHit)
        assertEquals("Masuk", loginHit!!.matchedKeyword)
    }

    @Test
    fun emergencyStopAtState7CompletionBoundaryNeverRevertsCompletedItem() = runBlocking {
        val item = seedItemWithProducts("q-stop-race-7", seq = 53L, productCount = 1)
        var capturedStopButton: View? = null

        val host = object : OverlayWindowHost {
            override fun canDrawOverlays(): Boolean = true
            override fun attachView(view: View, params: WindowManager.LayoutParams): Boolean {
                view.findViewWithTag<View>(OverlayCountdownManager.TAG_BTN_PROCEED)?.performClick()
                view.findViewWithTag<View>(OverlayCountdownManager.TAG_BTN_STOP)?.let {
                    capturedStopButton = it
                }
                return true
            }

            override fun detachView(view: View) {}
        }
        val overlayManager = OverlayCountdownManager(context, host, Dispatchers.Unconfined)

        // Runner simulates STATE_7 marking 'completed' in Room and deleting staging MP4,
        // and user tapping [STOP] RIGHT at the return boundary!
        val runner = object : AutopilotStateMachineRunner {
            override suspend fun executeUpload(
                itemWithProducts: QueueItemWithProducts,
                onStepProgress: suspend (Int, Int, String) -> Unit,
            ): StateMachineExecutionResult {
                repository.updateQueueStatusOfflineFirst(
                    queueId = itemWithProducts.item.id,
                    newStatus = "completed",
                    postedAtIso = CanonicalTimestamp.formatUtc(fixedNow),
                )
                mediaStoreHelper.deletePublishedAndStagingFiles(
                    queueId = itemWithProducts.item.id,
                    localFilePath = itemWithProducts.item.localFilePath,
                )
                // User taps [STOP] right at the exact moment STATE_7 finishes!
                capturedStopButton?.performClick()
                return StateMachineExecutionResult.Completed(attachedProductsCount = 1, totalProductsCount = 1)
            }
        }

        val handler = Phase7AutopilotExecutionHandler(
            overlayManager = overlayManager,
            stateMachineRunner = runner,
            repository = repository,
            mediaStoreHelper = mediaStoreHelper,
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = NoOpPreDownloadScheduler,
            notificationHelper = notificationHelper,
            clockProvider = { fixedNow },
            random = Random(1L),
            wakeLockReleaser = {},
            transientRetryCoordinator = retryCoordinator,
            countdownSeconds = 1,
            countdownTickMs = 1L,
        )

        handler.onReadyToExecute(item, triggerSource = "exact_alarm")

        val stored = db.queueDao().getQueueWithProducts(item.item.id)!!.item
        assertEquals("Completed item must NEVER be reverted to 'ready' by boundary [STOP]", "completed", stored.status)
        val logs = db.logDao().observeRecentLogs(20).first()
        assertFalse(
            "Must NOT record USER_ABORTED_STOP for an already-completed video",
            logs.any { it.stepName == Phase7AutopilotExecutionHandler.STEP_USER_ABORTED_STOP },
        )

        // Also directly assert DAO SQL guard refuses reverting completed item
        val affected = db.queueDao().revertProcessingToReadyAfterStop(
            queueId = item.item.id,
            updatedAt = CanonicalTimestamp.formatUtc(fixedNow),
        )
        assertEquals(0, affected)
        assertEquals("completed", db.queueDao().getQueueWithProducts(item.item.id)!!.item.status)
    }

    @Test
    fun state2WaitsForSlowGalleryLoadBeforeSkippingVideoTabAndPropagatesCancellation() = runBlocking {
        val item = seedItemWithProducts("q-slow-gallery", seq = 54L, productCount = 1)
        var pollCount = 0
        var stage = "CAMERA"
        val clickedLabels = CopyOnWriteArrayList<String>()

        val bridge = object : ShopeeAutomationBridge {
            override fun isServiceConnected(): Boolean = true
            override fun launchShopeeApp(): Boolean = true
            override fun getCurrentSnapshot(): UiNodeSnapshot = when (stage) {
                "CAMERA" -> UiNodeSnapshot(
                    nodePath = "0",
                    children = listOf(UiNodeSnapshot(nodePath = "0.0", text = "Galeri", isClickable = true)),
                )

                "GALLERY_LOADING" -> {
                    pollCount++
                    if (pollCount >= 2) {
                        stage = "GALLERY_LOADED"
                    }
                    // Loading spinner: neither Video tab nor grid is visible yet
                    UiNodeSnapshot(
                        nodePath = "0",
                        children = listOf(UiNodeSnapshot(nodePath = "0.0", text = "Memuat...")),
                    )
                }

                "GALLERY_LOADED" -> UiNodeSnapshot(
                    nodePath = "0",
                    children = listOf(
                        UiNodeSnapshot(nodePath = "0.0", text = "Video", isClickable = true),
                        UiNodeSnapshot(
                            nodePath = "0.1",
                            className = "androidx.recyclerview.widget.RecyclerView",
                            children = listOf(
                                UiNodeSnapshot(
                                    nodePath = "0.1.0",
                                    contentDescription = "Photo #1",
                                    isClickable = true,
                                    bounds = NodeBounds(0, 200, 320, 520),
                                ),
                            ),
                        ),
                    ),
                )

                "GALLERY_VIDEO_ONLY" -> UiNodeSnapshot(
                    nodePath = "0",
                    children = listOf(
                        UiNodeSnapshot(
                            nodePath = "0.1",
                            className = "androidx.recyclerview.widget.RecyclerView",
                            children = listOf(
                                UiNodeSnapshot(
                                    nodePath = "0.1.0",
                                    contentDescription = "Video #1",
                                    isClickable = true,
                                    bounds = NodeBounds(0, 200, 320, 520),
                                ),
                            ),
                        ),
                    ),
                )

                else -> UiNodeSnapshot(
                    nodePath = "0",
                    children = listOf(UiNodeSnapshot(nodePath = "0.0", text = "Lanjutkan", isClickable = true)),
                )
            }

            override suspend fun clickNode(node: UiNodeSnapshot): Boolean {
                val label = node.text ?: node.contentDescription ?: node.nodePath
                clickedLabels.add(label)
                when (stage) {
                    "CAMERA" -> stage = "GALLERY_LOADING"
                    "GALLERY_LOADED" -> if (node.text == "Video") stage = "GALLERY_VIDEO_ONLY"
                    "GALLERY_VIDEO_ONLY" -> stage = "GALLERY_SELECTED"
                }
                return true
            }

            override suspend fun tapBoundsWithJitter(bounds: NodeBounds): Boolean = true
            override suspend fun setTextOnNode(node: UiNodeSnapshot, text: String): Boolean = true
            override fun performBack(): Boolean = true
            override fun performHome(): Boolean = true
            override suspend fun awaitNextScreenUpdate(timeoutMs: Long) {}
        }

        val sm = AutopilotStateMachine(
            bridge = bridge,
            humanizer = Humanizer(SecureRandom()) {},
            mediaStoreHelper = mediaStoreHelper,
            repository = repository,
            timeouts = StateMachineTimeouts(
                state2PickGalleryMs = 2_000L,
                jitSettleDelayMs = 0L,
                pollIntervalMs = 10L,
            ),
        )

        val err = sm.runState2PickGalleryVideo(item.item.id, item.item.localFilePath)
        assertNull("STATE_2 should wait for slow gallery load & tap Video tab, got $err", err)
        assertEquals(listOf("Galeri", "Video", "Video #1", "Lanjutkan"), clickedLabels.toList())

        // Verify CancellationException during JIT settle delay is NOT swallowed as TransientFailure
        val slowJitSm = AutopilotStateMachine(
            bridge = bridge,
            humanizer = Humanizer(SecureRandom()) {},
            mediaStoreHelper = mediaStoreHelper,
            repository = repository,
            timeouts = StateMachineTimeouts(jitSettleDelayMs = 5_000L),
        )
        val job = async {
            slowJitSm.runState2PickGalleryVideo(item.item.id, item.item.localFilePath)
        }
        delay(30L)
        job.cancel(CancellationException("External cancellation"))
        var caughtCancellation = false
        try {
            job.await()
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue("CancellationException during JIT MediaStore publish must propagate", caughtCancellation)
    }

    @Test
    fun state5ClassifiesPartialProductTimeoutAsTransientFailureAndPollsThroughBriefAnimation() = runBlocking {
        val item = seedItemWithProducts("q-state5-partial-timeout", seq = 55L, productCount = 2)
        val queriesSeen = CopyOnWriteArrayList<String>()
        var productIndex = 0
        var animationPolls = 0

        val bridge = object : ShopeeAutomationBridge {
            override fun isServiceConnected(): Boolean = true
            override fun launchShopeeApp(): Boolean = true
            override fun getCurrentSnapshot(): UiNodeSnapshot {
                // Product #1: picker loads cleanly, returns 0 results
                if (productIndex == 0) {
                    return UiNodeSnapshot(
                        nodePath = "0",
                        children = listOf(
                            UiNodeSnapshot(
                                nodePath = "0.0",
                                className = "android.widget.EditText",
                                hintText = "Cari produk",
                                isEditable = true,
                                isClickable = true,
                            ),
                        ),
                    )
                }
                // Product #2: UI freezes / search input disappears completely (simulating network freeze)
                animationPolls++
                return UiNodeSnapshot(
                    nodePath = "0",
                    children = listOf(UiNodeSnapshot(nodePath = "0.0", text = "Menghubungkan ulang...")),
                )
            }

            override suspend fun clickNode(node: UiNodeSnapshot): Boolean = true
            override suspend fun tapBoundsWithJitter(bounds: NodeBounds): Boolean = true
            override suspend fun setTextOnNode(node: UiNodeSnapshot, text: String): Boolean {
                queriesSeen.add(text)
                // After both queries for product #1 finish, advance to frozen product #2
                if (queriesSeen.size >= 2) {
                    productIndex = 1
                }
                return true
            }

            override fun performBack(): Boolean = true
            override fun performHome(): Boolean = true
            override suspend fun awaitNextScreenUpdate(timeoutMs: Long) {
                delay(10L)
            }
        }

        val sm = AutopilotStateMachine(
            bridge = bridge,
            humanizer = Humanizer(SecureRandom()) {},
            mediaStoreHelper = mediaStoreHelper,
            repository = repository,
            timeouts = StateMachineTimeouts(
                state5OpenPickerMs = 500L,
                state5PerProductMs = 120L,
                state5SearchResultMinDelayMs = 0L,
                state5SearchResultMaxDelayMs = 0L,
                pollIntervalMs = 10L,
            ),
        )

        val outcome = sm.runState5AttachProducts(item.item.id, item.item.sequenceNumber, item.products)
        assertTrue(
            "When 0 products attached AND at least 1 product timed out on UI/network, must return TransientFailure (not permanent ZeroProductsAborted), got $outcome",
            outcome is AutopilotStateMachine.State5Outcome.Failure &&
                outcome.result is StateMachineExecutionResult.TransientFailure,
        )
        assertTrue("Product #2 must have polled waiting for search input", animationPolls >= 2)
    }

    @Test
    fun logRedactorAndRepositoryScrubSpacedPlus62PhonesPasswordDescAndEnforceUtf8ByteCap() = runBlocking {
        // 1. Spaced and hyphenated +62 numbers must be redacted
        val spacedPhone = "Kontak WA: +62 812-3456-7890 atau +62-857-9988-7766"
        val redactedPhone = LogRedactor.redact(spacedPhone)
        assertFalse("Spaced +62 phone must NOT leak: $redactedPhone", redactedPhone.contains("812"))
        assertFalse("Hyphenated +62 phone must NOT leak: $redactedPhone", redactedPhone.contains("857"))
        assertTrue(redactedPhone.contains("[REDACTED_PHONE]"))

        // 2. Small-cap multi-byte UTF-8 truncation must NEVER exceed cap bytes
        val tinyTruncated = LogRedactor.truncateUtf8Bytes("🔥🔥🔥🔥🔥", maxUtf8Bytes = 5)
        assertTrue(
            "Small-cap UTF-8 truncation must stay <= 5 bytes, got ${tinyTruncated.toByteArray(Charsets.UTF_8).size}",
            tinyTruncated.toByteArray(Charsets.UTF_8).size <= 5,
        )
        assertEquals("🔥", tinyTruncated)

        // 3. Password node contentDescription must not leak in dumpRedactedNodeTree
        val pwTree = UiNodeSnapshot(
            nodePath = "0",
            children = listOf(
                UiNodeSnapshot(
                    nodePath = "0.0",
                    className = "android.widget.EditText",
                    text = "SecretPass99",
                    contentDescription = "SecretPass99",
                    isPassword = true,
                ),
            ),
        )
        val pwDump = NodeFinder.dumpRedactedNodeTree(pwTree)
        assertFalse("Password contentDescription must NOT leak", pwDump.contains("SecretPass99"))
        assertTrue(pwDump.contains("[REDACTED_PASSWORD]"))

        // 4. Repository recordLocalLogOfflineFirst enforces redactNodeDump (long digits + 4096 UTF-8 bytes)
        val hugeEmojiDump = "OTP 987654321 " + "🔥".repeat(2000)
        val savedLog = repository.recordLocalLogOfflineFirst(
            stepName = "TEST_RAW_DUMP",
            status = "info",
            message = "Testing repository-level S6 redaction",
            debugNodeDump = hugeEmojiDump,
        )
        val dumpBytes = savedLog.debugNodeDump!!.toByteArray(Charsets.UTF_8).size
        assertFalse("Long digits must be redacted at repository boundary", savedLog.debugNodeDump!!.contains("987654321"))
        assertTrue("Repository debugNodeDump must stay <= 4096 UTF-8 bytes, got $dumpBytes", dumpBytes <= 4096)
    }

    @Test
    fun findVisualPromoPopupCloseButtonMatchesExactLiveA53PopupAndTopRightVariantWithoutFalsePositives() {
        // 1. Exact Samsung A53 live dump structure (banner=[121,706,959,1823], unlabeled X=[489,1874,591,1975])
        val liveA53PopupTree = UiNodeSnapshot(
            nodePath = "0",
            className = "android.widget.FrameLayout",
            bounds = NodeBounds(0, 0, 1080, 2400),
            children = listOf(
                UiNodeSnapshot(
                    nodePath = "0.0",
                    className = "android.view.ViewGroup",
                    bounds = NodeBounds(0, 0, 1080, 2358),
                    children = listOf(
                        UiNodeSnapshot(
                            nodePath = "0.0.0",
                            className = "android.view.ViewGroup",
                            isClickable = true,
                            bounds = NodeBounds(121, 706, 959, 1823),
                            children = listOf(
                                UiNodeSnapshot(
                                    nodePath = "0.0.0.0",
                                    className = "android.widget.ImageView",
                                    bounds = NodeBounds(121, 706, 959, 1823),
                                ),
                            ),
                        ),
                        UiNodeSnapshot(
                            nodePath = "0.0.1",
                            className = "android.widget.ImageView",
                            isClickable = false,
                            bounds = NodeBounds(489, 1874, 591, 1975),
                        ),
                    ),
                ),
            ),
        )
        val matchedBelow = NodeFinder.findVisualPromoPopupCloseButton(liveA53PopupTree)
        assertNotNull("Must detect unlabeled X icon below A53 ad banner", matchedBelow)
        assertEquals("0.0.1", matchedBelow!!.nodePath)
        assertEquals(NodeBounds(489, 1874, 591, 1975), matchedBelow.bounds)

        // 2. Top-right corner X button variant inside compact clickable wrapper
        val topRightPopupTree = UiNodeSnapshot(
            nodePath = "0",
            className = "android.widget.FrameLayout",
            bounds = NodeBounds(0, 0, 1080, 2400),
            children = listOf(
                UiNodeSnapshot(
                    nodePath = "0.0",
                    className = "android.view.ViewGroup",
                    bounds = NodeBounds(120, 620, 960, 1620),
                    children = listOf(
                        UiNodeSnapshot(
                            nodePath = "0.0.0",
                            className = "android.widget.ImageView",
                            bounds = NodeBounds(120, 620, 960, 1620),
                        ),
                    ),
                ),
                UiNodeSnapshot(
                    nodePath = "0.1",
                    className = "android.view.ViewGroup",
                    isClickable = true,
                    bounds = NodeBounds(880, 630, 952, 702),
                    children = listOf(
                        UiNodeSnapshot(
                            nodePath = "0.1.0",
                            className = "android.widget.ImageView",
                            isClickable = false,
                            bounds = NodeBounds(892, 642, 940, 690),
                        ),
                    ),
                ),
            ),
        )
        val matchedTopRight = NodeFinder.findVisualPromoPopupCloseButton(topRightPopupTree)
        assertNotNull("Must detect unlabeled top-right X icon on ad banner", matchedTopRight)
        assertEquals("0.1", matchedTopRight!!.nodePath)

        // 3. Normal screen without floating ad popup (wide feed card + small avatar icon) must return null
        val normalFeedTree = UiNodeSnapshot(
            nodePath = "0",
            className = "android.widget.FrameLayout",
            bounds = NodeBounds(0, 0, 1080, 2400),
            children = listOf(
                UiNodeSnapshot(
                    nodePath = "0.0",
                    className = "android.view.ViewGroup",
                    bounds = NodeBounds(0, 245, 1080, 1400),
                    children = listOf(
                        UiNodeSnapshot(
                            nodePath = "0.0.0",
                            className = "android.widget.ImageView",
                            bounds = NodeBounds(0, 245, 1080, 1400),
                        ),
                    ),
                ),
                UiNodeSnapshot(
                    nodePath = "0.1",
                    className = "android.widget.ImageView",
                    bounds = NodeBounds(489, 1420, 591, 1520),
                ),
            ),
        )
        assertNull(
            "Full-width feed card must NOT be misclassified as a centered ad popup",
            NodeFinder.findVisualPromoPopupCloseButton(normalFeedTree),
        )
    }

    @Test
    fun state1DismissesUnlabeledVisualAdPopupAndRecoversFromFullscreenPromoViaBack() = runBlocking {
        var screen = "HOME_VISUAL_POPUP"
        val clickedPaths = CopyOnWriteArrayList<String>()
        val backCount = AtomicInteger(0)

        val bridge = object : ShopeeAutomationBridge {
            override fun isServiceConnected(): Boolean = true
            override fun launchShopeeApp(): Boolean = true
            override fun getCurrentSnapshot(): UiNodeSnapshot = when (screen) {
                "HOME_VISUAL_POPUP" -> UiNodeSnapshot(
                    nodePath = "0",
                    className = "android.widget.FrameLayout",
                    bounds = NodeBounds(0, 0, 1080, 2400),
                    children = listOf(
                        UiNodeSnapshot(
                            nodePath = "0.0",
                            className = "android.widget.RelativeLayout",
                            viewIdResourceName = "com.shopee.id:id/home_view",
                            bounds = NodeBounds(0, 0, 1080, 2400),
                            children = listOf(
                                UiNodeSnapshot(
                                    nodePath = "0.0.0",
                                    className = "android.view.ViewGroup",
                                    isClickable = true,
                                    bounds = NodeBounds(121, 706, 959, 1823),
                                    children = listOf(
                                        UiNodeSnapshot(
                                            nodePath = "0.0.0.0",
                                            className = "android.widget.ImageView",
                                            bounds = NodeBounds(121, 706, 959, 1823),
                                        ),
                                    ),
                                ),
                                UiNodeSnapshot(
                                    nodePath = "0.0.1",
                                    className = "android.widget.ImageView",
                                    isClickable = false,
                                    bounds = NodeBounds(489, 1874, 591, 1975),
                                ),
                            ),
                        ),
                    ),
                )

                "FULLSCREEN_PROMO" -> UiNodeSnapshot(
                    nodePath = "0",
                    className = "android.widget.FrameLayout",
                    bounds = NodeBounds(0, 0, 1080, 2400),
                    children = listOf(
                        UiNodeSnapshot(
                            nodePath = "0.0",
                            className = "android.widget.TextView",
                            text = "Panen Komisi Video EKSTRA +5%",
                            bounds = NodeBounds(135, 132, 996, 200),
                        ),
                    ),
                )

                "HOME_CLEAN" -> UiNodeSnapshot(
                    nodePath = "0",
                    className = "android.widget.FrameLayout",
                    bounds = NodeBounds(0, 0, 1080, 2400),
                    children = listOf(
                        UiNodeSnapshot(
                            nodePath = "0.0",
                            className = "android.widget.RelativeLayout",
                            viewIdResourceName = "com.shopee.id:id/home_view",
                            bounds = NodeBounds(0, 0, 1080, 2400),
                            children = listOf(
                                UiNodeSnapshot(
                                    nodePath = "0.0.0",
                                    className = "android.widget.TextView",
                                    text = "Live & Video",
                                    isClickable = true,
                                    bounds = NodeBounds(420, 2140, 620, 2240),
                                ),
                            ),
                        ),
                    ),
                )

                "VIDEO_FEED" -> UiNodeSnapshot(
                    nodePath = "0",
                    children = listOf(
                        UiNodeSnapshot(
                            nodePath = "0.0",
                            className = "android.widget.TextView",
                            text = "Buat Video",
                            isClickable = true,
                        ),
                    ),
                )

                else -> UiNodeSnapshot(
                    nodePath = "0",
                    children = listOf(
                        UiNodeSnapshot(
                            nodePath = "0.0",
                            className = "android.widget.TextView",
                            text = "Galeri",
                            isClickable = true,
                        ),
                    ),
                )
            }

            override suspend fun clickNode(node: UiNodeSnapshot): Boolean {
                clickedPaths.add("$screen:${node.nodePath}")
                when (screen) {
                    "HOME_VISUAL_POPUP" -> if (node.nodePath == "0.0.1") screen = "FULLSCREEN_PROMO"
                    "HOME_CLEAN" -> if (node.text == "Live & Video") screen = "VIDEO_FEED"
                    "VIDEO_FEED" -> if (node.text == "Buat Video") screen = "CAMERA"
                }
                return true
            }

            override suspend fun tapBoundsWithJitter(bounds: NodeBounds): Boolean = true
            override suspend fun setTextOnNode(node: UiNodeSnapshot, text: String): Boolean = true
            override fun performBack(): Boolean {
                backCount.incrementAndGet()
                if (screen == "FULLSCREEN_PROMO") {
                    screen = "HOME_CLEAN"
                }
                return true
            }

            override fun performHome(): Boolean = true
            override suspend fun awaitNextScreenUpdate(timeoutMs: Long) {}
        }

        val sm = AutopilotStateMachine(
            bridge = bridge,
            humanizer = Humanizer(SecureRandom()) {},
            mediaStoreHelper = mediaStoreHelper,
            repository = repository,
            timeouts = StateMachineTimeouts(state1LaunchShopeeMs = 3_000L, pollIntervalMs = 10L),
        )

        val failure = sm.runState1LaunchShopee()
        assertNull("STATE_1 must dismiss visual X popup and Back out of fullscreen promo, got $failure", failure)
        assertTrue("Expected unlabeled popup X (0.0.1) to be clicked", clickedPaths.contains("HOME_VISUAL_POPUP:0.0.1"))
        assertEquals(1, backCount.get())
        assertEquals("CAMERA", screen)
    }

    @Test
    fun formatLogForClipboardAndFormatQueueErrorForClipboardIncludeTitleAndRedactedBody() {
        val now = Instant.parse("2026-12-17T07:20:00Z")
        val log = LogEntity(
            id = "log-copy-1",
            deviceId = "dev-a53",
            queueItemId = "q-35",
            stepName = "STATE_1_LAUNCH_SHOPEE",
            status = "error",
            message = "Watchdog timeout hubungi +62 812-9999-8888 saldo Rp 150.000",
            debugNodeDump = "[0] FrameLayout OTP 12345678\n  [0.0] TextView txt=\"Panen\"",
            isRead = false,
            createdAt = "2026-12-17T07:19:30Z",
        )

        val copiedLog = formatLogForClipboard(log, nowInstant = now)
        assertTrue(copiedLog.startsWith("[Error] STATE_1_LAUNCH_SHOPEE\n"))
        assertTrue(copiedLog.contains("Waktu:"))
        assertTrue(copiedLog.contains("Watchdog timeout"))
        assertTrue(copiedLog.contains("--- Debug Node Dump ---"))
        assertTrue(copiedLog.contains("[0] FrameLayout"))
        assertFalse("Phone must be redacted in copied log", copiedLog.contains("9999"))
        assertFalse("Rp amount must be redacted in copied log", copiedLog.contains("150.000"))
        assertFalse("Long digits in dump must be redacted", copiedLog.contains("12345678"))

        val failedQueueItem = QueueEntity(
            id = "q-35",
            ownerId = "owner-1",
            targetDeviceId = "dev-a53",
            sequenceNumber = 35L,
            tiktokUrl = "https://vt.tiktok.com/ZSGucbqm8/",
            videoTitle = "Baju Polkadot Korea",
            scheduledAt = "2026-12-17T07:15:00Z",
            status = "failed",
            errorMessage = "Watchdog timeout user@example.com",
            createdAt = "2026-12-17T07:00:00Z",
            updatedAt = "2026-12-17T07:17:00Z",
        )
        val copiedQueueErr = formatQueueErrorForClipboard(failedQueueItem)
        assertTrue(copiedQueueErr.contains("[Error] Video #35 — Baju Polkadot Korea"))
        assertFalse("Email must be redacted in copied queue error", copiedQueueErr.contains("user@example.com"))
        assertTrue(copiedQueueErr.contains("[REDACTED_EMAIL]"))
    }
}
