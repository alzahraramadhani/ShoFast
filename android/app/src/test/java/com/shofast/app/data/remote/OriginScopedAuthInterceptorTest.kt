package com.shofast.app.data.remote

import com.shofast.app.ShoFastApplication
import com.shofast.app.testutil.LoopbackHttpResponse
import com.shofast.app.testutil.LoopbackTestHttpServer
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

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

        // Reverse-proxy subpath: matches /shofast/api/v1/ but NOT /other/api/v1/
        currentBaseUrl = "https://vps.shofast.id/shofast"
        client.newCall(
            Request.Builder().url("https://vps.shofast.id/shofast/api/v1/thumbnails/sf_1").build(),
        ).execute().close()
        assertEquals("Bearer $currentToken", lastCaptured!!.header("Authorization"))

        client.newCall(
            Request.Builder().url("https://vps.shofast.id/other/api/v1/thumbnails/sf_1").build(),
        ).execute().close()
        assertNull(lastCaptured!!.header("Authorization"))
    }

    @Test
    fun coilOkHttpClientStripsBearerOnSameHostAndCrossHostRedirectsAndBlocksExternalToInternalAuthInjection() {
        val token = "shofast_redirect_guard_token_0123456789abcdef"
        val receivedAuthByPath = ConcurrentHashMap<String, String>()

        lateinit var backendServer: LoopbackTestHttpServer
        lateinit var externalServer: LoopbackTestHttpServer

        externalServer = LoopbackTestHttpServer { req ->
            when (req.path) {
                "/steal.jpg" -> {
                    receivedAuthByPath["external_steal"] = req.headers["authorization"] ?: "NONE"
                    LoopbackHttpResponse(200)
                }

                "/bounce" -> LoopbackHttpResponse(
                    statusCode = 302,
                    reason = "Found",
                    headers = mapOf("Location" to "${backendServer.baseUrl}/api/v1/thumbnails/sf_from_external"),
                )

                else -> LoopbackHttpResponse(404, "Not Found")
            }
        }
        backendServer = LoopbackTestHttpServer { req ->
            when (req.path) {
                "/api/v1/thumbnails/sf_ok" -> {
                    receivedAuthByPath["backend_ok"] = req.headers["authorization"] ?: "NONE"
                    LoopbackHttpResponse(200)
                }

                "/api/v1/thumbnails/sf_same_host_redir" -> {
                    receivedAuthByPath["backend_redir_hop1"] = req.headers["authorization"] ?: "NONE"
                    LoopbackHttpResponse(
                        statusCode = 302,
                        reason = "Found",
                        headers = mapOf("Location" to "${backendServer.baseUrl}/public/other.jpg"),
                    )
                }

                "/public/other.jpg" -> {
                    receivedAuthByPath["backend_public_hop2"] = req.headers["authorization"] ?: "NONE"
                    LoopbackHttpResponse(200)
                }

                "/api/v1/thumbnails/sf_cross_host_redir" -> LoopbackHttpResponse(
                    statusCode = 302,
                    reason = "Found",
                    headers = mapOf("Location" to "${externalServer.baseUrl}/steal.jpg"),
                )

                "/api/v1/thumbnails/sf_from_external" -> {
                    receivedAuthByPath["backend_from_external"] = req.headers["authorization"] ?: "NONE"
                    LoopbackHttpResponse(200)
                }

                else -> LoopbackHttpResponse(404, "Not Found")
            }
        }

        try {
            val client = ShoFastApplication.buildCoilOkHttpClient(
                serverBaseUrlProvider = { backendServer.baseUrl },
                deviceTokenProvider = { token },
            )

            // 1) Normal backend thumbnail request carries Bearer auth
            client.newCall(
                Request.Builder().url("${backendServer.baseUrl}/api/v1/thumbnails/sf_ok").build(),
            ).execute().close()
            assertEquals("Bearer $token", receivedAuthByPath["backend_ok"])

            // 2) Same-host redirect out of /api/v1/ MUST strip Authorization on hop 2
            client.newCall(
                Request.Builder().url("${backendServer.baseUrl}/api/v1/thumbnails/sf_same_host_redir").build(),
            ).execute().close()
            assertEquals("Bearer $token", receivedAuthByPath["backend_redir_hop1"])
            assertEquals("NONE", receivedAuthByPath["backend_public_hop2"])

            // 3) Cross-port/host redirect MUST NOT leak Authorization to external host
            client.newCall(
                Request.Builder().url("${backendServer.baseUrl}/api/v1/thumbnails/sf_cross_host_redir").build(),
            ).execute().close()
            assertEquals("NONE", receivedAuthByPath["external_steal"])

            // 4) External URL bouncing to internal /api/v1/ MUST NOT get Authorization injected
            client.newCall(
                Request.Builder().url("${externalServer.baseUrl}/bounce").build(),
            ).execute().close()
            assertEquals("NONE", receivedAuthByPath["backend_from_external"])
        } finally {
            backendServer.close()
            externalServer.close()
        }
    }
}
