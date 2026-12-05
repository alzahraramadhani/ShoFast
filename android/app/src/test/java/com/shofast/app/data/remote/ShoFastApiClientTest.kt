package com.shofast.app.data.remote

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.shofast.app.data.remote.dto.OfflineMutationDto
import com.shofast.app.data.remote.dto.OfflineSyncBatchRequestDto
import com.shofast.app.data.security.EncryptedKeyValueBackend
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerUrlValidator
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ShoFastApiClientTest {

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

    private lateinit var prefs: SecurePrefsManager
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Before
    fun setUp() {
        AeadConfig.register()
        val keyset = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keyset.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        prefs = SecurePrefsManager(aead, MapBackend(), ServerUrlValidator())
        prefs.savePairingConfig(
            serverBaseUrl = "http://192.168.1.10:8000",
            deviceToken = "shofast_test_bearer_token_256bit_0123456789",
            deviceId = "11111111-1111-1111-1111-111111111111",
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
        )
    }

    @Test
    fun sendsBearerHeaderOnlyAndParsesSseFramesWithLastEventId() = runTest {
        prefs.setLastSseEventId("evt-001")
        var capturedAuth: String? = null
        var capturedLastEventId: String? = null
        var capturedUrl: String? = null

        val ssePayload = buildString {
            append("retry: 3000\n\n")
            append(": keepalive\n\n")
            append("id: evt-002\n")
            append("event: queue.updated\n")
            append("data: {\"queue_item_id\":\"q1\",\"status\":\"ready\"}\n\n")
        }

        val engine = MockEngine { request ->
            capturedAuth = request.headers[HttpHeaders.Authorization]
            capturedLastEventId = request.headers["Last-Event-ID"]
            capturedUrl = request.url.toString()
            respond(
                content = ssePayload,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        }

        val client = ShoFastApiClient(buildMockClient(engine), prefs, ServerUrlValidator())
        val frames = client.streamEvents(reconnect = false).toList()

        assertEquals("Bearer shofast_test_bearer_token_256bit_0123456789", capturedAuth)
        assertEquals("evt-001", capturedLastEventId)
        assertFalse(capturedUrl!!.contains("token"))
        assertEquals(1, frames.size)
        assertEquals("evt-002", frames[0].id)
        assertEquals("queue.updated", frames[0].event)
        assertTrue(frames[0].data.contains("\"ready\""))
        assertEquals("evt-002", prefs.getLastSseEventId())
    }

    @Test
    fun syncsOfflineBatchWithBearerAuth() = runTest {
        var capturedPath: String? = null
        var capturedAuth: String? = null
        val engine = MockEngine { request ->
            capturedPath = request.url.encodedPath
            capturedAuth = request.headers[HttpHeaders.Authorization]
            respond(
                content = """
                    {
                      "results": [
                        {
                          "client_mutation_id": "m-1",
                          "outcome": "applied",
                          "new_version": 2
                        }
                      ],
                      "server_time": "2026-12-05T10:00:00+07:00"
                    }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }

        val client = ShoFastApiClient(buildMockClient(engine), prefs, ServerUrlValidator())
        val response = client.syncOfflineBatch(
            OfflineSyncBatchRequestDto(
                mutations = listOf(
                    OfflineMutationDto(
                        clientMutationId = "m-1",
                        mutationType = "queue_status_update",
                        queueItemId = "q-1",
                        expectedVersion = 1,
                        payload = buildJsonObject { put("status", "completed") },
                        occurredAt = "2026-12-05T09:59:00Z",
                    ),
                ),
            ),
        )

        assertEquals("/api/v1/sync/offline-batch", capturedPath)
        assertEquals("Bearer shofast_test_bearer_token_256bit_0123456789", capturedAuth)
        assertEquals(1, response.results.size)
        assertEquals("applied", response.results[0].outcome)
        assertEquals(2, response.results[0].newVersion)
    }

    @Test(expected = IllegalArgumentException::class)
    fun blocksCleartextPublicUrlOverrideBeforeSendingRequest() = runTest {
        val engine = MockEngine {
            error("Should never reach network for invalid public HTTP URL")
        }
        val client = ShoFastApiClient(buildMockClient(engine), prefs, ServerUrlValidator())
        client.checkReadiness(baseUrlOverride = "http://api.public-vps.com:8000")
    }

    @Test(expected = IllegalArgumentException::class)
    fun enforcesStrictHttpsOnBaseUrlOverrideWhenRequested() = runTest {
        val engine = MockEngine {
            error("Should never reach network for LAN HTTP when strictHttpsOnly=true")
        }
        val client = ShoFastApiClient(buildMockClient(engine), prefs, ServerUrlValidator())
        client.checkReadiness(
            baseUrlOverride = "http://192.168.1.10:8000",
            strictHttpsOnly = true,
        )
    }

    @Test(expected = UnconfiguredServerException::class)
    fun streamEventsFailsFastWhenUnpairedInsteadOfLoopingForever() = runTest {
        prefs.clearAll()
        val engine = MockEngine { error("Should never hit network when unpaired") }
        val client = ShoFastApiClient(buildMockClient(engine), prefs, ServerUrlValidator())
        client.streamEvents(reconnect = true).first()
    }

    @Test
    fun streamEventsPropagatesCancellationWithoutSwallowing() = runTest {
        var requests = 0
        val engine = MockEngine {
            requests++
            throw CancellationException("caller cancelled")
        }
        val client = ShoFastApiClient(buildMockClient(engine), prefs, ServerUrlValidator())
        var caughtCancellation = false
        try {
            client.streamEvents(reconnect = true, initialBackoffMs = 10L).toList()
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue(caughtCancellation)
        assertEquals(1, requests)
    }

    @Test
    fun streamEventsPreservesLeadingSpacesBeyondSingleSseSeparator() = runTest {
        val ssePayload = "id: e-9\nevent: message\ndata:   indented\n\n"
        val engine = MockEngine {
            respond(
                content = ssePayload,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
            )
        }
        val client = ShoFastApiClient(buildMockClient(engine), prefs, ServerUrlValidator())
        val frames = client.streamEvents(reconnect = false).toList()
        assertEquals(1, frames.size)
        assertEquals("  indented", frames[0].data)
    }

    private fun buildMockClient(engine: MockEngine): HttpClient = HttpClient(engine) {
        install(ContentNegotiation) {
            json(json)
        }
        install(HttpTimeout)
    }
}
