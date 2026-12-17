package com.shofast.app.domain.autopilot

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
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
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.data.worker.PreDownloadScheduler
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import com.shofast.app.service.AutopilotForegroundService
import com.shofast.app.service.BootCompletedReceiver
import com.shofast.app.service.ExactAlarmReceiver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExactAlarmSchedulerAndServiceTest {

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
        var exactPermissionGranted: Boolean = true

        override fun scheduleExact(queueId: String, triggerAtMillis: Long): Boolean {
            armed[queueId] = triggerAtMillis
            return exactPermissionGranted
        }

        override fun cancel(queueId: String) {
            canceled.add(queueId)
            armed.remove(queueId)
        }
    }

    private class RecordingPreDownloadScheduler : PreDownloadScheduler {
        val triggeredIds = CopyOnWriteArrayList<String?>()
        var periodicCount = 0

        override fun enqueueImmediateSyncAndPreDownload(
            queueId: String?,
            expedited: Boolean,
            reason: String,
        ) {
            triggeredIds.add(queueId)
        }

        override fun ensurePeriodicSyncScheduled() {
            periodicCount++
        }

        override fun cancelAllWork() {
            triggeredIds.clear()
        }
    }

    private lateinit var context: Context
    private lateinit var db: ShoFastDatabase
    private lateinit var prefs: SecurePrefsManager
    private lateinit var mediaStoreHelper: MediaStoreHelper
    private lateinit var repository: ShoFastRepository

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
            deviceToken = "shofast_alarm_test_token_0123456789abcdef",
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
    }

    @After
    fun tearDown() {
        db.close()
        mediaStoreHelper.getStagingVideoDirectory().listFiles()?.forEach { it.delete() }
    }

    private suspend fun seedDeviceSettings(
        windowStart: String = "09:00:00",
        windowEnd: String = "17:00:00",
        dailyQuota: Int = 5,
    ) {
        db.deviceSettingsDao().upsert(
            DeviceSettingsEntity(
                deviceId = deviceA53,
                settingsId = "set-a53",
                windowStartTime = windowStart,
                windowEndTime = windowEnd,
                dailyVideoQuota = dailyQuota,
                minCooldownMinutes = 45,
                autoRetryMax = 2,
                updatedAt = CanonicalTimestamp.normalizeToUtc("2026-12-16T08:00:00+07:00"),
            ),
        )
    }

    private fun createStagedMp4(queueId: String): String {
        val f = mediaStoreHelper.resolveStagingVideoFile(queueId)
        f.writeBytes("STAGED_VALID_MP4_DATA".toByteArray())
        return f.absolutePath
    }

    private fun makeQueueItem(
        id: String,
        seq: Long,
        deviceId: String = deviceA53,
        scheduledAtIso: String,
        status: String = "ready",
        isImmediate: Boolean = false,
        localFilePath: String? = null,
        updatedAtIso: String = "2026-12-16T08:00:00+07:00",
    ): QueueEntity = QueueEntity(
        id = id,
        sequenceNumber = seq,
        ownerId = "owner-1",
        targetDeviceId = deviceId,
        tiktokUrl = "https://www.tiktok.com/@creator/video/7400000000$seq",
        videoTitle = "Video #$seq",
        localFilePath = localFilePath,
        isImmediate = isImmediate,
        scheduledAt = CanonicalTimestamp.normalizeToUtc(scheduledAtIso),
        status = status,
        createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-16T08:00:00+07:00"),
        updatedAt = CanonicalTimestamp.normalizeToUtc(updatedAtIso),
    )

    private fun buildScheduler(
        alarmPlatform: RecordingAlarmPlatform,
        preDownloadScheduler: RecordingPreDownloadScheduler,
        nowInstant: Instant,
    ): ExactAlarmScheduler = ExactAlarmScheduler(
        queueDao = db.queueDao(),
        deviceSettingsDao = db.deviceSettingsDao(),
        repository = repository,
        securePrefs = prefs,
        mediaStoreHelper = mediaStoreHelper,
        preDownloadScheduler = preDownloadScheduler,
        alarmPlatform = alarmPlatform,
        clockProvider = { nowInstant },
        activeQueueIdProvider = { null },
        transientRetryCoordinator = TransientRetryCoordinator(
            deviceSettingsDao = db.deviceSettingsDao(),
            repository = repository,
            mediaStoreHelper = mediaStoreHelper,
            notificationHelper = AutopilotNotificationHelper(context),
            clockProvider = { nowInstant },
            random = java.util.Random(42L),
        ),
    )

    @Test
    fun bootReconcileArmsOnlyCurrentDeviceFutureAlarmsAndRecoversStuckProcessing() = runTest {
        seedDeviceSettings()
        val nowWib = ZonedDateTime.parse("2026-12-16T11:00:00+07:00[Asia/Jakarta]")
        val mp4Ready = createStagedMp4("q-future-ready")
        val mp4Stuck = createStagedMp4("q-stuck-proc")

        db.queueDao().upsertQueueItems(
            listOf(
                makeQueueItem("q-future-ready", 1L, deviceA53, "2026-12-16T13:30:00+07:00", "ready", localFilePath = mp4Ready),
                makeQueueItem("q-future-sched", 2L, deviceA53, "2026-12-16T15:00:00+07:00", "scheduled", localFilePath = null),
                makeQueueItem("q-other-device", 3L, deviceA54, "2026-12-16T12:00:00+07:00", "ready", localFilePath = mp4Ready),
                makeQueueItem("q-completed", 4L, deviceA53, "2026-12-16T12:30:00+07:00", "completed", localFilePath = null),
                // Stuck in processing for 10 minutes (> 5m threshold)
                makeQueueItem(
                    id = "q-stuck-proc",
                    seq = 5L,
                    deviceId = deviceA53,
                    scheduledAtIso = "2026-12-16T14:15:00+07:00",
                    status = "processing",
                    localFilePath = mp4Stuck,
                    updatedAtIso = "2026-12-16T10:50:00+07:00",
                ),
            ),
        )

        val alarmPlatform = RecordingAlarmPlatform()
        val preDownload = RecordingPreDownloadScheduler()
        val scheduler = buildScheduler(alarmPlatform, preDownload, nowWib.toInstant())

        val bootReceiver = BootCompletedReceiver().apply {
            exactAlarmScheduler = scheduler
            preDownloadScheduler = preDownload
            mediaStoreHelper = this@ExactAlarmSchedulerAndServiceTest.mediaStoreHelper
            securePrefs = prefs
        }
        bootReceiver.handleSystemEvent(Intent.ACTION_BOOT_COMPLETED)

        // Recovered stuck item -> unified TransientRetryCoordinator (ready, retryCount=1, armed)
        val recoveredStuck = db.queueDao().getQueueWithProducts("q-stuck-proc")!!.item
        assertEquals("ready", recoveredStuck.status)
        assertEquals(1, recoveredStuck.retryCount)
        assertTrue(alarmPlatform.armed.containsKey("q-future-ready"))
        assertTrue(alarmPlatform.armed.containsKey("q-future-sched"))
        assertTrue(alarmPlatform.armed.containsKey("q-stuck-proc"))
        assertFalse("Other device A54 item must NEVER be armed on A53", alarmPlatform.armed.containsKey("q-other-device"))
        assertFalse("Completed item must NEVER be armed", alarmPlatform.armed.containsKey("q-completed"))
        assertEquals(1, preDownload.periodicCount)
    }

    @Test
    fun overdueSingleItemWithin15MinutesAndActiveWindowExecutesImmediately() = runTest {
        seedDeviceSettings()
        val nowWib = ZonedDateTime.parse("2026-12-16T11:10:00+07:00[Asia/Jakarta]")
        val mp4 = createStagedMp4("q-overdue-10m")

        db.queueDao().upsertQueueItem(
            makeQueueItem("q-overdue-10m", 10L, deviceA53, "2026-12-16T11:00:00+07:00", "ready", localFilePath = mp4),
        )

        val alarmPlatform = RecordingAlarmPlatform()
        val preDownload = RecordingPreDownloadScheduler()
        val report = buildScheduler(alarmPlatform, preDownload, nowWib.toInstant()).reconcileWithReport("reboot")

        assertEquals(1, report.immediateTriggeredCount)
        assertEquals(0, report.overdueRescheduledCount)
        val armedAt = alarmPlatform.armed["q-overdue-10m"]
        assertNotNull(armedAt)
        assertEquals(nowWib.toInstant().toEpochMilli() + ExactAlarmScheduler.IMMEDIATE_TRIGGER_LEAD_MS, armedAt)
    }

    @Test
    fun overdueItemExceeding15MinutesOrMultipleOverdueItemsAutoRescheduleWith45mCooldown() = runTest {
        seedDeviceSettings()
        val nowWib = ZonedDateTime.parse("2026-12-16T11:30:00+07:00[Asia/Jakarta]")
        val mp4A = createStagedMp4("q-late-a")
        val mp4B = createStagedMp4("q-late-b")

        // Both overdue (one 40m late, one 5m late -> multiple accumulated overdue items)
        db.queueDao().upsertQueueItems(
            listOf(
                makeQueueItem("q-late-a", 11L, deviceA53, "2026-12-16T10:50:00+07:00", "ready", localFilePath = mp4A),
                makeQueueItem("q-late-b", 12L, deviceA53, "2026-12-16T11:25:00+07:00", "ready", localFilePath = mp4B),
            ),
        )

        val alarmPlatform = RecordingAlarmPlatform()
        val preDownload = RecordingPreDownloadScheduler()
        val report = buildScheduler(alarmPlatform, preDownload, nowWib.toInstant()).reconcileWithReport("reboot")

        assertEquals(0, report.immediateTriggeredCount)
        assertEquals(2, report.overdueRescheduledCount)

        val updatedA = db.queueDao().getQueueWithProducts("q-late-a")!!.item
        val updatedB = db.queueDao().getQueueWithProducts("q-late-b")!!.item
        val slotA = CanonicalTimestamp.parseInstantOrNull(updatedA.scheduledAt)!!
        val slotB = CanonicalTimestamp.parseInstantOrNull(updatedB.scheduledAt)!!

        assertTrue("Rescheduled slot A must be in future", slotA.isAfter(nowWib.toInstant()))
        assertTrue("Rescheduled slot B must be in future", slotB.isAfter(nowWib.toInstant()))
        assertTrue(
            "Anti-Bot Rule #3: rescheduled slots must respect >= 45m cooldown",
            abs(Duration.between(slotA, slotB).toMinutes()) >= 45L,
        )
        assertTrue("Staged MP4 A must be preserved", File(mp4A).exists())
        assertTrue("Staged MP4 B must be preserved", File(mp4B).exists())
        assertEquals(slotA.toEpochMilli(), alarmPlatform.armed["q-late-a"])
        assertEquals(slotB.toEpochMilli(), alarmPlatform.armed["q-late-b"])
    }

    @Test
    fun overdueImmediateItemExecutesImmediatelyEvenOutsideWindow() = runTest {
        seedDeviceSettings(windowStart = "09:00:00", windowEnd = "17:00:00")
        val nowWib = ZonedDateTime.parse("2026-12-16T21:00:00+07:00[Asia/Jakarta]")
        val mp4 = createStagedMp4("q-imm-1")

        db.queueDao().upsertQueueItem(
            makeQueueItem(
                id = "q-imm-1",
                seq = 15L,
                deviceId = deviceA53,
                scheduledAtIso = "2026-12-16T20:00:00+07:00",
                status = "ready",
                isImmediate = true,
                localFilePath = mp4,
            ),
        )

        val alarmPlatform = RecordingAlarmPlatform()
        val preDownload = RecordingPreDownloadScheduler()
        val report = buildScheduler(alarmPlatform, preDownload, nowWib.toInstant()).reconcileWithReport("manual")

        assertEquals(1, report.immediateTriggeredCount)
        assertEquals(0, report.overdueRescheduledCount)
        assertNotNull(alarmPlatform.armed["q-imm-1"])
    }

    @Test
    fun exactAlarmReceiverValidatesDeviceOwnershipStatusAndLocalMp4() = runTest {
        val mp4 = createStagedMp4("q-alarm-ready")
        db.queueDao().upsertQueueItems(
            listOf(
                makeQueueItem("q-alarm-ready", 20L, deviceA53, "2026-12-16T12:00:00+07:00", "ready", localFilePath = mp4),
                makeQueueItem("q-alarm-other", 21L, deviceA54, "2026-12-16T12:00:00+07:00", "ready", localFilePath = mp4),
                makeQueueItem("q-alarm-missing", 22L, deviceA53, "2026-12-16T12:00:00+07:00", "ready", localFilePath = null),
                makeQueueItem("q-alarm-done", 23L, deviceA53, "2026-12-16T12:00:00+07:00", "completed", localFilePath = null),
            ),
        )

        val preDownload = RecordingPreDownloadScheduler()
        val receiver = ExactAlarmReceiver().apply {
            queueDao = db.queueDao()
            securePrefs = prefs
            mediaStoreHelper = this@ExactAlarmSchedulerAndServiceTest.mediaStoreHelper
            preDownloadScheduler = preDownload
        }

        val started = mutableListOf<String>()
        val starter: (Context, String, String) -> Unit = { _, qId, _ -> started.add(qId) }

        assertEquals(
            ExactAlarmReceiver.AlarmTriggerDecision.STARTED_FOREGROUND_SERVICE,
            receiver.handleAlarmTrigger(context, "q-alarm-ready", starter),
        )
        assertEquals(listOf("q-alarm-ready"), started)

        assertEquals(
            ExactAlarmReceiver.AlarmTriggerDecision.IGNORED_WRONG_DEVICE,
            receiver.handleAlarmTrigger(context, "q-alarm-other", starter),
        )
        assertEquals(
            ExactAlarmReceiver.AlarmTriggerDecision.ENQUEUED_MISSING_DOWNLOAD,
            receiver.handleAlarmTrigger(context, "q-alarm-missing", starter),
        )
        assertTrue(preDownload.triggeredIds.contains("q-alarm-missing"))

        assertEquals(
            ExactAlarmReceiver.AlarmTriggerDecision.IGNORED_INVALID_STATUS,
            receiver.handleAlarmTrigger(context, "q-alarm-done", starter),
        )
    }

    @Test
    fun foregroundServiceDelegatesToPhase6StubKeepingItemReadyAndStagingMp4Intact() = runTest {
        val mp4 = createStagedMp4("q-fgs-1")
        db.queueDao().upsertQueueItem(
            makeQueueItem("q-fgs-1", 42L, deviceA53, "2026-12-16T12:00:00+07:00", "ready", localFilePath = mp4),
        )

        val notifHelper = AutopilotNotificationHelper(context)
        val stubHandler = Phase6StubAutopilotExecutionHandler(notifHelper, repository)
        val unlockedKeyguardManager = KeyguardPromptManager(
            unlockMonitor = object : KeyguardUnlockMonitor {
                override fun isKeyguardLocked(): Boolean = false
                override suspend fun awaitUserPresent(graceWindowMs: Long): Boolean = true
            },
            notificationHelper = notifHelper,
            repository = repository,
            exactAlarmScheduler = buildScheduler(
                RecordingAlarmPlatform(),
                RecordingPreDownloadScheduler(),
                Instant.parse("2026-12-16T05:00:00Z"),
            ),
            transientRetryCoordinator = TransientRetryCoordinator(
                deviceSettingsDao = db.deviceSettingsDao(),
                repository = repository,
                mediaStoreHelper = mediaStoreHelper,
                notificationHelper = notifHelper,
                clockProvider = { Instant.parse("2026-12-16T05:00:00Z") },
                random = java.util.Random(1L),
            ),
            clockProvider = { Instant.parse("2026-12-16T05:00:00Z") },
        )
        val service = Robolectric.buildService(AutopilotForegroundService::class.java).get().apply {
            queueDao = db.queueDao()
            securePrefs = prefs
            mediaStoreHelper = this@ExactAlarmSchedulerAndServiceTest.mediaStoreHelper
            preDownloadScheduler = RecordingPreDownloadScheduler()
            notificationHelper = notifHelper
            keyguardPromptManager = unlockedKeyguardManager
            executionHandler = stubHandler
        }

        val executed = service.processQueueItem("q-fgs-1", "exact_alarm")
        assertTrue(executed)

        // Phase 6 handoff keeps status 'ready' and staging MP4 intact
        val after = db.queueDao().getQueueWithProducts("q-fgs-1")!!.item
        assertEquals("ready", after.status)
        assertTrue(File(mp4).exists())

        val logs = db.logDao().observeRecentLogs(10).first()
        assertTrue(logs.any { it.stepName == Phase6StubAutopilotExecutionHandler.STEP_PHASE6_READY_STUB })
    }

    @Test
    fun manifestDeclaresAndroid14SpecialUseFgsAndNoFullScreenIntentPermission() {
        val pm = context.packageManager
        val pkgInfo = pm.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(
                (PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES).toLong(),
            ),
        )
        val permissions = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue(permissions.contains("android.permission.FOREGROUND_SERVICE_DATA_SYNC"))
        assertTrue(permissions.contains("android.permission.FOREGROUND_SERVICE_SPECIAL_USE"))
        assertTrue(permissions.contains("android.permission.SCHEDULE_EXACT_ALARM"))
        assertTrue(permissions.contains("android.permission.RECEIVE_BOOT_COMPLETED"))
        assertTrue(permissions.contains("android.permission.POST_NOTIFICATIONS"))
        assertFalse(
            "USE_FULL_SCREEN_INTENT must NOT be added until Phase 7.1",
            permissions.contains("android.permission.USE_FULL_SCREEN_INTENT"),
        )

        val fgsInfo = pkgInfo.services?.firstOrNull {
            it.name == AutopilotForegroundService::class.java.name
        }
        assertNotNull("AutopilotForegroundService must be declared in AndroidManifest", fgsInfo)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, fgsInfo!!.foregroundServiceType)

        val workFgsInfo = pkgInfo.services?.firstOrNull {
            it.name == "androidx.work.impl.foreground.SystemForegroundService"
        }
        assertNotNull("WorkManager SystemForegroundService must be declared in merged AndroidManifest", workFgsInfo)
        assertTrue(
            "WorkManager SystemForegroundService must merge foregroundServiceType=dataSync",
            (workFgsInfo!!.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) != 0,
        )

        assertTrue(BootCompletedReceiver.SUPPORTED_ACTIONS.contains(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED))
    }

    @Test
    fun reconcileCancelsStaleAlarmsForDeletedCompletedAndReassignedItems() = runTest {
        seedDeviceSettings()
        val nowWib = ZonedDateTime.parse("2026-12-16T11:00:00+07:00[Asia/Jakarta]")
        val mp4A = createStagedMp4("q-keep-1")
        val mp4B = createStagedMp4("q-del-2")

        db.queueDao().upsertQueueItems(
            listOf(
                makeQueueItem("q-keep-1", 1L, deviceA53, "2026-12-16T14:00:00+07:00", "ready", localFilePath = mp4A),
                makeQueueItem("q-del-2", 2L, deviceA53, "2026-12-16T15:00:00+07:00", "ready", localFilePath = mp4B),
            ),
        )

        val alarmPlatform = RecordingAlarmPlatform()
        val preDownload = RecordingPreDownloadScheduler()
        val scheduler = buildScheduler(alarmPlatform, preDownload, nowWib.toInstant())

        // Initial reconcile arms both
        scheduler.reconcileWithReport("initial")
        assertTrue(alarmPlatform.armed.containsKey("q-keep-1"))
        assertTrue(alarmPlatform.armed.containsKey("q-del-2"))

        // Remote delete of q-del-2
        db.queueDao().deleteQueueItem("q-del-2")

        val report = scheduler.reconcileWithReport("after_remote_delete")
        assertEquals(1, report.canceledStaleAlarmsCount)
        assertTrue(alarmPlatform.canceled.contains("q-del-2"))
        assertFalse(alarmPlatform.armed.containsKey("q-del-2"))
        assertTrue(alarmPlatform.armed.containsKey("q-keep-1"))
    }

    @Test
    fun reconcileStaggersMultipleImmediateOverdueAndAutoReschedulesNonImmediateToPreventBursts() = runTest {
        seedDeviceSettings()
        val nowWib = ZonedDateTime.parse("2026-12-16T11:10:00+07:00[Asia/Jakarta]")
        val mp4Imm1 = createStagedMp4("q-imm-a")
        val mp4Imm2 = createStagedMp4("q-imm-b")
        val mp4Sched = createStagedMp4("q-sched-5m")

        db.queueDao().upsertQueueItems(
            listOf(
                makeQueueItem("q-imm-a", 1L, deviceA53, "2026-12-16T11:00:00+07:00", "ready", isImmediate = true, localFilePath = mp4Imm1),
                makeQueueItem("q-imm-b", 2L, deviceA53, "2026-12-16T11:02:00+07:00", "ready", isImmediate = true, localFilePath = mp4Imm2),
                // Only 5m overdue, but because immediate items are firing, must be auto-rescheduled!
                makeQueueItem("q-sched-5m", 3L, deviceA53, "2026-12-16T11:05:00+07:00", "ready", isImmediate = false, localFilePath = mp4Sched),
            ),
        )

        val alarmPlatform = RecordingAlarmPlatform()
        val scheduler = buildScheduler(alarmPlatform, RecordingPreDownloadScheduler(), nowWib.toInstant())
        val report = scheduler.reconcileWithReport("multi_immediate")

        assertEquals(2, report.immediateTriggeredCount)
        assertEquals(1, report.overdueRescheduledCount)

        val t1 = alarmPlatform.armed["q-imm-a"]!!
        val t2 = alarmPlatform.armed["q-imm-b"]!!
        assertEquals(
            "Multiple immediate overdue items must be staggered cleanly",
            ExactAlarmScheduler.IMMEDIATE_STAGGER_MS,
            abs(t2 - t1),
        )
        val schedAfter = CanonicalTimestamp.parseInstantOrNull(
            db.queueDao().getQueueWithProducts("q-sched-5m")!!.item.scheduledAt,
        )!!
        assertTrue(schedAfter.isAfter(nowWib.toInstant()))
    }

    @Test
    fun reconcileHandlesInvalidDeviceSettingsWindowGracefullyWithoutStrandingOverdueItems() = runTest {
        // Deliberately invalid/infeasible settings (narrow 30m window with quota 10)
        seedDeviceSettings(windowStart = "09:00:00", windowEnd = "09:30:00", dailyQuota = 10)
        val nowWib = ZonedDateTime.parse("2026-12-16T12:00:00+07:00[Asia/Jakarta]")
        val mp4 = createStagedMp4("q-bad-settings")

        db.queueDao().upsertQueueItem(
            makeQueueItem("q-bad-settings", 99L, deviceA53, "2026-12-16T10:00:00+07:00", "ready", localFilePath = mp4),
        )

        val alarmPlatform = RecordingAlarmPlatform()
        val report = buildScheduler(alarmPlatform, RecordingPreDownloadScheduler(), nowWib.toInstant())
            .reconcileWithReport("reboot_corrupt_settings")

        assertEquals(1, report.overdueRescheduledCount)
        assertNotNull("Overdue item must still be armed after graceful fallback", alarmPlatform.armed["q-bad-settings"])
    }

    @Test
    fun foregroundServiceQueuesSimultaneousTriggersSequentiallyAndStopsWithLatestStartId() = runBlocking {
        val mp4A = createStagedMp4("q-sim-1")
        val mp4B = createStagedMp4("q-sim-2")
        db.queueDao().upsertQueueItems(
            listOf(
                makeQueueItem("q-sim-1", 61L, deviceA53, "2026-12-16T12:00:00+07:00", "ready", localFilePath = mp4A),
                makeQueueItem("q-sim-2", 62L, deviceA53, "2026-12-16T12:00:00+07:00", "ready", localFilePath = mp4B),
            ),
        )

        val firstEntered = CompletableDeferred<Unit>()
        val allowFirstToFinish = CompletableDeferred<Unit>()
        val executedOrder = CopyOnWriteArrayList<String>()

        val notifHelper = AutopilotNotificationHelper(context)
        val unlockedManager = KeyguardPromptManager(
            unlockMonitor = object : KeyguardUnlockMonitor {
                override fun isKeyguardLocked(): Boolean = false
                override suspend fun awaitUserPresent(graceWindowMs: Long): Boolean = true
            },
            notificationHelper = notifHelper,
            repository = repository,
            exactAlarmScheduler = buildScheduler(
                RecordingAlarmPlatform(),
                RecordingPreDownloadScheduler(),
                Instant.parse("2026-12-16T05:00:00Z"),
            ),
            transientRetryCoordinator = TransientRetryCoordinator(
                deviceSettingsDao = db.deviceSettingsDao(),
                repository = repository,
                mediaStoreHelper = mediaStoreHelper,
                notificationHelper = notifHelper,
                clockProvider = { Instant.parse("2026-12-16T05:00:00Z") },
                random = java.util.Random(7L),
            ),
            clockProvider = { Instant.parse("2026-12-16T05:00:00Z") },
        )
        val blockingHandler = object : AutopilotExecutionHandler {
            override suspend fun onReadyToExecute(itemWithProducts: QueueItemWithProducts, triggerSource: String) {
                executedOrder.add(itemWithProducts.item.id)
                if (itemWithProducts.item.id == "q-sim-1") {
                    firstEntered.complete(Unit)
                    allowFirstToFinish.await()
                }
            }
        }

        val service = Robolectric.buildService(AutopilotForegroundService::class.java).create().get().apply {
            queueDao = db.queueDao()
            securePrefs = prefs
            mediaStoreHelper = this@ExactAlarmSchedulerAndServiceTest.mediaStoreHelper
            preDownloadScheduler = RecordingPreDownloadScheduler()
            notificationHelper = notifHelper
            keyguardPromptManager = unlockedManager
            executionHandler = blockingHandler
        }

        // Fire first intent (startId = 1)
        service.onStartCommand(AutopilotForegroundService.buildStartIntent(context, "q-sim-1", "exact_alarm"), 0, 1)
        firstEntered.await()

        // Fire second simultaneous intent (startId = 2) WHILE first is still running
        service.onStartCommand(AutopilotForegroundService.buildStartIntent(context, "q-sim-2", "manual"), 0, 2)
        allowFirstToFinish.complete(Unit)
        service.awaitQueueDrainForTest()

        assertEquals(
            "Both simultaneous triggers must execute sequentially in FIFO order without dropping the second",
            listOf("q-sim-1", "q-sim-2"),
            executedOrder,
        )
        assertTrue("Service must stop cleanly using latestStartId (2)", shadowOf(service).isStoppedBySelf)
        assertEquals(null, AutopilotForegroundService.currentActiveQueueId())
    }

    @Test
    fun androidExactAlarmPlatformAdapterSchedulesAndCancelsPendingIntentInAlarmManager() {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val shadowAlarmManager = shadowOf(alarmManager)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)

        val adapter = AndroidExactAlarmPlatformAdapter(context)
        val triggerAtMs = Instant.parse("2026-12-16T10:00:00Z").toEpochMilli()

        val armedExact = adapter.scheduleExact("q-real-alarm-1", triggerAtMs)
        assertTrue(armedExact)
        assertEquals(1, shadowAlarmManager.scheduledAlarms.size)
        assertEquals(triggerAtMs, shadowAlarmManager.scheduledAlarms.first().triggerAtMs)

        adapter.cancel("q-real-alarm-1")
        assertTrue(
            "Canceling via matching PendingIntent URI + requestCode must remove alarm",
            shadowAlarmManager.scheduledAlarms.isEmpty(),
        )
    }
}
