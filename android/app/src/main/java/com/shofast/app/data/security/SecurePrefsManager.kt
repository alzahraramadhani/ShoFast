package com.shofast.app.data.security

import android.content.SharedPreferences
import com.google.crypto.tink.Aead
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.charset.StandardCharsets
import java.util.Base64

interface EncryptedKeyValueBackend {
    fun getRaw(key: String): String?
    fun putRaw(key: String, value: String)
    fun removeRaw(key: String)
    fun clearAll()
}

class SharedPrefsKeyValueBackend(
    private val prefs: SharedPreferences,
) : EncryptedKeyValueBackend {
    override fun getRaw(key: String): String? = prefs.getString(key, null)

    override fun putRaw(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun removeRaw(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun clearAll() {
        prefs.edit().clear().apply()
    }
}

data class PairedDeviceConfig(
    val serverBaseUrl: String,
    val deviceToken: String,
    val deviceId: String,
    val deviceName: String,
    val shopeeAccountLabel: String,
    val strictHttpsOnly: Boolean,
) {
    override fun toString(): String =
        "PairedDeviceConfig(serverBaseUrl='$serverBaseUrl', deviceToken='[REDACTED]', " +
            "deviceId='$deviceId', deviceName='$deviceName', " +
            "shopeeAccountLabel='$shopeeAccountLabel', strictHttpsOnly=$strictHttpsOnly)"
}

/**
 * Stores sensitive pairing credentials (Server URL, Device ID, 256-bit Device Token)
 * encrypted at rest using Google Tink AES256-GCM AEAD backed by Android Keystore.
 *
 * Plaintext secrets are never persisted to disk and never exposed via toString() or Logcat.
 */
class SecurePrefsManager(
    private val aead: Aead,
    private val backend: EncryptedKeyValueBackend,
    private val urlValidator: ServerUrlValidator = ServerUrlValidator(),
) {

    private val _currentDeviceIdFlow = MutableStateFlow(decryptString(KEY_DEVICE_ID))
    val currentDeviceIdFlow: StateFlow<String?> = _currentDeviceIdFlow.asStateFlow()

    private val _pairingRevisionFlow = MutableStateFlow(0L)
    val pairingRevisionFlow: StateFlow<Long> = _pairingRevisionFlow.asStateFlow()

    private fun bumpPairingRevision() {
        _pairingRevisionFlow.value = _pairingRevisionFlow.value + 1L
    }

    fun getServerBaseUrl(): String? = decryptString(KEY_SERVER_BASE_URL)

    fun setServerBaseUrl(rawUrl: String, strictHttpsOnly: Boolean = isStrictHttpsOnly()): String {
        val result = urlValidator.validate(rawUrl, strictHttpsOnly = strictHttpsOnly)
        require(result is ServerUrlValidationResult.Valid) {
            (result as ServerUrlValidationResult.Invalid).reason
        }
        encryptString(KEY_SERVER_BASE_URL, result.normalizedBaseUrl)
        bumpPairingRevision()
        return result.normalizedBaseUrl
    }

    fun getDeviceToken(): String? = decryptString(KEY_DEVICE_TOKEN)

    fun setDeviceToken(token: String) {
        val cleaned = token.trim()
        require(cleaned.length >= 16) { "Device token tidak valid (terlalu pendek)." }
        encryptString(KEY_DEVICE_TOKEN, cleaned)
        bumpPairingRevision()
    }

    fun getDeviceId(): String? = decryptString(KEY_DEVICE_ID)

    fun setDeviceId(deviceId: String) {
        val cleaned = deviceId.trim()
        require(cleaned.isNotEmpty()) { "Device ID tidak boleh kosong." }
        encryptString(KEY_DEVICE_ID, cleaned)
        _currentDeviceIdFlow.value = cleaned
        bumpPairingRevision()
    }

    fun getDeviceName(): String? = decryptString(KEY_DEVICE_NAME)

    fun setDeviceName(deviceName: String) {
        encryptString(KEY_DEVICE_NAME, deviceName.trim())
    }

    fun getShopeeAccountLabel(): String? = decryptString(KEY_SHOPEE_ACCOUNT_LABEL)

    fun setShopeeAccountLabel(label: String) {
        encryptString(KEY_SHOPEE_ACCOUNT_LABEL, label.trim())
    }

    fun isStrictHttpsOnly(): Boolean =
        decryptString(KEY_STRICT_HTTPS_ONLY)?.toBooleanStrictOrNull() ?: false

    fun setStrictHttpsOnly(enabled: Boolean) {
        encryptString(KEY_STRICT_HTTPS_ONLY, enabled.toString())
    }

    fun getLastSseEventId(): String? = decryptString(KEY_LAST_SSE_EVENT_ID)

    fun setLastSseEventId(eventId: String?) {
        if (eventId.isNullOrBlank()) {
            backend.removeRaw(KEY_LAST_SSE_EVENT_ID)
        } else {
            encryptString(KEY_LAST_SSE_EVENT_ID, eventId.trim())
        }
    }

    fun savePairingConfig(
        serverBaseUrl: String,
        deviceToken: String,
        deviceId: String,
        deviceName: String,
        shopeeAccountLabel: String,
        strictHttpsOnly: Boolean = isStrictHttpsOnly(),
    ): PairedDeviceConfig {
        // Validate ALL inputs before mutating any persisted preference
        val urlResult = urlValidator.validate(serverBaseUrl, strictHttpsOnly = strictHttpsOnly)
        require(urlResult is ServerUrlValidationResult.Valid) {
            (urlResult as ServerUrlValidationResult.Invalid).reason
        }
        val cleanedToken = deviceToken.trim()
        require(cleanedToken.length >= 16) { "Device token tidak valid (terlalu pendek)." }
        val cleanedDeviceId = deviceId.trim()
        require(cleanedDeviceId.isNotEmpty()) { "Device ID tidak boleh kosong." }
        val cleanedDeviceName = deviceName.trim()
        val cleanedAccountLabel = shopeeAccountLabel.trim()

        encryptString(KEY_SERVER_BASE_URL, urlResult.normalizedBaseUrl)
        encryptString(KEY_DEVICE_TOKEN, cleanedToken)
        encryptString(KEY_DEVICE_ID, cleanedDeviceId)
        encryptString(KEY_DEVICE_NAME, cleanedDeviceName)
        encryptString(KEY_SHOPEE_ACCOUNT_LABEL, cleanedAccountLabel)
        encryptString(KEY_STRICT_HTTPS_ONLY, strictHttpsOnly.toString())
        _currentDeviceIdFlow.value = cleanedDeviceId
        bumpPairingRevision()

        return PairedDeviceConfig(
            serverBaseUrl = urlResult.normalizedBaseUrl,
            deviceToken = cleanedToken,
            deviceId = cleanedDeviceId,
            deviceName = cleanedDeviceName,
            shopeeAccountLabel = cleanedAccountLabel,
            strictHttpsOnly = strictHttpsOnly,
        )
    }

    fun getPairingConfig(): PairedDeviceConfig? {
        val url = getServerBaseUrl() ?: return null
        val token = getDeviceToken() ?: return null
        val deviceId = getDeviceId() ?: return null
        return PairedDeviceConfig(
            serverBaseUrl = url,
            deviceToken = token,
            deviceId = deviceId,
            deviceName = getDeviceName().orEmpty(),
            shopeeAccountLabel = getShopeeAccountLabel().orEmpty(),
            strictHttpsOnly = isStrictHttpsOnly(),
        )
    }

    fun isPaired(): Boolean =
        !getServerBaseUrl().isNullOrBlank() &&
            !getDeviceToken().isNullOrBlank() &&
            !getDeviceId().isNullOrBlank()

    fun clearAll() {
        backend.clearAll()
        _currentDeviceIdFlow.value = null
        bumpPairingRevision()
    }

    private fun encryptString(key: String, plaintext: String) {
        val associatedData = key.toByteArray(StandardCharsets.UTF_8)
        val ciphertext = aead.encrypt(
            plaintext.toByteArray(StandardCharsets.UTF_8),
            associatedData,
        )
        val encoded = Base64.getEncoder().encodeToString(ciphertext)
        backend.putRaw(key, encoded)
    }

    private fun decryptString(key: String): String? {
        val encoded = backend.getRaw(key) ?: return null
        return try {
            val ciphertext = Base64.getDecoder().decode(encoded)
            val associatedData = key.toByteArray(StandardCharsets.UTF_8)
            val plaintextBytes = aead.decrypt(ciphertext, associatedData)
            String(plaintextBytes, StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val PREFS_FILE_NAME = "shofast_secure_prefs"
        const val TINK_KEYSET_NAME = "shofast_tink_keyset"
        const val TINK_PREF_FILE_NAME = "shofast_tink_keyset_prefs"
        const val MASTER_KEY_URI = "android-keystore://shofast_master_key"

        private const val KEY_SERVER_BASE_URL = "enc_server_base_url"
        private const val KEY_DEVICE_TOKEN = "enc_device_token"
        private const val KEY_DEVICE_ID = "enc_device_id"
        private const val KEY_DEVICE_NAME = "enc_device_name"
        private const val KEY_SHOPEE_ACCOUNT_LABEL = "enc_shopee_account_label"
        private const val KEY_STRICT_HTTPS_ONLY = "enc_strict_https_only"
        private const val KEY_LAST_SSE_EVENT_ID = "enc_last_sse_event_id"
    }
}
