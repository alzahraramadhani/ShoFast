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
import com.shofast.app.ShoFastApplication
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
import com.shofast.app.domain.autopilot.OverlayCountdownManager
import com.shofast.app.domain.autopilot.OverlayWindowHost
import com.shofast.app.domain.autopilot.Phase7AutopilotExecutionHandler
import com.shofast.app.domain.autopilot.StateMachineExecutionResult
import com.shofast.app.domain.autopilot.TransientRetryCoordinator
import com.shofast.app.domain.autopilot.TransientRetryOutcome
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import dagger.Lazy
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
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CaptchaRetryAndCrashRecoveryTest {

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
        private var nextId = 80L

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
    private lateinit var notificationHelper: AutopilotNotificationHelper
    private lateinit var retryCoordinator: TransientRetryCoordinator
    private lateinit var exactAlarmScheduler: ExactAlarmScheduler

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
            deviceToken = "shofast_75_test_token_0123456789abcdef",
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        db = Room.inMemoryDatabaseBuilder(context, ShoFastDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        mediaPlatform = FakeMediaStorePlatform(File(context.cacheDir, "legacy_7_5"))
        val testPrefs = context.getSharedPreferences("test_media_7_5", Context.MODE_PRIVATE)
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
            random = Random(13L),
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

    private suspend fun seedSettings(autoRetryMax: Int = 2) {
        db.deviceSettingsDao().upsert(
            DeviceSettingsEntity(
                deviceId = deviceA53,
                settingsId = "set-a53",
                windowStartTime = "09:00:00",
                windowEndTime = "17:00:00",
                dailyVideoQuota = 5,
                minCooldownMinutes = 45,
                autoRetryMax = autoRetryMax,
                updatedAt = CanonicalTimestamp.formatUtc(fixedNow),
            ),
        )
    }

    private suspend fun seedQueueItem(
        queueId: String,
        seq: Long,
        status: String = "ready",
        retryCount: Int = 0,
        isImmediate: Boolean = true,
        updatedAt: Instant = fixedNow,
    ): QueueEntity {
        val stagingFile = mediaStoreHelper.resolveStagingVideoFile(queueId).apply {
            writeBytes("STAGED_VIDEO_7_5".toByteArray())
        }
        val item = QueueEntity(
            id = queueId,
            sequenceNumber = seq,
            ownerId = "owner-1",
            targetDeviceId = deviceA53,
            tiktokUrl = "https://www.tiktok.com/@creator/video/740000000$seq",
            videoTitle = "Video #$seq",
            localFilePath = stagingFile.absolutePath,
            isImmediate = isImmediate,
            scheduledAt = CanonicalTimestamp.formatUtc(fixedNow),
            status = status,
            retryCount = retryCount,
            createdAt = CanonicalTimestamp.formatUtc(fixedNow.minusSeconds(3600)),
            updatedAt = CanonicalTimestamp.formatUtc(updatedAt),
        )
        db.queueDao().upsertQueueItem(item)
        return item
    }

    @Test
    fun captchaLoginDetectorFiltersEditTextHintsAndFeedSwipeWhileCatchingRealCaptchaAndLogin() {
        // 1. Safe screen: EditText with tricky words + normal feed swipe hint + shopping cart text
        val safeTree = UiNodeSnapshot(
            nodePath = "0",
            children = listOf(
                UiNodeSnapshot(
                    nodePath = "0.0",
                    className = "android.widget.EditText",
                    isEditable = true,
                    text = "Masuk keranjang! Geser ke kanan untuk verifikasi kualitas, login link di bio!",
                    hintText = "Masukkan deskripsi verifikasi",
                ),
                UiNodeSnapshot(
                    nodePath = "0.1",
                    className = "android.widget.TextView",
                    text = "Geser ke atas untuk video berikutnya",
                ),
                UiNodeSnapshot(
                    nodePath = "0.2",
                    className = "android.widget.TextView",
                    text = "Termasuk gratis ongkir — Masuk keranjang sekarang",
                ),
                UiNodeSnapshot(
                    nodePath = "0.3",
                    packageName = "com.shofast.app",
                    className = "android.widget.TextView",
                    text = "Verifikasi Captcha Debug Label",
                ),
            ),
        )
        assertNull("Normal EditText, feed swipe, cart text, and own overlay must NEVER false-trigger", CaptchaLoginDetector.detect(safeTree))

        // 2. Real Captcha slider puzzle
        val captchaSliderTree = UiNodeSnapshot(
            nodePath = "0",
            children = listOf(
                UiNodeSnapshot(nodePath = "0.0", text = "Geser untuk menyelesaikan gambar"),
                UiNodeSnapshot(nodePath = "0.1", text = "Verifikasi Keamanan"),
            ),
        )
        val sliderHit = CaptchaLoginDetector.detect(captchaSliderTree)
        assertNotNull(sliderHit)
        assertEquals("Verifikasi", sliderHit!!.matchedKeyword)

        // 3. Real Geser puzzle without the word Verifikasi
        val geserPuzzleOnlyTree = UiNodeSnapshot(
            nodePath = "0",
            children = listOf(
                UiNodeSnapshot(nodePath = "0.0", text = "Geser potongan ke kanan untuk melanjutkan"),
            ),
        )
        val geserHit = CaptchaLoginDetector.detect(geserPuzzleOnlyTree)
        assertNotNull(geserHit)
        assertEquals("Geser", geserHit!!.matchedKeyword)

        // 4. Real Shopee Login screen ("Masuk" button + password field)
        val loginScreenTree = UiNodeSnapshot(
            nodePath = "0",
            children = listOf(
                UiNodeSnapshot(nodePath = "0.0", className = "android.widget.EditText", isEditable = true, isPassword = true),
                UiNodeSnapshot(nodePath = "0.1", className = "android.widget.Button", text = "Masuk", isClickable = true),
            ),
        )
        val loginHit = CaptchaLoginDetector.detect(loginScreenTree)
        assertNotNull(loginHit)
        assertEquals("Masuk", loginHit!!.matchedKeyword)
    }

    @Test
    fun captchaMidUploadPerformsInstantZeroTouchAbortWithNoRetryRedNotificationAndRedactedDump() = runBlocking {
        seedSettings(autoRetryMax = 2)
        val item = seedQueueItem("q-captcha-1", seq = 70L, status = "ready", retryCount = 0)
        val stagingFile = File(item.localFilePath!!)
        // Pre-publish JIT copy & arm alarm to confirm both are cleaned/canceled on Captcha abort
        mediaStoreHelper.publishJustInTimeToMediaStore(item.id, stagingFile, settleDelayMs = 0L)
        exactAlarmScheduler.scheduleExactAlarm(item.id, fixedNow.plusSeconds(600).toEpochMilli())

        val tapsAttempted = AtomicInteger(0)
        val backAttempted = AtomicInteger(0)
        val wakeLockReleases = AtomicInteger(0)

        val captchaBridge = object : ShopeeAutomationBridge {
            override fun isServiceConnected(): Boolean = true
            override fun launchShopeeApp(): Boolean = true
            override fun getCurrentSnapshot(): UiNodeSnapshot = UiNodeSnapshot(
                nodePath = "0",
                children = listOf(
                    UiNodeSnapshot(nodePath = "0.0", text = "Verifikasi Keamanan Captcha — Akun Rp 500.000"),
                    UiNodeSnapshot(nodePath = "0.1", text = "Live & Video", isClickable = true),
                ),
            )

            override suspend fun clickNode(node: UiNodeSnapshot): Boolean {
                tapsAttempted.incrementAndGet()
                return true
            }

            override suspend fun tapBoundsWithJitter(bounds: NodeBounds): Boolean {
                tapsAttempted.incrementAndGet()
                return true
            }

            override suspend fun setTextOnNode(node: UiNodeSnapshot, text: String): Boolean = true
            override fun performBack(): Boolean {
                backAttempted.incrementAndGet()
                return true
            }

            override fun performHome(): Boolean = true
            override suspend fun awaitNextScreenUpdate(timeoutMs: Long) {
                delay(5L)
            }
        }

        val sm = AutopilotStateMachine(
            bridge = captchaBridge,
            humanizer = Humanizer(SecureRandom()) {},
            mediaStoreHelper = mediaStoreHelper,
            repository = repository,
            deviceSettingsDao = db.deviceSettingsDao(),
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = NoOpPreDownloadScheduler,
            clockProvider = { fixedNow },
            timeouts = StateMachineTimeouts(pollIntervalMs = 10L, jitSettleDelayMs = 0L),
        )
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
            preDownloadScheduler = NoOpPreDownloadScheduler,
            notificationHelper = notificationHelper,
            clockProvider = { fixedNow },
            random = Random(5L),
            wakeLockReleaser = { wakeLockReleases.incrementAndGet() },
            countdownSeconds = 10,
            countdownTickMs = 10L,
            transientRetryCoordinator = retryCoordinator,
        )

        handler.onReadyToExecute(QueueItemWithProducts(item, emptyList()), "exact_alarm")

        // Instant zero-touch guarantees!
        assertEquals("MUST NOT tap anything after Captcha detected", 0, tapsAttempted.get())
        assertEquals("MUST NOT press Back after Captcha detected", 0, backAttempted.get())
        assertEquals("WakeLock must be released on Captcha abort", 1, wakeLockReleases.get())

        val after = db.queueDao().getQueueWithProducts("q-captcha-1")!!.item
        assertEquals("failed", after.status)
        assertEquals("retryCount must NEVER be incremented on Captcha/Login abort", 0, after.retryCount)
        assertFalse(after.isImmediate)
        assertTrue(alarmPlatform.canceled.contains("q-captcha-1"))
        assertNull("JIT MediaStore copy must be cleaned up on Captcha abort", mediaStoreHelper.getPublishedMediaUri("q-captcha-1"))
        assertTrue("Staging MP4 must stay preserved", stagingFile.exists())

        val logs = db.logDao().observeRecentLogs(10).first()
        val captchaLog = logs.firstOrNull { it.stepName == Phase7AutopilotExecutionHandler.STEP_CAPTCHA_LOGIN_ABORT }
        assertNotNull(captchaLog)
        assertEquals("error", captchaLog!!.status)
        assertFalse("PII amount must be redacted in Captcha node dump", captchaLog.debugNodeDump.orEmpty().contains("500.000"))

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val postedNotif = shadowOf(nm).allNotifications.lastOrNull()
        assertNotNull("Red high-priority notification must be posted on Captcha abort", postedNotif)
        assertEquals(AutopilotNotificationHelper.COLOR_SHOFAST_RED, postedNotif!!.color)
    }

    @Test
    fun transientAutoRetrySchedules1Of2Then2Of2WithJitterThenMarksFailedAtLimit() = runBlocking {
        seedSettings(autoRetryMax = 2)
        val item0 = seedQueueItem("q-retry-seq", seq = 71L, status = "processing", retryCount = 0, isImmediate = true)
        val stagingFile = File(item0.localFilePath!!)

        // Attempt 1 (retry 0 -> 1/2)
        val r1 = retryCoordinator.handleTransientFailure(
            item = item0,
            stepName = AutopilotStateMachine.STEP_STATE_2_PICK_GALLERY_VIDEO,
            reason = "Watchdog timeout 25s",
            scheduleAlarm = { id, ms -> exactAlarmScheduler.scheduleExactAlarm(id, ms) },
            cancelAlarm = { id -> exactAlarmScheduler.cancelAlarm(id) },
        )
        assertTrue(r1 is TransientRetryOutcome.RetryScheduled)
        val s1 = r1 as TransientRetryOutcome.RetryScheduled
        assertEquals(1, s1.retryCount)
        val delta1 = s1.nextRetryAt.epochSecond - fixedNow.epochSecond
        assertTrue("Retry delay must be 320..390s (5m + 20..90s jitter), got $delta1", delta1 in 320L..390L)
        val after1 = db.queueDao().getQueueWithProducts("q-retry-seq")!!.item
        assertEquals("ready", after1.status)
        assertEquals(1, after1.retryCount)
        assertFalse("is_immediate must be cleared on transient retry", after1.isImmediate)
        assertEquals(s1.nextRetryAt.toEpochMilli(), alarmPlatform.armed["q-retry-seq"])

        // Attempt 2 (retry 1 -> 2/2)
        val r2 = retryCoordinator.handleTransientFailure(
            item = after1,
            stepName = AutopilotStateMachine.STEP_STATE_2_PICK_GALLERY_VIDEO,
            reason = "Watchdog timeout 25s",
            scheduleAlarm = { id, ms -> exactAlarmScheduler.scheduleExactAlarm(id, ms) },
            cancelAlarm = { id -> exactAlarmScheduler.cancelAlarm(id) },
        )
        assertTrue(r2 is TransientRetryOutcome.RetryScheduled)
        assertEquals(2, (r2 as TransientRetryOutcome.RetryScheduled).retryCount)

        // Attempt 3 (retry 2 >= max 2 -> failed!)
        val after2 = db.queueDao().getQueueWithProducts("q-retry-seq")!!.item
        val r3 = retryCoordinator.handleTransientFailure(
            item = after2,
            stepName = AutopilotStateMachine.STEP_STATE_2_PICK_GALLERY_VIDEO,
            reason = "Watchdog timeout 25s",
            scheduleAlarm = { id, ms -> exactAlarmScheduler.scheduleExactAlarm(id, ms) },
            cancelAlarm = { id -> exactAlarmScheduler.cancelAlarm(id) },
        )
        assertTrue(r3 is TransientRetryOutcome.MaxRetriesExceededFailed)
        val after3 = db.queueDao().getQueueWithProducts("q-retry-seq")!!.item
        assertEquals("failed", after3.status)
        assertEquals(2, after3.retryCount)
        assertFalse(after3.isImmediate)
        assertTrue(alarmPlatform.canceled.contains("q-retry-seq"))
        assertTrue("Staging MP4 must stay intact for manual Retry in tab Gagal", stagingFile.exists())
    }

    @Test
    fun coldStartupCrashRecoverySweepsOrphanJitRetriesUpToMaxThenFailsToPreventCrashLoops() = runBlocking {
        seedSettings(autoRetryMax = 2)
        // Item A: stuck > 5m at retryCount=0 with is_immediate=true and orphan JIT MediaStore copy
        val stuckRetryable = seedQueueItem(
            queueId = "q-crash-retryable",
            seq = 80L,
            status = "processing",
            retryCount = 0,
            isImmediate = true,
            updatedAt = fixedNow.minusSeconds(600), // 10 minutes stale
        )
        val stagingA = File(stuckRetryable.localFilePath!!)
        mediaStoreHelper.publishJustInTimeToMediaStore(stuckRetryable.id, stagingA, settleDelayMs = 0L)
        assertNotNull(mediaStoreHelper.getPublishedMediaUri(stuckRetryable.id))

        // Item B: stuck > 5m already at retryCount=2 (max retries exhausted -> must mark failed, not loop!)
        val stuckExhausted = seedQueueItem(
            queueId = "q-crash-exhausted",
            seq = 81L,
            status = "processing",
            retryCount = 2,
            isImmediate = true,
            updatedAt = fixedNow.minusSeconds(600),
        )
        val stagingB = File(stuckExhausted.localFilePath!!)
        mediaStoreHelper.publishJustInTimeToMediaStore(stuckExhausted.id, stagingB, settleDelayMs = 0L)

        // Simulate ShoFastApplication.runColdStartCrashRecovery()
        val app = ShoFastApplication().apply {
            exactAlarmScheduler = Lazy { this@CaptchaRetryAndCrashRecoveryTest.exactAlarmScheduler }
            mediaStoreHelper = Lazy { this@CaptchaRetryAndCrashRecoveryTest.mediaStoreHelper }
        }
        app.runColdStartCrashRecovery()

        // Item A: orphan JIT swept, is_immediate cleared, status=ready, retryCount=1, armed +5m+jitter
        assertNull(mediaStoreHelper.getPublishedMediaUri(stuckRetryable.id))
        assertTrue(stagingA.exists())
        val afterA = db.queueDao().getQueueWithProducts(stuckRetryable.id)!!.item
        assertEquals("ready", afterA.status)
        assertEquals(1, afterA.retryCount)
        assertFalse("Crash recovery must clear is_immediate=0", afterA.isImmediate)
        assertNotNull(alarmPlatform.armed[stuckRetryable.id])

        // Item B: orphan JIT swept, is_immediate cleared, status=failed (NO infinite crash loop!)
        assertNull(mediaStoreHelper.getPublishedMediaUri(stuckExhausted.id))
        assertTrue(stagingB.exists())
        val afterB = db.queueDao().getQueueWithProducts(stuckExhausted.id)!!.item
        assertEquals("failed", afterB.status)
        assertEquals(2, afterB.retryCount)
        assertFalse(afterB.isImmediate)
        assertFalse("Exhausted crash item must NOT be armed again", alarmPlatform.armed.containsKey(stuckExhausted.id))
    }
}
