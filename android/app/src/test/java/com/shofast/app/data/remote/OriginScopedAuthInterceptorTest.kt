package com.shofast.app.data.remote

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OriginScopedAuthInterceptorTest {

    private fun executeRequest(
        url: String,
        serverBaseUrl: String?,
        deviceToken: String?,
    ): Request {
        var capturedRequest: Request? = null
        val client = OkHttpClient.Builder()
            .addInterceptor(
                OriginScopedAuthInterceptor(
                    serverBaseUrlProvider = { serverBaseUrl },
                    deviceTokenProvider = { deviceToken },
                ),
            )
            .addInterceptor { chain ->
                capturedRequest = chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ByteArray(0).toResponseBody(null))
                    .build()
            }
            .build()

        client.newCall(Request.Builder().url(url).build()).execute().close()
        return requireNotNull(capturedRequest)
    }

    @Test
    fun attachesBearerTokenForMatchingLanTailscaleAndHttpsBackendApiPaths() {
        val token = "shofast_coil_secret_token_0123456789abcdef"

        val lanThumbReq = executeRequest(
            url = "http://192.168.1.10:8000/api/v1/thumbnails/sf_0123456789abcdef?exp=1&sig=expired",
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = token,
        )
        assertEquals("Bearer $token", lanThumbReq.header("Authorization"))

        val tailscaleVideoReq = executeRequest(
            url = "http://100.64.0.5:8000/api/v1/videos/download/sf_0123456789abcdef",
            serverBaseUrl = "http://100.64.0.5:8000/",
            deviceToken = token,
        )
        assertEquals("Bearer $token", tailscaleVideoReq.header("Authorization"))

        val httpsDefaultPortReq = executeRequest(
            url = "https://api.shofast.id:443/api/v1/thumbnails/sf_0123456789abcdef",
            serverBaseUrl = "https://api.shofast.id",
            deviceToken = token,
        )
        assertEquals("Bearer $token", httpsDefaultPortReq.header("Authorization"))
    }

    @Test
    fun neverLeaksTokenToExternalShopeeCdnPortMismatchSchemeDowngradeOrNonApiPaths() {
        val token = "shofast_coil_secret_token_0123456789abcdef"

        // External Shopee CDN (standard path and spoofed /api/v1/ path)
        assertNull(
            executeRequest(
                url = "https://down-id.img.susercontent.com/file/id-11134207-abc",
                serverBaseUrl = "http://192.168.1.10:8000",
                deviceToken = token,
            ).header("Authorization"),
        )
        assertNull(
            executeRequest(
                url = "https://down-id.img.susercontent.com/api/v1/thumbnails/sf_0123456789abcdef",
                serverBaseUrl = "http://192.168.1.10:8000",
                deviceToken = token,
            ).header("Authorization"),
        )

        // Different port on same host
        assertNull(
            executeRequest(
                url = "http://192.168.1.10:8001/api/v1/thumbnails/sf_0123456789abcdef",
                serverBaseUrl = "http://192.168.1.10:8000",
                deviceToken = token,
            ).header("Authorization"),
        )

        // Scheme downgrade (http vs configured https)
        assertNull(
            executeRequest(
                url = "http://api.shofast.id/api/v1/thumbnails/sf_0123456789abcdef",
                serverBaseUrl = "https://api.shofast.id",
                deviceToken = token,
            ).header("Authorization"),
        )

        // Same origin, but non-/api/v1/ paths
        assertNull(
            executeRequest(
                url = "http://192.168.1.10:8000/health",
                serverBaseUrl = "http://192.168.1.10:8000",
                deviceToken = token,
            ).header("Authorization"),
        )
        assertNull(
            executeRequest(
                url = "http://192.168.1.10:8000/api/v10/thumbnails/sf_0123456789abcdef",
                serverBaseUrl = "http://192.168.1.10:8000",
                deviceToken = token,
            ).header("Authorization"),
        )
        assertNull(
            executeRequest(
                url = "http://192.168.1.10:8000/api/v1/../health",
                serverBaseUrl = "http://192.168.1.10:8000",
                deviceToken = token,
            ).header("Authorization"),
        )

        // Embedded userinfo spoofing
        assertNull(
            executeRequest(
                url = "http://attacker@192.168.1.10:8000/api/v1/thumbnails/sf_0123456789abcdef",
                serverBaseUrl = "http://192.168.1.10:8000",
                deviceToken = token,
            ).header("Authorization"),
        )

        // Unpaired / missing credentials
        assertNull(
            executeRequest(
                url = "http://192.168.1.10:8000/api/v1/thumbnails/sf_0123456789abcdef",
                serverBaseUrl = null,
                deviceToken = token,
            ).header("Authorization"),
        )
        assertNull(
            executeRequest(
                url = "http://192.168.1.10:8000/api/v1/thumbnails/sf_0123456789abcdef",
                serverBaseUrl = "http://192.168.1.10:8000",
                deviceToken = "   ",
            ).header("Authorization"),
        )
    }

    @Test
    fun dynamicallyReflectsUpdatedServerOriginAndTokenAtRuntime() {
        var currentBaseUrl = "http://192.168.1.10:8000"
        var currentToken = "token_old_0123456789abcdef"

        var lastCaptured: Request? = null
        val client = OkHttpClient.Builder()
            .addInterceptor(
                OriginScopedAuthInterceptor(
                    serverBaseUrlProvider = { currentBaseUrl },
                    deviceTokenProvider = { currentToken },
                ),
            )
            .addInterceptor { chain ->
                lastCaptured = chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ByteArray(0).toResponseBody(null))
                    .build()
            }
            .build()

        client.newCall(
            Request.Builder().url("http://192.168.1.10:8000/api/v1/thumbnails/sf_1").build(),
        ).execute().close()
        assertEquals("Bearer $currentToken", lastCaptured!!.header("Authorization"))

        // Switch server to HTTPS VPS & rotated token -> old LAN origin must no longer receive auth
        currentBaseUrl = "https://vps.shofast.id"
        currentToken = "token_new_0123456789abcdef"

        client.newCall(
            Request.Builder().url("http://192.168.1.10:8000/api/v1/thumbnails/sf_1").build(),
        ).execute().close()
        assertNull(lastCaptured!!.header("Authorization"))

        client.newCall(
            Request.Builder().url("https://vps.shofast.id/api/v1/thumbnails/sf_1").build(),
        ).execute().close()
        assertEquals("Bearer $currentToken", lastCaptured!!.header("Authorization"))
    }
}
