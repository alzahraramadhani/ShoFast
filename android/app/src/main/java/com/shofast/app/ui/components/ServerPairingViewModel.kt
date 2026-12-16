package com.shofast.app.ui.components

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shofast.app.data.local.DeviceSettingsDao
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.remote.ShoFastApiException
import com.shofast.app.data.repository.toEntity
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.security.ServerTransportMode
import com.shofast.app.data.security.ServerUrlValidationResult
import com.shofast.app.data.security.ServerUrlValidator
import com.shofast.app.data.worker.NoOpPreDownloadScheduler
import com.shofast.app.data.worker.PreDownloadScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ServerPairingUiState(
    val serverUrl: String = "",
    val deviceToken: String = "",
    val strictHttpsOnly: Boolean = false,
    val transportMode: ServerTransportMode? = null,
    val urlWarning: String? = null,
    val urlError: String? = null,
    val isPaired: Boolean = false,
    val pairedDeviceId: String = "",
    val pairedDeviceName: String = "",
    val pairedShopeeAccountLabel: String = "",
    val isTesting: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

@HiltViewModel
class ServerPairingViewModel @Inject constructor(
    private val securePrefs: SecurePrefsManager,
    private val urlValidator: ServerUrlValidator,
    private val apiClient: ShoFastApiClient,
    private val deviceSettingsDao: DeviceSettingsDao,
    private val preDownloadScheduler: PreDownloadScheduler,
) : ViewModel() {

    constructor(
        securePrefs: SecurePrefsManager,
        urlValidator: ServerUrlValidator,
        apiClient: ShoFastApiClient,
        deviceSettingsDao: DeviceSettingsDao,
    ) : this(
        securePrefs = securePrefs,
        urlValidator = urlValidator,
        apiClient = apiClient,
        deviceSettingsDao = deviceSettingsDao,
        preDownloadScheduler = NoOpPreDownloadScheduler,
    )

    private val _uiState = MutableStateFlow(loadInitialState())
    val uiState: StateFlow<ServerPairingUiState> = _uiState.asStateFlow()

    private var pairingJob: Job? = null

    fun reloadFromPrefs() {
        if (_uiState.value.isTesting) return
        _uiState.value = loadInitialState()
    }

    private fun loadInitialState(): ServerPairingUiState {
        val existingUrl = securePrefs.getServerBaseUrl().orEmpty()
        val existingToken = securePrefs.getDeviceToken().orEmpty()
        val strict = securePrefs.isStrictHttpsOnly()
        val validation = if (existingUrl.isNotBlank()) {
            urlValidator.validate(existingUrl, strictHttpsOnly = strict)
        } else {
            null
        }
        return ServerPairingUiState(
            serverUrl = existingUrl,
            deviceToken = existingToken,
            strictHttpsOnly = strict,
            transportMode = (validation as? ServerUrlValidationResult.Valid)?.transportMode,
            urlWarning = (validation as? ServerUrlValidationResult.Valid)?.warningMessage,
            urlError = (validation as? ServerUrlValidationResult.Invalid)?.reason,
            isPaired = securePrefs.isPaired(),
            pairedDeviceId = securePrefs.getDeviceId().orEmpty(),
            pairedDeviceName = securePrefs.getDeviceName().orEmpty(),
            pairedShopeeAccountLabel = securePrefs.getShopeeAccountLabel().orEmpty(),
        )
    }

    fun onServerUrlChanged(rawUrl: String) {
        val strict = _uiState.value.strictHttpsOnly
        val validation = if (rawUrl.isBlank()) {
            null
        } else {
            urlValidator.validate(rawUrl, strictHttpsOnly = strict)
        }
        _uiState.update { state ->
            state.copy(
                serverUrl = rawUrl,
                transportMode = (validation as? ServerUrlValidationResult.Valid)?.transportMode,
                urlWarning = (validation as? ServerUrlValidationResult.Valid)?.warningMessage,
                urlError = (validation as? ServerUrlValidationResult.Invalid)?.reason,
                errorMessage = null,
                statusMessage = null,
            )
        }
    }

    fun onDeviceTokenChanged(rawToken: String) {
        _uiState.update {
            it.copy(
                deviceToken = rawToken,
                errorMessage = null,
                statusMessage = null,
            )
        }
    }

    fun onStrictHttpsToggled(enabled: Boolean) {
        val rawUrl = _uiState.value.serverUrl
        val validation = if (rawUrl.isBlank()) {
            null
        } else {
            urlValidator.validate(rawUrl, strictHttpsOnly = enabled)
        }
        _uiState.update { state ->
            state.copy(
                strictHttpsOnly = enabled,
                transportMode = (validation as? ServerUrlValidationResult.Valid)?.transportMode,
                urlWarning = (validation as? ServerUrlValidationResult.Valid)?.warningMessage,
                urlError = (validation as? ServerUrlValidationResult.Invalid)?.reason,
                errorMessage = null,
            )
        }
    }

    fun testAndSavePairing() {
        val snapshot = _uiState.value
        if (snapshot.isTesting) return
        val validation = urlValidator.validate(
            rawUrl = snapshot.serverUrl,
            strictHttpsOnly = snapshot.strictHttpsOnly,
        )
        if (validation is ServerUrlValidationResult.Invalid) {
            _uiState.update { it.copy(urlError = validation.reason, errorMessage = validation.reason) }
            return
        }
        val normalizedUrl = (validation as ServerUrlValidationResult.Valid).normalizedBaseUrl
        val cleanedToken = snapshot.deviceToken.trim()
        if (cleanedToken.length < 16) {
            _uiState.update {
                it.copy(errorMessage = "Device Token harus minimal 16 karakter (256-bit token dari server).")
            }
            return
        }

        pairingJob?.cancel()
        pairingJob = viewModelScope.launch {
            _uiState.update { it.copy(isTesting = true, errorMessage = null, statusMessage = null) }
            try {
                val readiness = apiClient.checkReadiness(
                    baseUrlOverride = normalizedUrl,
                    strictHttpsOnly = snapshot.strictHttpsOnly,
                )
                if (!readiness.status.equals("ready", ignoreCase = true) &&
                    !readiness.status.equals("ok", ignoreCase = true)
                ) {
                    throw IllegalStateException("Server belum siap (status: ${readiness.status}).")
                }

                val currentDevice = apiClient.getCurrentDevice(
                    baseUrlOverride = normalizedUrl,
                    tokenOverride = cleanedToken,
                    strictHttpsOnly = snapshot.strictHttpsOnly,
                )
                ensureActive()

                deviceSettingsDao.upsert(currentDevice.settings.toEntity())
                ensureActive()

                securePrefs.savePairingConfig(
                    serverBaseUrl = normalizedUrl,
                    deviceToken = cleanedToken,
                    deviceId = currentDevice.device.id,
                    deviceName = currentDevice.device.deviceName,
                    shopeeAccountLabel = currentDevice.device.shopeeAccountLabel,
                    strictHttpsOnly = snapshot.strictHttpsOnly,
                )
                preDownloadScheduler.ensurePeriodicSyncScheduled()
                preDownloadScheduler.enqueueImmediateSyncAndPreDownload(reason = "pairing")

                val labelSuffix = if (currentDevice.device.shopeeAccountLabel.isNotBlank()) {
                    " (${currentDevice.device.shopeeAccountLabel})"
                } else {
                    ""
                }

                _uiState.update {
                    it.copy(
                        serverUrl = normalizedUrl,
                        deviceToken = cleanedToken,
                        transportMode = validation.transportMode,
                        urlWarning = validation.warningMessage,
                        urlError = null,
                        isPaired = true,
                        pairedDeviceId = currentDevice.device.id,
                        pairedDeviceName = currentDevice.device.deviceName,
                        pairedShopeeAccountLabel = currentDevice.device.shopeeAccountLabel,
                        isTesting = false,
                        statusMessage = "Terhubung sebagai ${currentDevice.device.deviceName}$labelSuffix",
                        errorMessage = null,
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: ShoFastApiException) {
                val friendly = when (ex.statusCode) {
                    401 -> "Device Token ditolak atau sudah di-revoke (HTTP 401)."
                    403 -> "Akses perangkat tidak diizinkan (HTTP 403)."
                    503 -> "Database server belum siap (HTTP 503)."
                    else -> LogRedactor.redact(ex.message)
                }
                _uiState.update { it.copy(isTesting = false, errorMessage = friendly) }
            } catch (ex: Exception) {
                _uiState.update {
                    it.copy(
                        isTesting = false,
                        errorMessage = LogRedactor.redact(
                            ex.message ?: "Gagal menghubungi server. Periksa IP/URL dan jaringan.",
                        ),
                    )
                }
            }
        }
    }

    fun clearPairing() {
        pairingJob?.cancel()
        pairingJob = null
        securePrefs.clearAll()
        _uiState.value = ServerPairingUiState(
            statusMessage = "Pairing perangkat telah dihapus dari penyimpanan terenkripsi.",
        )
    }
}
