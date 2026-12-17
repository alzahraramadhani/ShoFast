package com.shofast.app.domain.autopilot

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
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
import com.shofast.app.data.worker.PreDownloadScheduler
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import com.shofast.app.service.AutopilotForegroundService
import com.shofast.app.ui.wake.WakeActivity
import com.shofast.app.ui.wake.WakeScreenController
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.time.Instant
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WakeAndOverlayExecutionTest {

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
        val triggeredReasons = CopyOnWriteArrayList<String>()

        override fun enqueueImmediateSyncAndPreDownload(
            queueId: String?,
            expedited: Boolean,
            reason: String,
        ) {
            triggeredReasons.add(reason)
        }

        override fun ensurePeriodicSyncScheduled() {}
        override fun cancelAllWork() {}
    }

    private class FakeMediaStorePlatform(private val legacyDir: File) : MediaStorePlatformAdapter {
        override val sdkInt: Int = 34
        val published = LinkedHashMap<Uri, String>()
        val deletedUris = CopyOnWriteArrayList<Uri>()
        private var nextId = 100L

        override fun insertPendingVideo(values: ContentValues): Uri {
            val uri = Uri.parse("content://media/external_primary/video/media/${nextId++}")
            published[uri] = values.getAsString(" _display_name".trim()) ?: ""
            return uri
        }

        override fun openOutputStream(uri: Uri): OutputStream = ByteArrayOutputStream()
        override fun updateVideo(uri: Uri, values: ContentValues): Int = 1

        override fun deleteUri(uri: Uri): Int {
            deletedUris.add(uri)
            return if (published.remove(uri) != null) 1 else 0
        }

        override fun queryShoFastPublishedUris(displayNamePrefix: String): List<Pair<Uri, String>> =
            published.entries
                .filter { it.value.startsWith(displayNamePrefix) }
                .map { it.key to it.value }

        override fun resolveLegacyShoFastDirectory(): File = legacyDir
        override suspend fun scanFile(path: String, mimeType: String): Uri? = null
    }

    private class RecordingOverlayWindowHost(
        var canDraw: Boolean = true,
    ) : OverlayWindowHost {
        val attachedViews = CopyOnWriteArrayList<View>()
        val attachedParams = CopyOnWriteArrayList<WindowManager.LayoutParams>()
        val detachedViews = CopyOnWriteArrayList<View>()
        var onAttachCallback: ((View, WindowManager.LayoutParams) -> Unit)? = null

        override fun canDrawOverlays(): Boolean = canDraw

        override fun attachView(view: View, params: WindowManager.LayoutParams): Boolean {
            if (!canDraw) return false
            attachedViews.add(view)
            attachedParams.add(params)
            onAttachCallback?.invoke(view, params)
            return true
        }

        override fun detachView(view: View) {
            detachedViews.add(view)
        }

        val currentView: View?
            get() = attachedViews.lastOrNull()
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
    private lateinit var retryCoordinator: TransientRetryCoordinator

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val deviceA53 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val fixedNow = Instant.parse("2026-12-16T03:00:00Z") // 10:00 WIB

    @Before
    fun setUp() {
        WakeActivity.resetStateForTest()
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        prefs = SecurePrefsManager(aead, MapBackend(), ServerUrlValidator())
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = "shofast_overlay_test_token_0123456789abcdef",
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )

        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, ShoFastDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        mediaPlatform = FakeMediaStorePlatform(File(context.cacheDir, "legacy_shofast_test"))
        val testMediaPrefs = context.getSharedPreferences("test_media_prefs_7_1", Context.MODE_PRIVATE)
        testMediaPrefs.edit().clear().apply()
        mediaStoreHelper = MediaStoreHelper(
            context = context,
            platform = mediaPlatform,
            publishedPrefs = testMediaPrefs,
            clockEpochMsProvider = { fixedNow.toEpochMilli() },
        )
        mediaStoreHelper.getStagingVideoDirectory().listFiles()?.forEach { it.delete() }

        val mockHttp = HttpClient(MockEngine) {
            engine { addHandler { respond("{}", HttpStatusCode.ServiceUnavailable) } }
        }
        val apiClient = ShoFastApiClient(mockHttp, prefs, ServerUrlValidator())
        repository = ShoFastRepository(
            apiClient = apiClient,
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
            preDownloadScheduler = preDownloadScheduler,
            alarmPlatform = alarmPlatform,
            clockProvider = { fixedNow },
            activeQueueIdProvider = { null },
            transientRetryCoordinator = retryCoordinator,
        )
    }

    @After
    fun tearDown() {
        WakeActivity.resetStateForTest()
        db.close()
        mediaStoreHelper.getStagingVideoDirectory().listFiles()?.forEach { it.delete() }
    }

    private suspend fun seedSettingsAndItem(
        queueId: String = "q-overlay-1",
        seq: Long = 12L,
        isImmediate: Boolean = true,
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
            writeBytes("STAGED_VIDEO_PAYLOAD_BYTES".toByteArray())
        }
        val entity = QueueEntity(
            id = queueId,
            sequenceNumber = seq,
            ownerId = "owner-1",
            targetDeviceId = deviceA53,
            tiktokUrl = "https://www.tiktok.com/@creator/video/740000000012",
            videoTitle = "Raket Nyamuk Elektrik Lipat USB",
            localFilePath = stagingFile.absolutePath,
            isImmediate = isImmediate,
            scheduledAt = CanonicalTimestamp.formatUtc(fixedNow),
            status = "ready",
            createdAt = CanonicalTimestamp.formatUtc(fixedNow),
            updatedAt = CanonicalTimestamp.formatUtc(fixedNow),
        )
        db.queueDao().upsertQueueItem(entity)
        return QueueItemWithProducts(entity, emptyList())
    }

    @Test
    fun wakeActivityAppliesKeepScreenOnAndAutoFinishesWithoutFullScreenIntentPermission() {
        val pm = context.packageManager
        val pkgInfo = pm.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(
                (PackageManager.GET_PERMISSIONS or PackageManager.GET_ACTIVITIES).toLong(),
            ),
        )
        val perms = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertFalse(
            "USE_FULL_SCREEN_INTENT must remain absent to keep 5-permission UX clean",
            perms.contains("android.permission.USE_FULL_SCREEN_INTENT"),
        )
        val wakeInfo = pkgInfo.activities?.firstOrNull { it.name == WakeActivity::class.java.name }
        assertNotNull("WakeActivity must be declared in AndroidManifest", wakeInfo)
        assertFalse("WakeActivity must not be exported", wakeInfo!!.exported)

        val controller = Robolectric.buildActivity(
            WakeActivity::class.java,
            WakeActivity.buildWakeIntent(context),
        ).create()
        val activity = controller.get()
        assertTrue(
            "WakeActivity must keep screen on while lock-screen notification is shown",
            (activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0,
        )
        assertFalse(activity.isFinishing)

        WakeActivity.finishIfRunning()
        assertTrue("WakeActivity must auto-finish once dismissed", activity.isFinishing)
    }

    @Test
    fun foregroundServiceWakesLockScreenBeforeKeyguardPromptAndDismissesAfterUnlock() = runBlocking {
        val itemWithProducts = seedSettingsAndItem("q-wake-order", seq = 7L)
        val callOrder = CopyOnWriteArrayList<String>()

        val fakeWakeController = object : WakeScreenController {
            override fun wakeLockScreen() {
                callOrder.add("wake_start")
            }

            override fun dismissWakeActivity() {
                callOrder.add("wake_dismiss")
            }
        }
        val fakeKeyguard = KeyguardPromptManager(
            unlockMonitor = object : KeyguardUnlockMonitor {
                override fun isKeyguardLocked(): Boolean {
                    callOrder.add("keyguard_check")
                    return true
                }

                override suspend fun awaitUserPresent(graceWindowMs: Long): Boolean {
                    callOrder.add("keyguard_await_unlock")
                    return true
                }
            },
            notificationHelper = notificationHelper,
            repository = repository,
            exactAlarmScheduler = exactAlarmScheduler,
            transientRetryCoordinator = TransientRetryCoordinator(
                deviceSettingsDao = db.deviceSettingsDao(),
                repository = repository,
                mediaStoreHelper = mediaStoreHelper,
                notificationHelper = notificationHelper,
                clockProvider = { fixedNow },
                random = Random(1L),
            ),
            clockProvider = { fixedNow },
        )
        val recordingHandler = object : AutopilotExecutionHandler {
            override suspend fun onReadyToExecute(itemWithProducts: QueueItemWithProducts, triggerSource: String) {
                callOrder.add("overlay_execute")
            }
        }

        val service = Robolectric.buildService(AutopilotForegroundService::class.java).create().get().apply {
            queueDao = db.queueDao()
            securePrefs = prefs
            mediaStoreHelper = this@WakeAndOverlayExecutionTest.mediaStoreHelper
            preDownloadScheduler = this@WakeAndOverlayExecutionTest.preDownloadScheduler
            notificationHelper = this@WakeAndOverlayExecutionTest.notificationHelper
            keyguardPromptManager = fakeKeyguard
            executionHandler = recordingHandler
            wakeScreenControllerOverride = fakeWakeController
        }

        val executed = service.processQueueItem(itemWithProducts.item.id, "exact_alarm")
        assertTrue(executed)
        assertEquals(
            listOf("wake_start", "keyguard_check", "keyguard_await_unlock", "wake_dismiss", "overlay_execute"),
            callOrder,
        )
    }

    @Test
    fun overlayBatalRunsLocalRandomReschedulerPreservesStagingMp4DeletesJitCopyAndArmsAlarm() = runBlocking {
        val itemWithProducts = seedSettingsAndItem("q-batal-1", seq = 15L)
        val stagingFile = File(itemWithProducts.item.localFilePath!!)
        // Simulate a stray JIT MediaStore copy existing prior to [Batal]
        mediaStoreHelper.publishJustInTimeToMediaStore(
            queueId = "q-batal-1",
            stagingFile = stagingFile,
            settleDelayMs = 0L,
        )
        assertNotNull(mediaStoreHelper.getPublishedMediaUri("q-batal-1"))

        val windowHost = RecordingOverlayWindowHost(canDraw = true).apply {
            onAttachCallback = { view, params ->
                // Verify FLAG_KEEP_SCREEN_ON and top-center positioning
                assertTrue((params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)
                assertEquals(Gravity.TOP or Gravity.CENTER_HORIZONTAL, params.gravity)
                view.findViewWithTag<View>(OverlayCountdownManager.TAG_BTN_CANCEL)?.performClick()
            }
        }
        val overlayManager = OverlayCountdownManager(context, windowHost, Dispatchers.Unconfined)
        val handler = Phase7AutopilotExecutionHandler(
            overlayManager = overlayManager,
            stateMachineRunner = Phase7HandoffStateMachineRunner(repository),
            repository = repository,
            mediaStoreHelper = mediaStoreHelper,
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = preDownloadScheduler,
            notificationHelper = notificationHelper,
            clockProvider = { fixedNow },
            random = Random(42L),
            wakeLockReleaser = {},
            transientRetryCoordinator = retryCoordinator,
            countdownSeconds = 10,
            countdownTickMs = 10L,
        )

        handler.onReadyToExecute(itemWithProducts, "exact_alarm")

        // Staging MP4 MUST remain intact; JIT MediaStore copy MUST be deleted
        assertTrue("Staging MP4 must be preserved on [Batal]", stagingFile.exists())
        assertNull("JIT MediaStore copy must be deleted on [Batal]", mediaStoreHelper.getPublishedMediaUri("q-batal-1"))

        val updated = db.queueDao().getQueueWithProducts("q-batal-1")!!.item
        assertEquals("ready", updated.status)
        assertFalse("is_immediate must be cleared after [Batal] reschedule", updated.isImmediate)
        assertTrue(
            "New scheduled_at must be in the future after random reschedule",
            CanonicalTimestamp.parseInstantOrNull(updated.scheduledAt)!!.isAfter(fixedNow),
        )
        assertNotNull("ExactAlarm must be armed for rescheduled slot", alarmPlatform.armed["q-batal-1"])
        assertEquals(
            CanonicalTimestamp.parseInstantOrNull(updated.scheduledAt)!!.toEpochMilli(),
            alarmPlatform.armed["q-batal-1"],
        )

        val pendingMutations = db.pendingSyncDao().getPendingBatch(20)
        assertTrue(pendingMutations.any { it.mutationType == ShoFastRepository.MUTATION_QUEUE_RESCHEDULE && it.queueItemId == "q-batal-1" })
        assertTrue(preDownloadScheduler.triggeredReasons.contains("overlay_batal_reschedule"))
        assertFalse("Overlay must be detached cleanly", overlayManager.isOverlayAttached())
        assertEquals(1, windowHost.detachedViews.size)

        val logs = db.logDao().observeRecentLogs(10).first()
        assertTrue(logs.any { it.stepName == Phase7AutopilotExecutionHandler.STEP_OVERLAY_CANCEL_RESCHEDULED })
    }

    @Test
    fun overlayTunda5MenitReschedulesWithJitterPreservesStagingAndArmsAlarm() = runBlocking {
        val itemWithProducts = seedSettingsAndItem("q-snooze-1", seq = 18L)
        val stagingFile = File(itemWithProducts.item.localFilePath!!)

        val windowHost = RecordingOverlayWindowHost(canDraw = true).apply {
            onAttachCallback = { view, _ ->
                view.findViewWithTag<View>(OverlayCountdownManager.TAG_BTN_SNOOZE)?.performClick()
            }
        }
        val overlayManager = OverlayCountdownManager(context, windowHost, Dispatchers.Unconfined)
        val handler = Phase7AutopilotExecutionHandler(
            overlayManager = overlayManager,
            stateMachineRunner = Phase7HandoffStateMachineRunner(repository),
            repository = repository,
            mediaStoreHelper = mediaStoreHelper,
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = preDownloadScheduler,
            notificationHelper = notificationHelper,
            clockProvider = { fixedNow },
            random = Random(7L),
            wakeLockReleaser = {},
            transientRetryCoordinator = retryCoordinator,
            countdownSeconds = 10,
            countdownTickMs = 10L,
        )

        handler.onReadyToExecute(itemWithProducts, "exact_alarm")

        assertTrue("Staging MP4 must be preserved on [Tunda 5 Menit]", stagingFile.exists())
        val updated = db.queueDao().getQueueWithProducts("q-snooze-1")!!.item
        assertEquals("ready", updated.status)
        assertFalse(updated.isImmediate)

        val nextInstant = CanonicalTimestamp.parseInstantOrNull(updated.scheduledAt)!!
        val deltaSec = nextInstant.epochSecond - fixedNow.epochSecond
        assertTrue(
            "Snooze delay must be within 315..345 seconds (5m + 15..45s jitter), got $deltaSec",
            deltaSec in 315L..345L,
        )
        assertEquals(nextInstant.toEpochMilli(), alarmPlatform.armed["q-snooze-1"])
        assertTrue(preDownloadScheduler.triggeredReasons.contains("overlay_snooze_5m"))

        val logs = db.logDao().observeRecentLogs(10).first()
        assertTrue(logs.any { it.stepName == Phase7AutopilotExecutionHandler.STEP_OVERLAY_SNOOZE_5M })
    }

    @Test
    fun emergencyStopMidUploadHaltsExecutionReleasesWakeLockDeletesJitPreservesStagingRevertsReadyAndLogs() = runBlocking {
        val itemWithProducts = seedSettingsAndItem("q-stop-1", seq = 21L, isImmediate = true)
        val stagingFile = File(itemWithProducts.item.localFilePath!!)
        // Pre-arm a stale alarm so we verify [STOP] cancels it
        exactAlarmScheduler.scheduleExactAlarm("q-stop-1", fixedNow.plusSeconds(600).toEpochMilli())

        val wakeLockReleases = AtomicInteger(0)
        val runnerStarted = CompletableDeferred<Unit>()
        val hudAttached = CompletableDeferred<View>()

        val windowHost = RecordingOverlayWindowHost(canDraw = true).apply {
            onAttachCallback = { view, params ->
                assertTrue((params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0)
                when (view.tag) {
                    OverlayCountdownManager.TAG_COUNTDOWN_ROOT -> {
                        view.findViewWithTag<View>(OverlayCountdownManager.TAG_BTN_PROCEED)?.performClick()
                    }
                    OverlayCountdownManager.TAG_MINI_HUD_ROOT -> {
                        // Mini HUD must sit top-center away from Shopee's 4 corners
                        assertEquals(Gravity.TOP or Gravity.CENTER_HORIZONTAL, params.gravity)
                        hudAttached.complete(view)
                    }
                }
            }
        }

        val blockingRunner = object : AutopilotStateMachineRunner {
            override suspend fun executeUpload(
                itemWithProducts: QueueItemWithProducts,
                onStepProgress: suspend (step: Int, totalSteps: Int, label: String) -> Unit,
            ): StateMachineExecutionResult {
                // Publish JIT MediaStore copy mid-upload (simulating STATE_2)
                mediaStoreHelper.publishJustInTimeToMediaStore(
                    queueId = itemWithProducts.item.id,
                    stagingFile = stagingFile,
                    settleDelayMs = 0L,
                )
                onStepProgress(3, 7, "Editor Video...")
                runnerStarted.complete(Unit)
                awaitCancellation()
            }
        }

        val overlayManager = OverlayCountdownManager(context, windowHost, Dispatchers.Unconfined)
        val handler = Phase7AutopilotExecutionHandler(
            overlayManager = overlayManager,
            stateMachineRunner = blockingRunner,
            repository = repository,
            mediaStoreHelper = mediaStoreHelper,
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = preDownloadScheduler,
            notificationHelper = notificationHelper,
            clockProvider = { fixedNow },
            random = Random(3L),
            wakeLockReleaser = { wakeLockReleases.incrementAndGet() },
            transientRetryCoordinator = retryCoordinator,
            countdownSeconds = 10,
            countdownTickMs = 10L,
        )

        val execJob = async {
            handler.onReadyToExecute(itemWithProducts, "manual")
        }

        // Wait until Mini HUD is visible and state machine reached STATE_3 with JIT copy published
        val hudView = hudAttached.await()
        runnerStarted.await()
        assertEquals("3/7", hudView.findViewWithTag<TextView>(OverlayCountdownManager.TAG_HUD_STEP)?.text.toString())
        assertEquals("processing", db.queueDao().getQueueWithProducts("q-stop-1")!!.item.status)
        assertNotNull(mediaStoreHelper.getPublishedMediaUri("q-stop-1"))

        // Tap emergency red [STOP] button!
        hudView.findViewWithTag<View>(OverlayCountdownManager.TAG_BTN_STOP)?.performClick()
        execJob.await()

        assertEquals("WakeLock must be released immediately on [STOP]", 1, wakeLockReleases.get())
        assertFalse("Mini HUD must be detached after [STOP]", overlayManager.isOverlayAttached())
        assertNull("JIT MediaStore copy must be deleted inside NonCancellable on [STOP]", mediaStoreHelper.getPublishedMediaUri("q-stop-1"))
        assertTrue("App-private staging MP4 must be preserved on [STOP]", stagingFile.exists())
        assertTrue("Stale alarm must be canceled on [STOP]", alarmPlatform.canceled.contains("q-stop-1"))

        val after = db.queueDao().getQueueWithProducts("q-stop-1")!!.item
        assertEquals("ready", after.status)
        assertFalse("is_immediate must be reset to 0 after [STOP]", after.isImmediate)

        val logs = db.logDao().observeRecentLogs(10).first()
        assertTrue(logs.any { it.stepName == Phase7AutopilotExecutionHandler.STEP_USER_ABORTED_STOP && it.status == "warning" })
    }
}
