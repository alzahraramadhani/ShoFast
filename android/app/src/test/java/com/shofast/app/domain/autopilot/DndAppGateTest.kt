package com.shofast.app.domain.autopilot

import android.app.usage.UsageEvents
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.shofast.app.R
import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.DndAppsPreferences
import com.shofast.app.data.local.DndAppsStorageBackend
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.local.ShoFastDatabase
import com.shofast.app.data.media.MediaStoreHelper
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.data.worker.PreDownloadScheduler
import com.shofast.app.domain.accessibility.ShopeeSelectorRegistry
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import com.shofast.app.service.AutopilotForegroundService
import com.shofast.app.service.ShoFastAccessibilityService
import com.shofast.app.ui.wake.WakeScreenController
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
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
import java.io.File
import java.time.Instant
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DndAppGateTest {

    private class MapEncryptedBackend : EncryptedKeyValueBackend {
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

    private class InMemoryDndStorageBackend : DndAppsStorageBackend {
        var stored: Set<String> = emptySet()
        override fun getPackageSet(): Set<String> = stored
        override fun putPackageSet(packages: Set<String>) {
            stored = LinkedHashSet(packages)
        }
    }

    private class FakeForegroundAppDetector(
        var usagePermissionGranted: Boolean = true,
        var screenInteractive: Boolean = true,
        var foregroundSequence: MutableList<String?> = mutableListOf(null),
        val labels: Map<String, String> = mapOf(
            "com.bca.mybca" to "myBCA",
            "com.google.android.apps.maps" to "Google Maps",
            "com.sec.android.app.camera" to "Kamera",
        ),
    ) : ForegroundAppDetector {
        private var index = 0

        override fun hasUsageStatsPermission(): Boolean = usagePermissionGranted
        override fun isScreenInteractive(): Boolean = screenInteractive

        override fun detectForegroundPackage(): String? {
            if (foregroundSequence.isEmpty()) return null
            val idx = index.coerceAtMost(foregroundSequence.lastIndex)
            index++
            return foregroundSequence[idx]
        }

        override fun resolveAppLabel(packageName: String): String =
            labels[packageName] ?: packageName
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

        override fun enqueueImmediateSyncAndPreDownload(
            queueId: String?,
            expedited: Boolean,
            reason: String,
        ) {
            reasons.add(reason)
        }

        override fun ensurePeriodicSyncScheduled() {}
        override fun cancelAllWork() {}
    }

    private class RecordingWakeController : WakeScreenController {
        val wakeCalls = AtomicInteger(0)
        val dismissCalls = AtomicInteger(0)

        override fun wakeLockScreen() {
            wakeCalls.incrementAndGet()
        }

        override fun dismissWakeActivity() {
            dismissCalls.incrementAndGet()
        }
    }

    private class RecordingExecutionHandler : AutopilotExecutionHandler {
        val executedQueueIds = CopyOnWriteArrayList<String>()
        override suspend fun onReadyToExecute(itemWithProducts: QueueItemWithProducts, triggerSource: String) {
            executedQueueIds.add(itemWithProducts.item.id)
        }
    }

    private lateinit var context: Context
    private lateinit var db: ShoFastDatabase
    private lateinit var prefs: SecurePrefsManager
    private lateinit var mediaStoreHelper: MediaStoreHelper
    private lateinit var repository: ShoFastRepository
    private lateinit var alarmPlatform: RecordingAlarmPlatform
    private lateinit var preDownloadScheduler: RecordingPreDownloadScheduler
    private lateinit var exactAlarmScheduler: ExactAlarmScheduler
    private lateinit var notificationHelper: AutopilotNotificationHelper

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val deviceA53 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private var fixedNow: Instant = Instant.parse("2026-12-17T08:00:00Z")

    @Before
    fun setUp() {
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        prefs = SecurePrefsManager(aead, MapEncryptedBackend(), ServerUrlValidator())
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = "shofast_dnd_test_token_0123456789abcdef",
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, ShoFastDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        mediaStoreHelper = MediaStoreHelper(context)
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
        preDownloadScheduler = RecordingPreDownloadScheduler()
        notificationHelper = AutopilotNotificationHelper(context)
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
            transientRetryCoordinator = TransientRetryCoordinator(
                deviceSettingsDao = db.deviceSettingsDao(),
                repository = repository,
                mediaStoreHelper = mediaStoreHelper,
                notificationHelper = notificationHelper,
                clockProvider = { fixedNow },
                random = Random(42L),
            ),
        )
    }

    @After
    fun tearDown() {
        db.close()
        mediaStoreHelper.getStagingVideoDirectory().listFiles()?.forEach { it.delete() }
    }

    private fun createStagedMp4(queueId: String): String {
        val f = mediaStoreHelper.resolveStagingVideoFile(queueId)
        f.writeBytes("STAGED_VALID_MP4_DATA".toByteArray())
        return f.absolutePath
    }

    private fun makeReadyQueueItem(
        id: String,
        seq: Long,
        localFilePath: String? = createStagedMp4(id),
    ): QueueEntity = QueueEntity(
        id = id,
        sequenceNumber = seq,
        ownerId = "owner-1",
        targetDeviceId = deviceA53,
        tiktokUrl = "https://www.tiktok.com/@creator/video/7400000000$seq",
        videoTitle = "Video #$seq",
        localFilePath = localFilePath,
        isImmediate = false,
        scheduledAt = CanonicalTimestamp.normalizeToUtc("2026-12-17T08:00:00Z"),
        status = "ready",
        createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-17T06:00:00Z"),
        updatedAt = CanonicalTimestamp.normalizeToUtc("2026-12-17T06:00:00Z"),
    )

    @Test
    fun resolveForegroundPackageFromEventsTracksResumedPausedStoppedAndScreenOff() {
        assertEquals(EVENT_ACTIVITY_RESUMED, UsageEvents.Event.ACTIVITY_RESUMED)
        assertEquals(EVENT_ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_PAUSED)
        assertNull(resolveForegroundPackageFromEvents(emptyList()))

        // App A resumed -> App B resumed -> App A paused -> App B must win
        val switched = resolveForegroundPackageFromEvents(
            listOf(
                UsageEventRecord("com.bca.mybca", "MainActivity", EVENT_ACTIVITY_RESUMED, 100L),
                UsageEventRecord("com.google.android.apps.maps", "MapsActivity", EVENT_ACTIVITY_RESUMED, 200L),
                UsageEventRecord("com.bca.mybca", "MainActivity", EVENT_ACTIVITY_PAUSED, 210L),
            ),
        )
        assertEquals("com.google.android.apps.maps", switched)

        // Transient SystemUI shade pulled down briefly must not hide the active app beneath it
        val withSystemUi = resolveForegroundPackageFromEvents(
            listOf(
                UsageEventRecord("com.bca.mybca", "MainActivity", EVENT_ACTIVITY_RESUMED, 100L),
                UsageEventRecord("com.android.systemui", "StatusBar", EVENT_ACTIVITY_RESUMED, 300L),
            ),
        )
        assertEquals("com.bca.mybca", withSystemUi)

        // Active app paused & stopped -> null
        val closed = resolveForegroundPackageFromEvents(
            listOf(
                UsageEventRecord("com.bca.mybca", "MainActivity", EVENT_ACTIVITY_RESUMED, 100L),
                UsageEventRecord("com.bca.mybca", "MainActivity", EVENT_ACTIVITY_PAUSED, 200L),
                UsageEventRecord("com.bca.mybca", "MainActivity", EVENT_ACTIVITY_STOPPED, 210L),
            ),
        )
        assertNull(closed)

        // Screen turned off -> clears active state
        val screenOff = resolveForegroundPackageFromEvents(
            listOf(
                UsageEventRecord("com.bca.mybca", "MainActivity", EVENT_ACTIVITY_RESUMED, 100L),
                UsageEventRecord("android", null, EVENT_SCREEN_NON_INTERACTIVE, 200L),
            ),
        )
        assertNull(screenOff)
    }

    @Test
    fun dndAppsPreferencesPersistsStateFlowAndRejectsProtectedPackages() {
        val backend = InMemoryDndStorageBackend()
        val dndPrefs = DndAppsPreferences(backend, ownPackageName = "com.shofast.app")

        assertTrue(dndPrefs.getDndPackages().isEmpty())
        assertFalse(dndPrefs.togglePackage(""))
        assertFalse(dndPrefs.togglePackage("   "))
        assertFalse(dndPrefs.togglePackage("com.shofast.app"))
        assertFalse(dndPrefs.togglePackage(ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME))
        assertTrue(dndPrefs.getDndPackages().isEmpty())

        assertTrue(dndPrefs.togglePackage("com.bca.mybca"))
        assertTrue(dndPrefs.togglePackage("com.google.android.apps.maps"))
        assertEquals(
            setOf("com.bca.mybca", "com.google.android.apps.maps"),
            dndPrefs.dndPackagesFlow.value,
        )

        // Re-instantiate with same backend to verify persistence and sanitization
        backend.putPackageSet(setOf("com.bca.mybca", "com.shofast.app", ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME))
        val reloaded = DndAppsPreferences(backend, ownPackageName = "com.shofast.app")
        assertEquals(setOf("com.bca.mybca"), reloaded.getDndPackages())

        assertTrue(reloaded.togglePackage("com.bca.mybca"))
        assertTrue(reloaded.getDndPackages().isEmpty())

        reloaded.setDndPackages(setOf("com.sec.android.app.camera", ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME))
        assertEquals(setOf("com.sec.android.app.camera"), reloaded.getDndPackages())
        reloaded.clearAll()
        assertTrue(reloaded.getDndPackages().isEmpty())
    }

    @Test
    fun gateReturnsClearForEmptyListManualTriggerAndMissingPermissionWithWarningLog() = runTest {
        val dndPrefs = DndAppsPreferences(InMemoryDndStorageBackend())
        val detector = FakeForegroundAppDetector(
            usagePermissionGranted = false,
            foregroundSequence = mutableListOf("com.bca.mybca"),
        )
        val item = makeReadyQueueItem("q-dnd-clear", 1L)
        db.queueDao().upsertQueueItem(item)

        val gate = DndAppGateManager(
            dndAppsPreferences = dndPrefs,
            foregroundAppDetector = detector,
            queueDao = db.queueDao(),
            repository = repository,
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = preDownloadScheduler,
            clockProvider = { fixedNow },
            random = Random(1L),
            delayer = {},
        )

        // 1. Empty list -> Clear
        assertEquals(DndAppGateResult.Clear, gate.awaitDndAppClosedOrDefer(item, "exact_alarm"))

        // 2. Non-empty list + manual trigger -> Clear (always bypasses)
        dndPrefs.setDndPackages(setOf("com.bca.mybca"))
        assertEquals(DndAppGateResult.Clear, gate.awaitDndAppClosedOrDefer(item, "manual"))

        // 3. Scheduled trigger + missing Usage Access -> fails open with Clear + warning log
        assertEquals(DndAppGateResult.Clear, gate.awaitDndAppClosedOrDefer(item, "exact_alarm"))
        val logs = db.logDao().observeRecentLogs(10).first()
        assertTrue(logs.any { it.stepName == DndAppGateManager.STEP_DND_PERMISSION_MISSING && it.status == "warning" })
    }

    @Test
    fun gateWaitsThroughDndAppSwitchAndResumesAfterSettleCheckOnceClosed() = runTest {
        val dndPrefs = DndAppsPreferences(InMemoryDndStorageBackend()).apply {
            setDndPackages(setOf("com.bca.mybca", "com.google.android.apps.maps"))
        }
        val detector = FakeForegroundAppDetector(
            usagePermissionGranted = true,
            foregroundSequence = mutableListOf(
                "com.bca.mybca", // initial check -> blocked
                "com.google.android.apps.maps", // poll 1 -> switched to another DND app
                "com.whatsapp", // poll 2 -> non-DND app
                "com.whatsapp", // settle check -> still non-DND
            ),
        )
        val item = makeReadyQueueItem("q-dnd-wait", 2L)
        db.queueDao().upsertQueueItem(item)
        val statusUpdates = mutableListOf<String>()

        val gate = DndAppGateManager(
            dndAppsPreferences = dndPrefs,
            foregroundAppDetector = detector,
            queueDao = db.queueDao(),
            repository = repository,
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = preDownloadScheduler,
            clockProvider = { fixedNow },
            random = Random(2L),
            delayer = {},
        )

        val result = gate.awaitDndAppClosedOrDefer(
            item = item,
            triggerSource = "exact_alarm",
            onWaitingStatusUpdate = { statusUpdates.add(it) },
            maxWatchWindowMs = 30_000L,
            pollIntervalMs = 3_000L,
            settleCheckDelayMs = 1_500L,
        )

        assertTrue(result is DndAppGateResult.ClearedAfterWait)
        val cleared = result as DndAppGateResult.ClearedAfterWait
        assertEquals("com.google.android.apps.maps", cleared.blockedPackage)
        assertEquals("Google Maps", cleared.blockedAppLabel)
        assertTrue(statusUpdates.any { it.contains("myBCA") })
        assertTrue(statusUpdates.any { it.contains("Google Maps") })

        val logs = db.logDao().observeRecentLogs(10).first()
        assertTrue(logs.any { it.stepName == DndAppGateManager.STEP_DND_APP_WAITING })
        assertTrue(logs.any { it.stepName == DndAppGateManager.STEP_DND_APP_RESUMED })
    }

    @Test
    fun gateDefersOfflineFirstWhenDndAppRemainsOpenPastWatchWindow() = runTest {
        val dndPrefs = DndAppsPreferences(InMemoryDndStorageBackend()).apply {
            setDndPackages(setOf("com.bca.mybca"))
        }
        val detector = FakeForegroundAppDetector(
            usagePermissionGranted = true,
            foregroundSequence = mutableListOf("com.bca.mybca"),
        )
        val mp4 = createStagedMp4("q-dnd-defer")
        val item = makeReadyQueueItem("q-dnd-defer", 3L, localFilePath = mp4)
        db.queueDao().upsertQueueItem(item)

        val gate = DndAppGateManager(
            dndAppsPreferences = dndPrefs,
            foregroundAppDetector = detector,
            queueDao = db.queueDao(),
            repository = repository,
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = preDownloadScheduler,
            clockProvider = { fixedNow },
            random = Random(123L),
            delayer = {},
        )

        val result = gate.awaitDndAppClosedOrDefer(
            item = item,
            triggerSource = "exact_alarm",
            maxWatchWindowMs = 6_000L,
            pollIntervalMs = 3_000L,
            settleCheckDelayMs = 1_500L,
        )

        assertTrue(result is DndAppGateResult.DeferredUntilClosed)
        val deferred = result as DndAppGateResult.DeferredUntilClosed
        assertEquals("com.bca.mybca", deferred.blockedPackage)
        val deltaSec = deferred.nextCheckAt.epochSecond - fixedNow.epochSecond
        assertTrue("Expected +2m + 10..30s jitter, got $deltaSec", deltaSec in 130L..150L)

        val updated = db.queueDao().getQueueWithProducts("q-dnd-defer")!!.item
        assertEquals("ready", updated.status)
        assertEquals(0, updated.retryCount)
        assertTrue("Staging MP4 must stay intact on DND defer", File(mp4).exists())
        assertEquals(deferred.nextCheckAt.toEpochMilli(), alarmPlatform.armed["q-dnd-defer"])
        assertTrue(preDownloadScheduler.reasons.contains("dnd_app_deferred"))

        val logs = db.logDao().observeRecentLogs(10).first()
        assertTrue(logs.any { it.stepName == DndAppGateManager.STEP_DND_APP_DEFERRED })
    }

    @Test
    fun gateAbortsCleanlyWhenItemStatusChangesWhileWaiting() = runTest {
        val dndPrefs = DndAppsPreferences(InMemoryDndStorageBackend()).apply {
            setDndPackages(setOf("com.bca.mybca"))
        }
        val detector = FakeForegroundAppDetector(
            usagePermissionGranted = true,
            foregroundSequence = mutableListOf("com.bca.mybca"),
        )
        val item = makeReadyQueueItem("q-dnd-abort", 4L)
        db.queueDao().upsertQueueItem(item)

        val gate = DndAppGateManager(
            dndAppsPreferences = dndPrefs,
            foregroundAppDetector = detector,
            queueDao = db.queueDao(),
            repository = repository,
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = preDownloadScheduler,
            clockProvider = { fixedNow },
            random = Random(4L),
            delayer = {
                db.queueDao().deleteQueueItem("q-dnd-abort")
            },
        )

        val result = gate.awaitDndAppClosedOrDefer(
            item = item,
            triggerSource = "exact_alarm",
            maxWatchWindowMs = 9_000L,
            pollIntervalMs = 3_000L,
        )
        assertEquals(DndAppGateResult.AbortedItemNoLongerEligible(null), result)
    }

    @Test
    fun foregroundServiceDoesNotWakeScreenOrRunWhenUnlockedAndDndAppStaysOpen() = runTest {
        val dndPrefs = DndAppsPreferences(InMemoryDndStorageBackend()).apply {
            setDndPackages(setOf("com.bca.mybca"))
        }
        val detector = FakeForegroundAppDetector(
            usagePermissionGranted = true,
            foregroundSequence = mutableListOf("com.bca.mybca"),
        )
        val gate = DndAppGateManager(
            dndAppsPreferences = dndPrefs,
            foregroundAppDetector = detector,
            queueDao = db.queueDao(),
            repository = repository,
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = preDownloadScheduler,
            clockProvider = { fixedNow },
            random = Random(5L),
            delayer = {},
        )
        val keyguardManager = KeyguardPromptManager(
            unlockMonitor = object : KeyguardUnlockMonitor {
                override fun isKeyguardLocked(): Boolean = false
                override suspend fun awaitUserPresent(graceWindowMs: Long): Boolean = true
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
                random = Random(5L),
            ),
            clockProvider = { fixedNow },
        )

        val item = makeReadyQueueItem("q-fgs-dnd-defer", 5L)
        db.queueDao().upsertQueueItem(item)
        // Use a small positive watch window via a pre-deferred gate wrapper? Instead use instant clock advance in delayer:
        var pollCount = 0
        val fastTimeoutGate = DndAppGateManager(
            dndAppsPreferences = dndPrefs,
            foregroundAppDetector = detector,
            queueDao = db.queueDao(),
            repository = repository,
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = preDownloadScheduler,
            clockProvider = {
                fixedNow.plusSeconds(pollCount * 400L)
            },
            random = Random(5L),
            delayer = { pollCount++ },
        )

        val wakeController = RecordingWakeController()
        val execHandler = RecordingExecutionHandler()
        val service = Robolectric.buildService(AutopilotForegroundService::class.java).get().apply {
            queueDao = db.queueDao()
            securePrefs = prefs
            mediaStoreHelper = this@DndAppGateTest.mediaStoreHelper
            preDownloadScheduler = this@DndAppGateTest.preDownloadScheduler
            notificationHelper = this@DndAppGateTest.notificationHelper
            keyguardPromptManager = keyguardManager
            executionHandler = execHandler
            dndAppGateManager = fastTimeoutGate
            wakeScreenControllerOverride = wakeController
        }
        assertNotNull(gate)

        val executed = service.processQueueItem("q-fgs-dnd-defer", "exact_alarm")
        assertFalse(executed)
        assertEquals("WakeActivity must NEVER launch while DND app is open", 0, wakeController.wakeCalls.get())
        assertTrue(execHandler.executedQueueIds.isEmpty())
        assertTrue(alarmPlatform.armed.containsKey("q-fgs-dnd-defer"))
    }

    @Test
    fun foregroundServiceResumesExecutionOnlyAfterDndAppCloses() = runTest {
        val dndPrefs = DndAppsPreferences(InMemoryDndStorageBackend()).apply {
            setDndPackages(setOf("com.sec.android.app.camera"))
        }
        val detector = FakeForegroundAppDetector(
            usagePermissionGranted = true,
            foregroundSequence = mutableListOf(
                "com.sec.android.app.camera", // initial -> blocked
                "com.sec.android.app.camera", // poll 1 -> still open
                null, // poll 2 -> closed
                null, // settle check -> still closed
            ),
        )
        val gate = DndAppGateManager(
            dndAppsPreferences = dndPrefs,
            foregroundAppDetector = detector,
            queueDao = db.queueDao(),
            repository = repository,
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = preDownloadScheduler,
            clockProvider = { fixedNow },
            random = Random(6L),
            delayer = {},
        )
        val keyguardManager = KeyguardPromptManager(
            unlockMonitor = object : KeyguardUnlockMonitor {
                override fun isKeyguardLocked(): Boolean = false
                override suspend fun awaitUserPresent(graceWindowMs: Long): Boolean = true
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
                random = Random(6L),
            ),
            clockProvider = { fixedNow },
        )

        val item = makeReadyQueueItem("q-fgs-dnd-resume", 6L)
        db.queueDao().upsertQueueItem(item)

        val wakeController = RecordingWakeController()
        val execHandler = RecordingExecutionHandler()
        val service = Robolectric.buildService(AutopilotForegroundService::class.java).get().apply {
            queueDao = db.queueDao()
            securePrefs = prefs
            mediaStoreHelper = this@DndAppGateTest.mediaStoreHelper
            preDownloadScheduler = this@DndAppGateTest.preDownloadScheduler
            notificationHelper = this@DndAppGateTest.notificationHelper
            keyguardPromptManager = keyguardManager
            executionHandler = execHandler
            dndAppGateManager = gate
            wakeScreenControllerOverride = wakeController
        }

        val executed = service.processQueueItem("q-fgs-dnd-resume", "exact_alarm")
        assertTrue(executed)
        assertEquals(1, wakeController.wakeCalls.get())
        assertEquals(listOf("q-fgs-dnd-resume"), execHandler.executedQueueIds)
    }

    @Test
    fun foregroundServiceChecksDndAfterKeyguardUnlockWhenUserUnlocksIntoDndApp() = runTest {
        val dndPrefs = DndAppsPreferences(InMemoryDndStorageBackend()).apply {
            setDndPackages(setOf("com.bca.mybca"))
        }
        val lockedState = AtomicBoolean(true)
        var polls = 0
        val detector = FakeForegroundAppDetector(
            usagePermissionGranted = true,
            foregroundSequence = mutableListOf("com.bca.mybca"),
        )
        val fastTimeoutGate = DndAppGateManager(
            dndAppsPreferences = dndPrefs,
            foregroundAppDetector = detector,
            queueDao = db.queueDao(),
            repository = repository,
            exactAlarmScheduler = exactAlarmScheduler,
            preDownloadScheduler = preDownloadScheduler,
            clockProvider = { fixedNow.plusSeconds(polls * 400L) },
            random = Random(7L),
            delayer = { polls++ },
        )
        val keyguardManager = KeyguardPromptManager(
            unlockMonitor = object : KeyguardUnlockMonitor {
                override fun isKeyguardLocked(): Boolean = lockedState.get()
                override suspend fun awaitUserPresent(graceWindowMs: Long): Boolean {
                    lockedState.set(false)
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
                random = Random(7L),
            ),
            clockProvider = { fixedNow },
        )

        val item = makeReadyQueueItem("q-fgs-post-unlock-dnd", 7L)
        db.queueDao().upsertQueueItem(item)

        val wakeController = RecordingWakeController()
        val execHandler = RecordingExecutionHandler()
        val service = Robolectric.buildService(AutopilotForegroundService::class.java).get().apply {
            queueDao = db.queueDao()
            securePrefs = prefs
            mediaStoreHelper = this@DndAppGateTest.mediaStoreHelper
            preDownloadScheduler = this@DndAppGateTest.preDownloadScheduler
            notificationHelper = this@DndAppGateTest.notificationHelper
            keyguardPromptManager = keyguardManager
            executionHandler = execHandler
            dndAppGateManager = fastTimeoutGate
            wakeScreenControllerOverride = wakeController
        }

        val executed = service.processQueueItem("q-fgs-post-unlock-dnd", "exact_alarm")
        assertFalse(executed)
        assertEquals(1, wakeController.wakeCalls.get())
        assertTrue(
            "Execution handler must NOT run if user unlocks directly into a DND app",
            execHandler.executedQueueIds.isEmpty(),
        )
        assertTrue(alarmPlatform.armed.containsKey("q-fgs-post-unlock-dnd"))
    }

    @Test
    fun manifestDeclaresUsageStatsAndAccessibilityConfigRemainsScopedToShopee() {
        val pm = context.packageManager
        val pkgInfo = pm.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(
                (PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES).toLong(),
            ),
        )
        val permissions = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue(
            "PACKAGE_USAGE_STATS must be declared in AndroidManifest.xml",
            permissions.contains("android.permission.PACKAGE_USAGE_STATS"),
        )

        @Suppress("DEPRECATION")
        val resolvedServices = pm.queryIntentServices(
            Intent("android.accessibilityservice.AccessibilityService").setPackage(context.packageName),
            PackageManager.GET_META_DATA,
        )
        val accResolve = resolvedServices.firstOrNull {
            it.serviceInfo?.name == ShoFastAccessibilityService::class.java.name
        }
        assertNotNull(accResolve)
        assertEquals(
            R.xml.accessibility_service_config,
            accResolve!!.serviceInfo.metaData?.getInt("android.accessibilityservice"),
        )

        val parser = context.resources.getXml(R.xml.accessibility_service_config)
        var packageNamesAttr: String? = null
        while (parser.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG &&
                parser.name == "accessibility-service"
            ) {
                packageNamesAttr = parser.getAttributeValue(
                    "http://schemas.android.com/apk/res/android",
                    "packageNames",
                )
                break
            }
        }
        assertEquals(
            "AccessibilityService must remain strictly scoped to com.shopee.id",
            ShopeeSelectorRegistry.SHOPEE_PACKAGE_NAME,
            packageNamesAttr,
        )
    }
}
