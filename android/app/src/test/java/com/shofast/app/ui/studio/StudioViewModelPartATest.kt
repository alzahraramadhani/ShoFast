package com.shofast.app.ui.studio

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.shofast.app.data.local.DeviceDirectoryCache
import com.shofast.app.data.local.ShoFastDatabase
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.domain.autopilot.Phase5AutopilotActionBridge
import com.shofast.app.domain.permissions.DevicePermissionChecker
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StudioViewModelPartATest {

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

    private lateinit var db: ShoFastDatabase
    private lateinit var prefs: SecurePrefsManager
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
        prefs = SecurePrefsManager(aead, MapBackend(), ServerUrlValidator())
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = "shofast_studio_part_a_token_0123456789abcdef",
            deviceId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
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
    fun emptyClipboardPasteAndInvalidTikTokUrlNeverCallBackend() {
        var fetchCalled = false
        val vm = buildViewModel { request ->
            if (request.url.encodedPath == "/api/v1/devices") {
                respond(
                    content = """{"items":[]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            } else {
                fetchCalled = true
                error("Network must not be called for invalid URL")
            }
        }

        vm.onPasteTikTokUrl(null)
        assertTrue(vm.uiState.value.feedbackMessage!!.contains("Clipboard kosong"))

        vm.onTikTokUrlChanged("https://tiktok.com@evil.com/video/1")
        vm.fetchTikTokVideo()
        assertNotNull(vm.uiState.value.tiktokUrlError)
        assertNull(vm.uiState.value.fetchedVideo)
        assertFalse(fetchCalled)
    }

    @Test
    fun fetchTikTokAndGenerateCaptionRequireProductAndManageHashtagChips() = runBlocking {
        val sig64 = "b".repeat(64)
        val vm = buildViewModel { request ->
            when (request.url.encodedPath) {
                "/api/v1/devices" -> respond(
                    content = """{"items":[]}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/tiktok/fetch" -> respond(
                    content = """
                        {
                          "task_id": "sf_0123456789abcdef0123456789abcdef",
                          "tiktok_video_id": "7340111222",
                          "author": "@racun_id",
                          "title": "Review Kipas Leher Portable",
                          "duration_sec": 38,
                          "size_bytes": 10485760,
                          "resolution": "1080p MP4",
                          "is_duplicate_warning": true,
                          "thumbnail_url": "http://192.168.1.10:8000/api/v1/thumbnails/sf_0123456789abcdef0123456789abcdef?exp=1893456000&sig=$sig64",
                          "download_url": "http://192.168.1.10:8000/api/v1/videos/download/sf_0123456789abcdef0123456789abcdef?exp=1893456000&sig=$sig64",
                          "file_hash_sha256": "${"c".repeat(64)}",
                          "cache_expires_at": "2026-12-06T12:00:00Z"
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                "/api/v1/ai/generate-caption" -> respond(
                    content = """
                        {
                          "caption_text": "Panas-panas wajib punya kipas leher ini! Cek keranjang oranye sekarang!",
                          "hashtags": ["#RacunShopee", "ShopeeVideo", "#KipasPortable"]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )

                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
        }

        vm.onPasteTikTokUrl("https://vt.tiktok.com/ZS2sample/")
        vm.fetchTikTokVideo()

        val afterFetch = withTimeout(5_000L) {
            vm.uiState.first { !it.isFetchingVideo && it.fetchedVideo != null }
        }
        assertEquals("sf_0123456789abcdef0123456789abcdef", afterFetch.fetchedVideo!!.taskId)
        assertTrue(afterFetch.fetchedVideo!!.isDuplicateWarning)

        // Per /grill-me decision: Generate Caption must stay disabled until >= 1 Shopee product is added
        assertFalse(afterFetch.canGenerateCaption)
        vm.generateCaption()
        assertNotNull(vm.uiState.value.errorMessage)
        assertTrue(vm.uiState.value.errorMessage!!.contains("minimal 1 produk"))

        // Add 1 product -> Generate Caption becomes enabled and succeeds
        vm.setProductsForState(
            listOf(
                StudioProductItem(
                    localKey = "p-1",
                    shopeeUrl = "https://s.shopee.co.id/abc123",
                    productName = "Kipas Leher Portable Mini",
                ),
            ),
        )
        assertTrue(vm.uiState.value.canGenerateCaption)

        vm.onKeywordsChanged("Hemat 50%, Adem")
        vm.generateCaption()

        val afterAi = withTimeout(5_000L) {
            vm.uiState.first { !it.isGeneratingCaption && it.captionText.isNotBlank() }
        }
        assertTrue(afterAi.captionText.contains("kipas leher"))
        assertEquals(listOf("#RacunShopee", "#ShopeeVideo", "#KipasPortable"), afterAi.hashtags)

        // Hashtag editing: normalize, prevent duplicates, remove
        assertTrue(vm.addHashtag("  Promo Murah! "))
        assertFalse(vm.addHashtag("#racunshopee"))
        assertTrue(vm.uiState.value.hashtags.contains("#PromoMurah"))
        vm.removeHashtag("#ShopeeVideo")
        assertFalse(vm.uiState.value.hashtags.contains("#ShopeeVideo"))

        // Reset Form clears everything cleanly
        vm.resetForm()
        assertEquals("", vm.uiState.value.tiktokUrl)
        assertNull(vm.uiState.value.fetchedVideo)
        assertEquals("", vm.uiState.value.captionText)
        assertTrue(vm.uiState.value.hashtags.isEmpty())
    }

    private fun buildViewModel(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): StudioViewModel {
        val client = HttpClient(MockEngine(handler)) {
            install(ContentNegotiation) { json(json) }
            install(HttpTimeout)
        }
        val api = ShoFastApiClient(client, prefs, ServerUrlValidator())
        val repo = ShoFastRepository(
            apiClient = api,
            queueDao = db.queueDao(),
            deviceSettingsDao = db.deviceSettingsDao(),
            logDao = db.logDao(),
            pendingSyncDao = db.pendingSyncDao(),
            securePrefs = prefs,
            localRescheduler = LocalRandomRescheduler(),
            json = json,
            deviceDirectoryCache = DeviceDirectoryCache.inMemory(json),
        )
        return StudioViewModel(
            apiClient = api,
            repository = repo,
            securePrefs = prefs,
            autopilotActionBridge = Phase5AutopilotActionBridge(DevicePermissionChecker(), prefs),
            savedStateHandle = SavedStateHandle(),
        )
    }
}
