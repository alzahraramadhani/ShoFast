package com.shofast.app.domain.autopilot

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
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
import com.shofast.app.data.worker.NoOpPreDownloadScheduler
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import com.shofast.app.service.AutopilotForegroundService
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KeyguardPromptManagerTest {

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
    private lateinit var notificationHelper: AutopilotNotificationHelper

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val deviceA53 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val fixedNow = Instant.parse("2026-12-16T05:00:00Z")

    @Before
    fun setUp() {
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        prefs = SecurePrefsManager(aead, MapBackend(), ServerUrlValidator())
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = "shofast_keyguard_test_token_0123456789abcdef",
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
        notificationHelper = AutopilotNotificationHelper(context)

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

    private fun createStagedItem(
        id: String,
        seq: Long,
        retryCount: Int = 0,
    ): QueueEntity {
        val file = mediaStoreHelper.resolveStagingVideoFile(id).apply {
            writeBytes("STAGED_KEYGUARD_VIDEO".toByteArray())
        }
        return QueueEntity(
            id = id,
            sequenceNumber = seq,
            ownerId = "owner-1",
            targetDeviceId = deviceA53,
            tiktokUrl = "https://www.tiktok.com/@creator/video/7400000000$seq",
            videoTitle = "Video #$seq",
            localFilePath = file.absolutePath,
            scheduledAt = CanonicalTimestamp.formatUtc(fixedNow),
            status = "ready",
            retryCount = retryCount,
            version = 1,
            createdAt = CanonicalTimestamp.formatUtc(fixedNow),
            updatedAt = CanonicalTimestamp.formatUtc(fixedNow),
        )
    }

    private fun buildAlarmScheduler(platform: RecordingAlarmPlatform): ExactAlarmScheduler =
        ExactAlarmScheduler(
            queueDao = db.queueDao(),
            deviceSettingsDao = db.deviceSettingsDao(),
            repository = repository,
            securePrefs = prefs,
            mediaStoreHelper = mediaStoreHelper,
            preDownloadScheduler = NoOpPreDownloadScheduler,
            alarmPlatform = platform,
            clockProvider = { fixedNow },
            activeQueueIdProvider = { null },
        )

    @Test
    fun unlockedScreenProceedsImmediatelyToExecutionHandlerWithoutPrompt() = runTest {
        val item = createStagedItem("q-kg-unlocked", 1L)
        db.queueDao().upsertQueueItem(item)

        val alarmPlatform = RecordingAlarmPlatform()
        val manager = KeyguardPromptManager(
            unlockMonitor = object : KeyguardUnlockMonitor {
                override fun isKeyguardLocked(): Boolean = false
                override suspend fun awaitUserPresent(graceWindowMs: Long): Boolean =
                    error("Should not wait when screen is already unlocked")
            },
            notificationHelper = notificationHelper,
            deviceSettingsDao = db.deviceSettingsDao(),
            repository = repository,
            exactAlarmScheduler = buildAlarmScheduler(alarmPlatform),
            clockProvider = { fixedNow },
            random = Random(42L),
        )

        val execHandler = RecordingExecutionHandler()
        val service = Robolectric.buildService(AutopilotForegroundService::class.java).get().apply {
            queueDao = db.queueDao()
            securePrefs = prefs
            mediaStoreHelper = this@KeyguardPromptManagerTest.mediaStoreHelper
            preDownloadScheduler = NoOpPreDownloadScheduler
            notificationHelper = this@KeyguardPromptManagerTest.notificationHelper
            keyguardPromptManager = manager
            executionHandler = execHandler
        }

        val executed = service.processQueueItem(item.id, "exact_alarm")
        assertTrue(executed)
        assertEquals(listOf(item.id), execHandler.executedQueueIds)
        assertTrue(alarmPlatform.armed.isEmpty())
    }

    @Test
    fun lockedScreenPostsHighImportancePublicChannelAndProceedsOnActionUserPresentBroadcast() = runBlocking {
        val item = createStagedItem("q-kg-unlock-live", 7L)
        db.queueDao().upsertQueueItem(item)

        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(km).setKeyguardLocked(true)

        val alarmPlatform = RecordingAlarmPlatform()
        val realMonitor = AndroidKeyguardUnlockMonitor(context)
        val manager = KeyguardPromptManager(
            unlockMonitor = realMonitor,
            notificationHelper = notificationHelper,
            deviceSettingsDao = db.deviceSettingsDao(),
            repository = repository,
            exactAlarmScheduler = buildAlarmScheduler(alarmPlatform),
            clockProvider = { fixedNow },
            random = Random(42L),
        )

        val deferred = async {
            manager.awaitUnlockOrHandleTimeout(item, graceWindowMs = 5_000L)
        }

        // Allow receiver registration to complete, then unlock & send system ACTION_USER_PRESENT broadcast
        delay(100L)
        shadowOf(km).setKeyguardLocked(false)
        context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))

        val result = deferred.await()
        assertTrue("Expected UnlockedWithinGraceWindow, got $result", result is KeyguardGateResult.UnlockedWithinGraceWindow)

        // Verify lock-screen channel satisfies Android 14 IMPORTANCE_HIGH + VISIBILITY_PUBLIC
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = nm.getNotificationChannel(AutopilotNotificationHelper.CHANNEL_KEYGUARD_PROMPT)
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertEquals(Notification.VISIBILITY_PUBLIC, channel.lockscreenVisibility)

        val logs = db.logDao().observeRecentLogs(10).first()
        assertTrue(logs.any { it.stepName == KeyguardPromptManager.STEP_KEYGUARD_UNLOCKED && it.status == "info" })
    }

    @Test
    fun timeoutUnderAutoRetryMaxReschedules5mPlusJitterAndDoesNotExecuteHandler() = runTest {
        db.deviceSettingsDao().upsert(
            DeviceSettingsEntity(
                deviceId = deviceA53,
                settingsId = "set-a53",
                autoRetryMax = 2,
                updatedAt = CanonicalTimestamp.formatUtc(fixedNow),
            ),
        )
        val item = createStagedItem("q-kg-retry-1", 12L, retryCount = 0)
        db.queueDao().upsertQueueItem(item)

        val alarmPlatform = RecordingAlarmPlatform()
        val manager = KeyguardPromptManager(
            unlockMonitor = object : KeyguardUnlockMonitor {
                override fun isKeyguardLocked(): Boolean = true
                override suspend fun awaitUserPresent(graceWindowMs: Long): Boolean = false
            },
            notificationHelper = notificationHelper,
            deviceSettingsDao = db.deviceSettingsDao(),
            repository = repository,
            exactAlarmScheduler = buildAlarmScheduler(alarmPlatform),
            clockProvider = { fixedNow },
            random = Random(12345L),
        )

        val execHandler = RecordingExecutionHandler()
        val service = Robolectric.buildService(AutopilotForegroundService::class.java).get().apply {
            queueDao = db.queueDao()
            securePrefs = prefs
            mediaStoreHelper = this@KeyguardPromptManagerTest.mediaStoreHelper
            preDownloadScheduler = NoOpPreDownloadScheduler
            notificationHelper = this@KeyguardPromptManagerTest.notificationHelper
            keyguardPromptManager = manager
            executionHandler = execHandler
        }

        val executed = service.processQueueItem(item.id, "exact_alarm")
        assertFalse("Execution handler must NOT run when keyguard timed out", executed)
        assertTrue(execHandler.executedQueueIds.isEmpty())

        val updated = db.queueDao().getQueueWithProducts(item.id)!!.item
        assertEquals("ready", updated.status)
        assertEquals(1, updated.retryCount)
        assertTrue(updated.errorMessage.orEmpty().contains("SCREEN_LOCKED_TIMEOUT"))

        val retryInstant = CanonicalTimestamp.parseInstantOrNull(updated.scheduledAt)!!
        val delaySec = Duration.between(fixedNow, retryInstant).seconds
        assertTrue(
            "Retry delay must be 5m + [20..90]s jitter (320..390s), was ${delaySec}s",
            delaySec in 320L..390L,
        )
        assertEquals(retryInstant.toEpochMilli(), alarmPlatform.armed[item.id])

        // Offline sync mutation enqueued & warning log recorded (not unread error yet)
        val pending = db.pendingSyncDao().getPendingBatch(20)
        assertTrue(pending.any { it.mutationType == ShoFastRepository.MUTATION_QUEUE_STATUS_UPDATE && it.queueItemId == item.id })
        val logs = db.logDao().observeRecentLogs(10).first()
        assertTrue(logs.any { it.stepName == KeyguardPromptManager.STEP_SCREEN_LOCKED_TIMEOUT && it.status == "warning" })
        assertEquals(0, db.logDao().observeUnreadErrorCount().first())
    }

    @Test
    fun timeoutAtAutoRetryMaxMarksFailedIncrementsUnreadErrorBadgeAndPreservesStagedMp4() = runTest {
        db.deviceSettingsDao().upsert(
            DeviceSettingsEntity(
                deviceId = deviceA53,
                settingsId = "set-a53",
                autoRetryMax = 2,
                updatedAt = CanonicalTimestamp.formatUtc(fixedNow),
            ),
        )
        val item = createStagedItem("q-kg-maxfail", 19L, retryCount = 2)
        db.queueDao().upsertQueueItem(item)

        val alarmPlatform = RecordingAlarmPlatform()
        val manager = KeyguardPromptManager(
            unlockMonitor = object : KeyguardUnlockMonitor {
                override fun isKeyguardLocked(): Boolean = true
                override suspend fun awaitUserPresent(graceWindowMs: Long): Boolean = false
            },
            notificationHelper = notificationHelper,
            deviceSettingsDao = db.deviceSettingsDao(),
            repository = repository,
            exactAlarmScheduler = buildAlarmScheduler(alarmPlatform),
            clockProvider = { fixedNow },
            random = Random(99L),
        )

        val result = manager.awaitUnlockOrHandleTimeout(item, graceWindowMs = 50L)
        assertTrue(result is KeyguardGateResult.TimedOutMaxRetriesExceeded)
        val maxResult = result as KeyguardGateResult.TimedOutMaxRetriesExceeded
        assertEquals(2, maxResult.retryCount)
        assertEquals(2, maxResult.autoRetryMax)

        val updated = db.queueDao().getQueueWithProducts(item.id)!!.item
        assertEquals("failed", updated.status)
        assertTrue(updated.errorMessage.orEmpty().contains("SCREEN_LOCKED_TIMEOUT"))
        assertTrue("Staged MP4 preserved so user can tap Retry in tab Gagal", File(updated.localFilePath!!).exists())
        assertNull("No further alarm should be armed after max retry failure", alarmPlatform.armed[item.id])
        assertTrue(alarmPlatform.canceled.contains(item.id))

        // Unread error badge incremented & error log saved
        assertEquals(1, db.logDao().observeUnreadErrorCount().first())
        val logs = db.logDao().observeRecentLogs(10).first()
        assertTrue(logs.any { it.stepName == KeyguardPromptManager.STEP_SCREEN_LOCKED_TIMEOUT && it.status == "error" && !it.isRead })
    }

    @Test
    fun retryJitterGeneratorStaysStrictlyWithin20To90Seconds() {
        val rng = Random(20261216L)
        repeat(100) {
            val jitter = KeyguardPromptManager.computeRetryJitterSeconds(rng)
            assertTrue("Jitter $jitter out of [20..90] bounds", jitter in 20L..90L)
        }
    }

    @Test
    fun cancellingCoroutineMidUnlockWaitUnregistersReceiverAndCancelsPromptNotification() = runBlocking {
        val item = createStagedItem("q-kg-cancel", 25L)
        db.queueDao().upsertQueueItem(item)

        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(km).setKeyguardLocked(true)

        val appShadow = shadowOf(context as android.app.Application)
        val initialReceiverCount = appShadow.registeredReceivers.size

        val realMonitor = AndroidKeyguardUnlockMonitor(context)
        val manager = KeyguardPromptManager(
            unlockMonitor = realMonitor,
            notificationHelper = notificationHelper,
            deviceSettingsDao = db.deviceSettingsDao(),
            repository = repository,
            exactAlarmScheduler = buildAlarmScheduler(RecordingAlarmPlatform()),
            clockProvider = { fixedNow },
            random = Random(3L),
        )

        val waitJob = async {
            manager.awaitUnlockOrHandleTimeout(item, graceWindowMs = 60_000L)
        }

        // Wait until UserPresentReceiver is registered
        repeat(30) {
            if (appShadow.registeredReceivers.size > initialReceiverCount) return@repeat
            delay(20L)
        }
        assertTrue(
            "UserPresentReceiver must be dynamically registered while waiting",
            appShadow.registeredReceivers.size > initialReceiverCount,
        )

        // Simulate AutopilotForegroundService.onDestroy() cancelling serviceScope mid-wait
        waitJob.cancel()
        waitJob.join()

        assertEquals(
            "UserPresentReceiver must be cleanly unregistered on cancellation",
            initialReceiverCount,
            appShadow.registeredReceivers.size,
        )
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertNull(
            "Keyguard prompt notification must be cancelled when service stops",
            shadowOf(nm).getNotification(AutopilotNotificationHelper.NOTIFICATION_ID_KEYGUARD_PROMPT),
        )
    }
}
