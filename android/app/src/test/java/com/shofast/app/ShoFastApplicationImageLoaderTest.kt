package com.shofast.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import coil.request.ImageRequest
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.testutil.LoopbackHttpResponse
import com.shofast.app.testutil.LoopbackTestHttpServer
import dagger.Lazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShoFastApplicationImageLoaderTest {

    private class MapBackend : EncryptedKeyValueBackend {
        private val map = mutableMapOf<String, String>()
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

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun newImageLoaderAttachesOriginScopedAuthAndOmitsOnExternalOrigin() = runBlocking {
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        val prefs = SecurePrefsManager(aead, MapBackend(), ServerUrlValidator())

        val receivedAuth = ConcurrentHashMap<String, String>()
        val token = "shofast_app_coil_wiring_token_0123456789abcdef"

        val backendServer = LoopbackTestHttpServer { req ->
            receivedAuth["backend"] = req.headers["authorization"] ?: "NONE"
            LoopbackHttpResponse(404, "Not Found")
        }
        val externalServer = LoopbackTestHttpServer { req ->
            receivedAuth["external"] = req.headers["authorization"] ?: "NONE"
            LoopbackHttpResponse(404, "Not Found")
        }

        try {
            prefs.savePairingConfig(
                serverBaseUrl = backendServer.baseUrl,
                deviceToken = token,
                deviceId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
                deviceName = "Samsung A53",
                shopeeAccountLabel = "Akun 1",
            )

            val app = ApplicationProvider.getApplicationContext<Context>() as ShoFastApplication
            app.securePrefsManager = Lazy { prefs }

            val imageLoader = app.newImageLoader()
            assertNotNull(imageLoader)
            try {
                withTimeout(10_000L) {
                    imageLoader.execute(
                        ImageRequest.Builder(app)
                            .data("${backendServer.baseUrl}/api/v1/thumbnails/sf_app_test_0001?exp=1&sig=expired")
                            .build(),
                    )
                    imageLoader.execute(
                        ImageRequest.Builder(app)
                            .data("${externalServer.baseUrl}/api/v1/thumbnails/sf_app_test_0001")
                            .build(),
                    )
                }
            } finally {
                imageLoader.shutdown()
            }

            assertEquals("Bearer $token", receivedAuth["backend"])
            assertEquals("NONE", receivedAuth["external"])
        } finally {
            backendServer.close()
            externalServer.close()
        }
    }
}
