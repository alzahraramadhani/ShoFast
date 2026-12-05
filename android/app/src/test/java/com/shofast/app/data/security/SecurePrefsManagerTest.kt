package com.shofast.app.data.security

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SecurePrefsManagerTest {

    private class InMemoryBackend : EncryptedKeyValueBackend {
        val rawMap = mutableMapOf<String, String>()
        override fun getRaw(key: String): String? = rawMap[key]
        override fun putRaw(key: String, value: String) {
            rawMap[key] = value
        }

        override fun removeRaw(key: String) {
            rawMap.remove(key)
        }

        override fun clearAll() {
            rawMap.clear()
        }
    }

    private lateinit var backend: InMemoryBackend
    private lateinit var manager: SecurePrefsManager

    @Before
    fun setUp() {
        AeadConfig.register()
        val keysetHandle = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
        val aead = keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        backend = InMemoryBackend()
        manager = SecurePrefsManager(aead, backend, ServerUrlValidator())
    }

    @Test
    fun encryptsSecretsAtRestAndDecryptsRoundTrip() {
        val rawToken = "shofast_256bit_secret_token_a53_0123456789abcdef"
        val config = manager.savePairingConfig(
            serverBaseUrl = "https://api.shofast.id/",
            deviceToken = rawToken,
            deviceId = "11111111-2222-3333-4444-555555555555",
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
            strictHttpsOnly = true,
        )

        assertTrue(manager.isPaired())
        assertEquals("https://api.shofast.id", config.serverBaseUrl)
        assertEquals(rawToken, manager.getDeviceToken())
        assertEquals("Samsung A53", manager.getDeviceName())
        assertEquals("Akun 1", manager.getShopeeAccountLabel())
        assertTrue(manager.isStrictHttpsOnly())

        // Plaintext secret MUST NOT appear anywhere in underlying key-value storage
        for ((_, storedValue) in backend.rawMap) {
            assertFalse(storedValue.contains(rawToken))
            assertFalse(storedValue.contains("api.shofast.id"))
        }

        // PairedDeviceConfig.toString() must redact the device token
        val summary = config.toString()
        assertFalse(summary.contains(rawToken))
        assertTrue(summary.contains("[REDACTED]"))
    }

    @Test
    fun ciphertextSwapAcrossKeysFailsAssociatedDataAuthentication() {
        manager.setDeviceToken("token_a_1234567890abcdef")
        manager.setDeviceId("device-uuid-1234")
        val tokenCipher = backend.rawMap["enc_device_token"]!!
        backend.rawMap["enc_device_id"] = tokenCipher

        assertNull(manager.getDeviceId())
        assertNotEquals("token_a_1234567890abcdef", manager.getDeviceId())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPublicCleartextUrlBeforePersisting() {
        manager.setServerBaseUrl("http://api.public-domain.com:8000")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsShortDeviceToken() {
        manager.setDeviceToken("short")
    }

    @Test
    fun clearAllRemovesAllPairingState() {
        manager.savePairingConfig(
            serverBaseUrl = "http://192.168.1.25:8000",
            deviceToken = "shofast_token_value_1234567890",
            deviceId = "aaaa-bbbb",
            deviceName = "Samsung A54",
            shopeeAccountLabel = "Akun 2",
        )
        assertTrue(manager.isPaired())
        assertEquals("aaaa-bbbb", manager.currentDeviceIdFlow.value)
        manager.clearAll()
        assertFalse(manager.isPaired())
        assertNull(manager.getPairingConfig())
        assertNull(manager.currentDeviceIdFlow.value)
    }

    @Test
    fun savePairingConfigIsAtomicWhenValidationFails() {
        manager.savePairingConfig(
            serverBaseUrl = "https://old.shofast.id",
            deviceToken = "old_valid_token_0123456789abcdef",
            deviceId = "old-device-id",
            deviceName = "Samsung A53",
            shopeeAccountLabel = "Akun 1",
            strictHttpsOnly = true,
        )

        var threw = false
        try {
            manager.savePairingConfig(
                serverBaseUrl = "https://new.shofast.id",
                deviceToken = "too_short",
                deviceId = "new-device-id",
                deviceName = "Samsung A54",
                shopeeAccountLabel = "Akun 2",
                strictHttpsOnly = true,
            )
        } catch (_: IllegalArgumentException) {
            threw = true
        }

        assertTrue(threw)
        // Original pairing credentials must remain completely intact
        assertEquals("https://old.shofast.id", manager.getServerBaseUrl())
        assertEquals("old_valid_token_0123456789abcdef", manager.getDeviceToken())
        assertEquals("old-device-id", manager.getDeviceId())
        assertEquals("old-device-id", manager.currentDeviceIdFlow.value)
    }
}
