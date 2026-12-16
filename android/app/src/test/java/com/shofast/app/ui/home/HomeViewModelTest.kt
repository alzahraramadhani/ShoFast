package com.shofast.app.ui.home

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.LogEntity
import com.shofast.app.data.local.ProductEntity
import com.shofast.app.data.local.QueueEntity
import com.shofast.app.data.local.ShoFastDatabase
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.domain.autopilot.AutopilotActionBridge
import com.shofast.app.domain.autopilot.AutopilotLaunchResult
import com.shofast.app.domain.autopilot.Phase5AutopilotActionBridge
import com.shofast.app.domain.permissions.DevicePermissionChecker
import com.shofast.app.domain.permissions.ShoFastPermissionType
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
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
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HomeViewModelTest {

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

    private lateinit var context: Context
    private lateinit var db: ShoFastDatabase
    private lateinit var prefs: SecurePrefsManager
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val deviceA53 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    private val deviceA54 = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        prefs = SecurePrefsManager(aead, MapBackend(), ServerUrlValidator())
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = "shofast_home_vm_test_token_0123456789abcdef",
            deviceId = deviceA53,
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, ShoFastDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    @Test
    fun offlineRoomStateExposesNextScheduleUnreadErrorCountAndAcknowledgeRead() = runBlocking {
        // Insert A53 next schedule + A54 item (must be isolated from A53 Home)
        val a53Item = QueueEntity(
            id = "q-a53-next",
            sequenceNumber = 8L,
            ownerId = "owner-1",
            targetDeviceId = deviceA53,
            tiktokUrl = "https://vt.tiktok.com/a53",
            videoTitle = "Kipas Leher Portable",
            videoDurationSec = 45,
            scheduledAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T20:00:00+07:00"),
            status = "ready",
            localFilePath = null,
            createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
            updatedAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
        )
        val a54EarlierItem = QueueEntity(
            id = "q-a54-other",
            sequenceNumber = 7L,
            ownerId = "owner-1",
            targetDeviceId = deviceA54,
            tiktokUrl = "https://vt.tiktok.com/a54",
            videoTitle = "Item Milik A54",
            scheduledAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T18:00:00+07:00"),
            status = "ready",
            createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
            updatedAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
        )
        db.queueDao().replaceQueueItemWithProducts(
            a53Item,
            listOf(
                ProductEntity(
                    id = "p-1",
                    queueItemId = "q-a53-next",
                    shopeeUrl = "https://s.shopee.co.id/1",
                    productName = "Kipas",
                    sortOrder = 1,
                    createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
                ),
                ProductEntity(
                    id = "p-2",
                    queueItemId = "q-a53-next",
                    shopeeUrl = "https://s.shopee.co.id/2",
                    productName = "Kabel USB",
                    sortOrder = 2,
                    createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
                ),
            ),
        )
        db.queueDao().upsertQueueItem(a54EarlierItem)

        db.logDao().upsertLogs(
            listOf(
                LogEntity(
                    id = "log-err-1",
                    deviceId = deviceA53,
                    stepName = "STATE_CAPTCHA",
                    status = "error",
                    message = "Captcha terdeteksi pada akun user@mail.com saldo Rp 500.000",
                    debugNodeDump = "phone 081234567890 email test@example.com saldo Rp 1.250.000",
                    isRead = false,
                    createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T19:00:00+07:00"),
                ),
                LogEntity(
                    id = "log-ok-1",
                    deviceId = deviceA53,
                    stepName = "STATE_7_POST",
                    status = "success",
                    message = "Berhasil upload ke Shopee Video",
                    isRead = true,
                    createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T18:30:00+07:00"),
                ),
            ),
        )

        var ackEndpointCalled = false
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v1/logs/ack-read" -> {
                    ackEndpointCalled = true
                    respond(
                        content = """{"acknowledged_count":1}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                else -> error("Offline simulated for ${request.url.encodedPath}")
            }
        }

        val vm = buildViewModel(engine)
        val fixedNow = Instant.parse("2026-12-05T12:15:00Z") // 19:15 WIB
        vm.setClockProviderForTesting { fixedNow }

        val state = withTimeout(5_000L) {
            vm.uiState.first { it.nextSchedule != null && it.unreadErrorCount == 1 }
        }
        assertEquals("q-a53-next", state.nextSchedule!!.item.id)
        assertEquals(8L, state.nextSchedule!!.item.sequenceNumber)
        assertEquals(2, state.nextSchedule!!.products.size)
        assertEquals(2, state.recentLogs.size)
        assertEquals(1, state.unreadErrorCount)

        // Verify redaction for debug_node_dump (Gate 4 security check)
        val redactedDump = LogRedactor.redact(state.allLogs.first().debugNodeDump!!)
        assertFalse(redactedDump.contains("081234567890"))
        assertFalse(redactedDump.contains("test@example.com"))
        assertFalse(redactedDump.contains("1.250.000"))

        // Acknowledge logs read clears unread badge in Room and calls backend ack-read
        vm.acknowledgeAllLogsRead()
        val afterAck = withTimeout(5_000L) {
            vm.uiState.first { it.unreadErrorCount == 0 }
        }
        assertEquals(0, afterAck.unreadErrorCount)
        assertTrue(ackEndpointCalled)
    }

    @Test
    fun manualRunBridgeNeverCrashesWhenMp4MissingOrPermissionsMissing() = runBlocking {
        val scheduledItem = QueueEntity(
            id = "q-manual",
            sequenceNumber = 12L,
            ownerId = "owner-1",
            targetDeviceId = deviceA53,
            tiktokUrl = "https://vt.tiktok.com/m12",
            videoTitle = "Video Belum Diunduh",
            localFilePath = null,
            scheduledAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T20:00:00+07:00"),
            status = "scheduled",
            createdAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
            updatedAt = CanonicalTimestamp.normalizeToUtc("2026-12-05T08:00:00+07:00"),
        )
        db.queueDao().upsertQueueItem(scheduledItem)

        // Case 1: Stub returns PendingLocalMedia when MP4 is missing
        val missingMediaBridge = object : AutopilotActionBridge {
            override fun requestManualExecution(
                context: Context,
                item: QueueEntity,
                fileExistsChecker: (String) -> Boolean,
            ): AutopilotLaunchResult = AutopilotLaunchResult.PendingLocalMedia(
                "Video #${item.sequenceNumber} belum selesai diunduh.",
            )

            override fun notifyImmediatePostPersisted(
                context: Context,
                item: QueueEntity,
                fileExistsChecker: (String) -> Boolean,
            ): AutopilotLaunchResult = requestManualExecution(context, item, fileExistsChecker)

            override fun cancelAlarmAndCleanupLocalFiles(
                context: Context,
                queueId: String,
                localFilePath: String?,
                localThumbnailPath: String?,
            ) = Unit
        }

        val vm = buildViewModel(MockEngine { error("offline") }, bridge = missingMediaBridge)
        withTimeout(5_000L) { vm.uiState.first { it.nextSchedule != null } }

        vm.triggerManualRun(context)
        val afterMissing = withTimeout(5_000L) { vm.uiState.first { it.feedbackMessage != null } }
        assertTrue(afterMissing.feedbackMessage!!.contains("belum selesai diunduh"))
        assertFalse(afterMissing.promptOpenPermissions)

        // Case 2: Real Phase5AutopilotActionBridge detects missing permissions on fresh Robolectric context
        val realBridge = Phase5AutopilotActionBridge(DevicePermissionChecker(), prefs)
        val realResult = realBridge.requestManualExecution(context, scheduledItem)
        assertTrue(realResult is AutopilotLaunchResult.MissingPermissions)
        val missing = (realResult as AutopilotLaunchResult.MissingPermissions).missing
        assertTrue(ShoFastPermissionType.ACCESSIBILITY in missing)

        // Case 3: Cleanup helper only deletes files inside app sandbox
        val sandboxFile = File(context.cacheDir, "temp_video_test.mp4").apply { writeText("mp4") }
        assertTrue(sandboxFile.exists())
        realBridge.cancelAlarmAndCleanupLocalFiles(context, "q-manual", sandboxFile.absolutePath, null)
        assertFalse(sandboxFile.exists())
    }

    @Test
    fun offlineServerRefreshFallsBackGracefullyWithoutCrashing() = runBlocking {
        val vm = buildViewModel(MockEngine { error("PC Windows dimatikan") })
        vm.refreshFromServer()
        val state = withTimeout(5_000L) { vm.uiState.first { !it.isRefreshing && it.offlineNotice != null } }
        assertNotNull(state.offlineNotice)
        assertTrue(state.offlineNotice!!.contains("cache lokal"))
        vm.clearFeedback()
        assertNull(vm.uiState.value.feedbackMessage)
    }

    private fun buildViewModel(
        engine: MockEngine,
        bridge: AutopilotActionBridge = Phase5AutopilotActionBridge(DevicePermissionChecker(), prefs),
    ): HomeViewModel {
        val httpClient = HttpClient(engine) {
            install(ContentNegotiation) { json(json) }
            install(HttpTimeout)
        }
        val api = ShoFastApiClient(httpClient, prefs, ServerUrlValidator())
        val repo = ShoFastRepository(
            apiClient = api,
            queueDao = db.queueDao(),
            deviceSettingsDao = db.deviceSettingsDao(),
            logDao = db.logDao(),
            pendingSyncDao = db.pendingSyncDao(),
            securePrefs = prefs,
            localRescheduler = LocalRandomRescheduler(),
            json = json,
        )
        return HomeViewModel(
            repository = repo,
            securePrefs = prefs,
            permissionChecker = DevicePermissionChecker(),
            autopilotActionBridge = bridge,
        )
    }
}
