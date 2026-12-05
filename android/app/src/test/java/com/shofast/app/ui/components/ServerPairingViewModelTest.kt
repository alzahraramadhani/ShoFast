package com.shofast.app.ui.components

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.shofast.app.data.local.DeviceSettingsDao
import com.shofast.app.data.local.DeviceSettingsEntity
import com.shofast.app.data.local.ShoFastDatabase
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerTransportMode
import com.shofast.app.data.security.ServerUrlValidator
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ServerPairingViewModelTest {

    private class MapBackend : EncryptedKeyValueBackend {
        val map = mutableMapOf<String, String>()
        override fun getRaw(key: String): String? = map[key]
        override fun putRaw(key: String, value: String) {
            map[key] = value
        }

        override fun removeRaw(key: String) {
            map.remove(key)
        }

        override fun clearAll() {
            map.clear()
        }
    }

    private lateinit var db: ShoFastDatabase
    private lateinit var prefs: SecurePrefsManager
    private val validator = ServerUrlValidator()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        prefs = SecurePrefsManager(aead, MapBackend(), validator)
        val context = ApplicationProvider.getApplicationContext<Context>()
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
    fun rejectsPublicHttpAndWarnsOnLanHttp() {
        val vm = buildViewModel { error("No network expected") }

        vm.onServerUrlChanged("http://api.public-server.com:8000")
        assertNotNull(vm.uiState.value.urlError)

        vm.onServerUrlChanged("http://192.168.1.15:8000")
        assertNull(vm.uiState.value.urlError)
        assertEquals(ServerTransportMode.HTTP_LOCAL_OR_TAILSCALE, vm.uiState.value.transportMode)
        assertNotNull(vm.uiState.value.urlWarning)

        vm.onStrictHttpsToggled(true)
        assertNotNull(vm.uiState.value.urlError)
    }

    @Test
    fun testAndSavePairingPersistsEncryptedCredentialsAndRoomDeviceSettings() = runBlocking {
        val token = "shofast_a53_secret_token_0123456789abcdef"
        val vm = buildViewModel { request ->
            when (request.url.encodedPath) {
                "/health/ready" -> respond(
                    content = """{"status":"ready","database":"connected"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/devices/me" -> {
                    assertEquals("Bearer $token", request.headers[HttpHeaders.Authorization])
                    respond(
                        content = """
                            {
                              "device": {
                                "id": "dev-a53-uuid",
                                "owner_id": "owner-1",
                                "device_name": "Samsung A53",
                                "shopee_account_label": "Akun 1",
                                "is_active": true,
                                "created_at": "2026-12-05T08:00:00Z"
                              },
                              "settings": {
                                "id": "set-a53-uuid",
                                "device_id": "dev-a53-uuid",
                                "window_start_time": "09:00:00",
                                "window_end_time": "17:00:00",
                                "daily_video_quota": 5,
                                "min_cooldown_minutes": 45,
                                "auto_retry_max": 2,
                                "cleanup_after_post": true,
                                "default_ai_style": "racun shopee",
                                "updated_at": "2026-12-05T08:00:00Z"
                              }
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }

        vm.onServerUrlChanged("http://192.168.1.10:8000/")
        vm.onDeviceTokenChanged(token)
        vm.testAndSavePairing()

        val state = withTimeout(5_000L) {
            vm.uiState.first { !it.isTesting && (it.isPaired || it.errorMessage != null) }
        }
        assertTrue(state.isPaired)
        assertEquals("Samsung A53", state.pairedDeviceName)
        assertEquals("Akun 1", state.pairedShopeeAccountLabel)
        assertNull(state.errorMessage)
        assertTrue(state.statusMessage!!.contains("Samsung A53 (Akun 1)"))

        assertTrue(prefs.isPaired())
        assertEquals("http://192.168.1.10:8000", prefs.getServerBaseUrl())
        assertEquals(token, prefs.getDeviceToken())

        val storedSettings = db.deviceSettingsDao().getSettings("dev-a53-uuid")
        assertNotNull(storedSettings)
        assertEquals(45, storedSettings!!.minCooldownMinutes)

        vm.clearPairing()
        assertFalse(prefs.isPaired())
        assertFalse(vm.uiState.value.isPaired)
    }

    @Test
    fun handlesUnauthorizedTokenWithoutLeakingSecret() = runBlocking {
        val secretToken = "revoked_secret_token_9876543210abcdef"
        val vm = buildViewModel { request ->
            when (request.url.encodedPath) {
                "/health/ready" -> respond(
                    content = """{"status":"ready","database":"connected"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/devices/me" -> respond(
                    content = """{"detail":"Invalid token"}""",
                    status = HttpStatusCode.Unauthorized,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> error("Unexpected path")
            }
        }

        vm.onServerUrlChanged("https://api.shofast.id")
        vm.onDeviceTokenChanged(secretToken)
        vm.testAndSavePairing()

        val state = withTimeout(5_000L) {
            vm.uiState.first { !it.isTesting && (it.isPaired || it.errorMessage != null) }
        }
        assertFalse(state.isPaired)
        assertNotNull(state.errorMessage)
        assertTrue(state.errorMessage!!.contains("401"))
        assertFalse(state.errorMessage!!.contains(secretToken))
    }

    @Test
    fun reloadFromPrefsClearsStaleDraftAndTransientErrorsOnDialogReopen() {
        prefs.savePairingConfig(
            serverBaseUrl = "https://api.shofast.id",
            deviceToken = "saved_secret_token_0123456789abcdef",
            deviceId = "dev-a54-uuid",
            deviceName = "Samsung A54",
            shopeeAccountLabel = "Akun 2",
            strictHttpsOnly = true,
        )

        val vm = buildViewModel { error("No network expected") }
        vm.onServerUrlChanged("http://broken.public.com")
        assertNotNull(vm.uiState.value.urlError)

        // Simulate user dismissing and reopening the dialog
        vm.reloadFromPrefs()
        assertEquals("https://api.shofast.id", vm.uiState.value.serverUrl)
        assertNull(vm.uiState.value.urlError)
        assertNull(vm.uiState.value.errorMessage)
        assertTrue(vm.uiState.value.isPaired)
        assertEquals("Samsung A54", vm.uiState.value.pairedDeviceName)
    }

    @Test
    fun clearPairingDuringInFlightRequestCancelsCleanlyWithoutErrorBanner() = runBlocking {
        val requestStarted = CompletableDeferred<Unit>()
        val holdInFlight = CompletableDeferred<Unit>()
        val vm = buildViewModel { request ->
            when (request.url.encodedPath) {
                "/health/ready" -> {
                    requestStarted.complete(Unit)
                    holdInFlight.await()
                    respond(
                        content = """{"status":"ready","database":"connected"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }

        vm.onServerUrlChanged("http://192.168.1.10:8000")
        vm.onDeviceTokenChanged("shofast_inflight_cancel_token_0123456789")
        vm.testAndSavePairing()

        withTimeout(5_000L) {
            requestStarted.await()
        }
        assertTrue(vm.uiState.value.isTesting)

        vm.clearPairing()
        yield()
        delay(50L)

        val state = vm.uiState.value
        assertFalse(state.isTesting)
        assertFalse(state.isPaired)
        assertNull(state.errorMessage)
        assertEquals("", state.serverUrl)
        assertEquals("", state.deviceToken)
        assertNotNull(state.statusMessage)
        assertTrue(state.statusMessage!!.contains("dihapus"))
        assertFalse(prefs.isPaired())
    }

    @Test
    fun clearPairingDuringSecondRequestDevicesMeCancelsCleanlyEvenWhenPreviouslyPaired() = runBlocking {
        // Real UI flow: user is already paired (so "Hapus Pairing" button is visible),
        // starts re-pairing, /health/ready succeeds, and user taps "Hapus Pairing" while /devices/me is in flight.
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = "shofast_existing_paired_token_0123456789",
            deviceId = "dev-a53-old",
            deviceName = "Samsung A53 Old",
            shopeeAccountLabel = "Akun 1",
        )
        val devicesMeStarted = CompletableDeferred<Unit>()
        val holdDevicesMe = CompletableDeferred<Unit>()
        val vm = buildViewModel { request ->
            when (request.url.encodedPath) {
                "/health/ready" -> respond(
                    content = """{"status":"ready","database":"connected"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/devices/me" -> {
                    devicesMeStarted.complete(Unit)
                    holdDevicesMe.await()
                    respond(
                        content = """
                            {
                              "device": {
                                "id": "dev-a53-new",
                                "owner_id": "owner-1",
                                "device_name": "Samsung A53 New",
                                "shopee_account_label": "Akun 1",
                                "is_active": true,
                                "created_at": "2026-12-05T08:00:00Z"
                              },
                              "settings": {
                                "id": "set-a53-new",
                                "device_id": "dev-a53-new",
                                "window_start_time": "09:00:00",
                                "window_end_time": "17:00:00",
                                "daily_video_quota": 5,
                                "min_cooldown_minutes": 45,
                                "auto_retry_max": 2,
                                "cleanup_after_post": true,
                                "default_ai_style": "racun shopee",
                                "updated_at": "2026-12-05T08:00:00Z"
                              }
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }

        vm.onDeviceTokenChanged("shofast_replacement_token_0123456789abcdef")
        vm.testAndSavePairing()

        withTimeout(5_000L) {
            devicesMeStarted.await()
        }
        assertTrue(vm.uiState.value.isTesting)

        vm.clearPairing()
        // Even if the deferred mock completes afterward, cancelled job must not persist or overwrite UI
        holdDevicesMe.complete(Unit)
        yield()
        delay(50L)

        val state = vm.uiState.value
        assertFalse(state.isTesting)
        assertFalse(state.isPaired)
        assertNull(state.errorMessage)
        assertEquals("", state.serverUrl)
        assertEquals("", state.deviceToken)
        assertNotNull(state.statusMessage)
        assertTrue(state.statusMessage!!.contains("dihapus"))
        assertFalse(prefs.isPaired())
        assertNull(db.deviceSettingsDao().getSettings("dev-a53-new"))
    }

    @Test
    fun roomPersistenceFailureDoesNotLeavePartialCredentialsInSecurePrefs() = runBlocking {
        val failingDao = object : DeviceSettingsDao {
            override fun observeSettings(deviceId: String): Flow<DeviceSettingsEntity?> = flowOf(null)
            override suspend fun getSettings(deviceId: String): DeviceSettingsEntity? = null
            override suspend fun upsert(settings: DeviceSettingsEntity) {
                throw IllegalStateException("Simulated SQLite disk full")
            }
        }

        val vm = buildViewModel(deviceSettingsDaoOverride = failingDao) { request ->
            when (request.url.encodedPath) {
                "/health/ready" -> respond(
                    content = """{"status":"ready","database":"connected"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/devices/me" -> respond(
                    content = """
                        {
                          "device": {
                            "id": "dev-a53-db-fail",
                            "owner_id": "owner-1",
                            "device_name": "Samsung A53",
                            "shopee_account_label": "Akun 1",
                            "is_active": true,
                            "created_at": "2026-12-05T08:00:00Z"
                          },
                          "settings": {
                            "id": "set-a53-db-fail",
                            "device_id": "dev-a53-db-fail",
                            "window_start_time": "09:00:00",
                            "window_end_time": "17:00:00",
                            "daily_video_quota": 5,
                            "min_cooldown_minutes": 45,
                            "auto_retry_max": 2,
                            "cleanup_after_post": true,
                            "default_ai_style": "racun shopee",
                            "updated_at": "2026-12-05T08:00:00Z"
                          }
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }

        vm.onServerUrlChanged("http://192.168.1.10:8000")
        vm.onDeviceTokenChanged("shofast_db_failure_token_0123456789abcdef")
        vm.testAndSavePairing()

        val state = withTimeout(5_000L) {
            vm.uiState.first { !it.isTesting && (it.isPaired || it.errorMessage != null) }
        }
        assertFalse(state.isPaired)
        assertNotNull(state.errorMessage)
        assertTrue(state.errorMessage!!.contains("SQLite disk full"))
        assertFalse("SecurePrefs must remain unpaired when Room upsert fails", prefs.isPaired())
    }

    @Test
    fun clearPairingDuringRoomUpsertDoesNotSaveCredentialsOrOverwriteClearedState() = runBlocking {
        val upsertStarted = CompletableDeferred<Unit>()
        val holdUpsert = CompletableDeferred<Unit>()
        val suspendingDao = object : DeviceSettingsDao {
            override fun observeSettings(deviceId: String): Flow<DeviceSettingsEntity?> = flowOf(null)
            override suspend fun getSettings(deviceId: String): DeviceSettingsEntity? = null
            override suspend fun upsert(settings: DeviceSettingsEntity) {
                upsertStarted.complete(Unit)
                holdUpsert.await()
            }
        }

        val vm = buildViewModel(deviceSettingsDaoOverride = suspendingDao) { request ->
            when (request.url.encodedPath) {
                "/health/ready" -> respond(
                    content = """{"status":"ready","database":"connected"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/devices/me" -> respond(
                    content = """
                        {
                          "device": {
                            "id": "dev-a53-upsert-cancel",
                            "owner_id": "owner-1",
                            "device_name": "Samsung A53",
                            "shopee_account_label": "Akun 1",
                            "is_active": true,
                            "created_at": "2026-12-05T08:00:00Z"
                          },
                          "settings": {
                            "id": "set-a53-upsert-cancel",
                            "device_id": "dev-a53-upsert-cancel",
                            "window_start_time": "09:00:00",
                            "window_end_time": "17:00:00",
                            "daily_video_quota": 5,
                            "min_cooldown_minutes": 45,
                            "auto_retry_max": 2,
                            "cleanup_after_post": true,
                            "default_ai_style": "racun shopee",
                            "updated_at": "2026-12-05T08:00:00Z"
                          }
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }

        vm.onServerUrlChanged("http://192.168.1.10:8000")
        vm.onDeviceTokenChanged("shofast_upsert_cancel_token_0123456789")
        vm.testAndSavePairing()

        withTimeout(5_000L) {
            upsertStarted.await()
        }
        assertTrue(vm.uiState.value.isTesting)

        vm.clearPairing()
        holdUpsert.complete(Unit)
        yield()
        delay(50L)

        val state = vm.uiState.value
        assertFalse(state.isTesting)
        assertFalse(state.isPaired)
        assertNull(state.errorMessage)
        assertNotNull(state.statusMessage)
        assertTrue(state.statusMessage!!.contains("dihapus"))
        assertFalse("SecurePrefs must remain unpaired after mid-upsert clearPairing", prefs.isPaired())
    }

    private fun buildViewModel(
        deviceSettingsDaoOverride: DeviceSettingsDao = db.deviceSettingsDao(),
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): ServerPairingViewModel {
        val engine = MockEngine(handler)
        val client = HttpClient(engine) {
            install(ContentNegotiation) { json(json) }
            install(HttpTimeout)
        }
        val api = ShoFastApiClient(client, prefs, validator)
        return ServerPairingViewModel(
            securePrefs = prefs,
            urlValidator = validator,
            apiClient = api,
            deviceSettingsDao = deviceSettingsDaoOverride,
        )
    }
}
