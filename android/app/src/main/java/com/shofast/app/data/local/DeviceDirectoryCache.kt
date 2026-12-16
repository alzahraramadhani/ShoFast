package com.shofast.app.data.local

import android.content.SharedPreferences
import com.shofast.app.data.remote.dto.DeviceResponseDto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class PairedDeviceSummary(
    val id: String,
    val deviceName: String,
    val shopeeAccountLabel: String = "",
    val isActive: Boolean = true,
) {
    val displayLabel: String
        get() = if (shopeeAccountLabel.isNotBlank()) {
            "$deviceName ($shopeeAccountLabel)"
        } else {
            deviceName.ifBlank { "Perangkat ${id.take(6)}" }
        }

    val shortBadgeLabel: String
        get() {
            val cleaned = deviceName.trim()
            if (cleaned.isEmpty()) return id.take(6)
            // Compact label for queue badges: e.g. "Samsung A53" -> "A53" if prefixed with Samsung
            val lower = cleaned.lowercase()
            return when {
                lower.startsWith("samsung galaxy ") -> cleaned.substring("samsung galaxy ".length).trim()
                lower.startsWith("samsung ") -> cleaned.substring("samsung ".length).trim()
                else -> cleaned.take(14)
            }
        }
}

interface DeviceDirectoryStore {
    fun readJson(): String?
    fun writeJson(payload: String)
    fun clear()
}

class SharedPrefsDeviceDirectoryStore(
    private val prefs: SharedPreferences,
) : DeviceDirectoryStore {
    override fun readJson(): String? = prefs.getString(KEY_DEVICES_JSON, null)
    override fun writeJson(payload: String) {
        prefs.edit().putString(KEY_DEVICES_JSON, payload).apply()
    }

    override fun clear() {
        prefs.edit().remove(KEY_DEVICES_JSON).apply()
    }

    companion object {
        private const val KEY_DEVICES_JSON = "cached_devices_json_v1"
    }
}

class InMemoryDeviceDirectoryStore : DeviceDirectoryStore {
    private var raw: String? = null
    override fun readJson(): String? = raw
    override fun writeJson(payload: String) {
        raw = payload
    }

    override fun clear() {
        raw = null
    }
}

/**
 * Lightweight SharedPreferences + in-memory cache of paired owner devices (e.g., Samsung A53 & A54).
 *
 * Keeps Room schema strictly at v1 during Phase 5 while supporting offline target-device picking
 * and ID-to-name badge mapping. Never stores tokens or credentials.
 */
class DeviceDirectoryCache(
    private val store: DeviceDirectoryStore,
    private val json: Json,
) {
    private val _devicesFlow = MutableStateFlow(loadFromStore())
    val devicesFlow: StateFlow<List<PairedDeviceSummary>> = _devicesFlow.asStateFlow()

    fun getCachedDevices(): List<PairedDeviceSummary> = _devicesFlow.value

    fun saveDevices(devices: List<PairedDeviceSummary>) {
        val normalized = devices
            .filter { it.id.isNotBlank() && it.isActive }
            .distinctBy { it.id }
        _devicesFlow.value = normalized
        runCatching {
            store.writeJson(json.encodeToString(normalized))
        }
    }

    fun clear() {
        _devicesFlow.value = emptyList()
        store.clear()
    }

    private fun loadFromStore(): List<PairedDeviceSummary> {
        val raw = store.readJson() ?: return emptyList()
        return try {
            json.decodeFromString<List<PairedDeviceSummary>>(raw)
        } catch (_: Exception) {
            emptyList()
        }
    }

    companion object {
        const val PREFS_FILE_NAME = "shofast_device_directory_cache"

        fun inMemory(
            json: Json = Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
                explicitNulls = false
            },
        ): DeviceDirectoryCache = DeviceDirectoryCache(InMemoryDeviceDirectoryStore(), json)
    }
}

fun DeviceResponseDto.toSummary(): PairedDeviceSummary = PairedDeviceSummary(
    id = id,
    deviceName = deviceName,
    shopeeAccountLabel = shopeeAccountLabel,
    isActive = isActive,
)
