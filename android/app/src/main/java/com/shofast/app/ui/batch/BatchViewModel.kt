package com.shofast.app.ui.batch

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shofast.app.data.local.PairedDeviceSummary
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.remote.ShoFastApiException
import com.shofast.app.data.remote.UnconfiguredServerException
import com.shofast.app.data.remote.dto.AiGenerateCaptionRequestDto
import com.shofast.app.data.remote.dto.BatchCreateRequestDto
import com.shofast.app.data.remote.dto.BatchJobDetailResponseDto
import com.shofast.app.data.remote.dto.ShopeeResolveRequestDto
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.data.worker.NoOpPreDownloadScheduler
import com.shofast.app.data.worker.PreDownloadScheduler
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

enum class BatchQuotaPreset {
    SAFE_3,
    HIGH_5,
    CUSTOM,
}

data class BatchUiState(
    val availableDevices: List<PairedDeviceSummary> = emptyList(),
    val currentDeviceId: String? = null,
    val selectedTargetDeviceId: String? = null,
    val rawBulkInput: String = "",
    val parseReport: BatchParseReport = BatchLineParser.parse(""),
    val quotaPreset: BatchQuotaPreset = BatchQuotaPreset.SAFE_3,
    val customQuotaInput: String = "4",
    val windowStart: LocalTime = LocalTime.of(9, 0),
    val windowEnd: LocalTime = LocalTime.of(17, 0),
    val minCooldownMinutes: Int = LocalRandomRescheduler.DEFAULT_MIN_COOLDOWN_MINUTES,
    val scheduleValidationError: String? = null,
    val globalKeywords: String = "",
    val isGeneratingPreview: Boolean = false,
    val previewProductName: String? = null,
    val previewCaptionText: String = "",
    val previewHashtags: List<String> = emptyList(),
    val isSubmittingBatch: Boolean = false,
    val isRetryingFailed: Boolean = false,
    val activeBatchJob: BatchJobDetailResponseDto? = null,
    val errorMessage: String? = null,
    val feedbackMessage: String? = null,
) {
    val effectiveDailyQuota: Int
        get() = when (quotaPreset) {
            BatchQuotaPreset.SAFE_3 -> 3
            BatchQuotaPreset.HIGH_5 -> 5
            BatchQuotaPreset.CUSTOM -> customQuotaInput.toIntOrNull() ?: 0
        }

    val isBatchRunning: Boolean
        get() = activeBatchJob?.status in setOf("pending", "processing")

    val canGeneratePreview: Boolean
        get() = parseReport.validLines.isNotEmpty() && !isGeneratingPreview

    val canSubmitBatch: Boolean
        get() = !isSubmittingBatch &&
            !isBatchRunning &&
            parseReport.canSubmit &&
            scheduleValidationError == null &&
            !selectedTargetDeviceId.isNullOrBlank() &&
            minCooldownMinutes >= LocalRandomRescheduler.MIN_ALLOWED_COOLDOWN_MINUTES
}

@HiltViewModel
class BatchViewModel @Inject constructor(
    private val apiClient: ShoFastApiClient,
    private val repository: ShoFastRepository,
    private val securePrefs: SecurePrefsManager,
    private val localRescheduler: LocalRandomRescheduler,
    private val preDownloadScheduler: PreDownloadScheduler,
) : ViewModel() {

    constructor(
        apiClient: ShoFastApiClient,
        repository: ShoFastRepository,
        securePrefs: SecurePrefsManager,
        localRescheduler: LocalRandomRescheduler,
    ) : this(
        apiClient = apiClient,
        repository = repository,
        securePrefs = securePrefs,
        localRescheduler = localRescheduler,
        preDownloadScheduler = NoOpPreDownloadScheduler,
    )

    private val _uiState = MutableStateFlow(
        BatchUiState(
            currentDeviceId = securePrefs.getDeviceId(),
            selectedTargetDeviceId = securePrefs.getDeviceId(),
        ),
    )
    val uiState: StateFlow<BatchUiState> = _uiState.asStateFlow()

    private var previewJob: Job? = null
    private var submitJob: Job? = null
    private var monitorJob: Job? = null
    private var sseJob: Job? = null

    internal var pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS
    internal var sseReconnectEnabled: Boolean = true

    init {
        observeAvailableDevices()
        refreshDevicesInBackground()
        revalidateSchedule()
    }

    private fun observeAvailableDevices() {
        viewModelScope.launch {
            repository.observeAvailableDevices().collect { devices ->
                val currentDevId = securePrefs.getDeviceId()
                _uiState.update { state ->
                    val resolvedSelection = state.selectedTargetDeviceId
                        ?.takeIf { selectedId ->
                            devices.isEmpty() || devices.any { it.id == selectedId }
                        }
                        ?: currentDevId
                        ?: devices.firstOrNull()?.id
                    state.copy(
                        availableDevices = devices,
                        currentDeviceId = currentDevId,
                        selectedTargetDeviceId = resolvedSelection,
                    )
                }
            }
        }
    }

    fun refreshDevicesInBackground() {
        if (!securePrefs.isPaired()) return
        viewModelScope.launch {
            try {
                repository.refreshDevicesFromServer()
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                // Keep offline cached devices
            }
        }
    }

    fun onSelectTargetDevice(deviceId: String) {
        _uiState.update { it.copy(selectedTargetDeviceId = deviceId, errorMessage = null) }
    }

    fun onBulkInputChanged(raw: String) {
        val report = BatchLineParser.parse(raw)
        _uiState.update {
            it.copy(
                rawBulkInput = raw,
                parseReport = report,
                errorMessage = null,
            )
        }
    }

    fun clearBulkInput() {
        onBulkInputChanged("")
    }

    fun fillSampleLinks() {
        onBulkInputChanged(BatchLineParser.SAMPLE_BATCH_TEXT)
        _uiState.update { it.copy(feedbackMessage = "3 sampel baris link berhasil diisi.") }
    }

    fun onSelectQuotaPreset(preset: BatchQuotaPreset) {
        _uiState.update { it.copy(quotaPreset = preset, errorMessage = null) }
        revalidateSchedule()
    }

    fun onCustomQuotaChanged(raw: String) {
        val digitsOnly = raw.filter { it.isDigit() }.take(2)
        _uiState.update {
            it.copy(
                quotaPreset = BatchQuotaPreset.CUSTOM,
                customQuotaInput = digitsOnly,
                errorMessage = null,
            )
        }
        revalidateSchedule()
    }

    fun onWindowStartSelected(hour: Int, minute: Int) {
        _uiState.update {
            it.copy(
                windowStart = LocalTime.of(hour.coerceIn(0, 23), minute.coerceIn(0, 59)),
                errorMessage = null,
            )
        }
        revalidateSchedule()
    }

    fun onWindowEndSelected(hour: Int, minute: Int) {
        _uiState.update {
            it.copy(
                windowEnd = LocalTime.of(hour.coerceIn(0, 23), minute.coerceIn(0, 59)),
                errorMessage = null,
            )
        }
        revalidateSchedule()
    }

    fun onGlobalKeywordsChanged(value: String) {
        _uiState.update { it.copy(globalKeywords = value.take(200)) }
    }

    /**
     * Per /grill-me decision:
     * Resolve line 1's first Shopee product URL via `/api/v1/shopee/resolve-product`,
     * then generate an example caption preview via `/api/v1/ai/generate-caption`.
     */
    fun generatePreviewCaption() {
        val firstValidLine = _uiState.value.parseReport.validLines.firstOrNull()
        val firstShopeeUrl = firstValidLine?.productUrls?.firstOrNull()
        if (firstValidLine == null || firstShopeeUrl.isNullOrBlank()) {
            _uiState.update {
                it.copy(errorMessage = "Masukkan minimal 1 baris valid (Link TikTok | Link Shopee) untuk pratinjau AI.")
            }
            return
        }

        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isGeneratingPreview = true,
                    errorMessage = null,
                )
            }
            try {
                val resolved = apiClient.resolveShopeeProduct(ShopeeResolveRequestDto(firstShopeeUrl))
                val aiRes = apiClient.generateAiCaption(
                    AiGenerateCaptionRequestDto(
                        keywords = _uiState.value.globalKeywords.trim().ifEmpty { null },
                        videoTitle = "Review ${resolved.productName}".take(300),
                        productNames = listOf(resolved.productName.take(200)),
                    ),
                )
                _uiState.update {
                    it.copy(
                        isGeneratingPreview = false,
                        previewProductName = resolved.productName,
                        previewCaptionText = aiRes.captionText,
                        previewHashtags = aiRes.hashtags.map { tag ->
                            val clean = tag.trim()
                            if (clean.startsWith("#")) clean else "#$clean"
                        },
                        feedbackMessage = "Pratinjau AI untuk Baris #${firstValidLine.lineNumber} siap.",
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: UnconfiguredServerException) {
                _uiState.update {
                    it.copy(
                        isGeneratingPreview = false,
                        errorMessage = ex.message ?: "Server belum dikonfigurasi.",
                    )
                }
            } catch (ex: ShoFastApiException) {
                _uiState.update {
                    it.copy(
                        isGeneratingPreview = false,
                        errorMessage = LogRedactor.redact(ex.message),
                    )
                }
            } catch (ex: Exception) {
                _uiState.update {
                    it.copy(
                        isGeneratingPreview = false,
                        errorMessage = LogRedactor.redact(
                            ex.message ?: "Gagal membuat pratinjau caption AI.",
                        ),
                    )
                }
            }
        }
    }

    fun submitBatchJob() {
        revalidateSchedule()
        val state = _uiState.value
        if (state.parseReport.exceedsMaxLines) {
            _uiState.update {
                it.copy(errorMessage = "Maksimal ${BatchLineParser.MAX_BATCH_LINES} baris per batch.")
            }
            return
        }
        if (state.parseReport.invalidLines.isNotEmpty()) {
            val firstErr = state.parseReport.invalidLines.first()
            _uiState.update {
                it.copy(errorMessage = "Perbaiki Baris ${firstErr.lineNumber}: ${firstErr.errorReason}")
            }
            return
        }
        if (state.parseReport.validLines.isEmpty()) {
            _uiState.update {
                it.copy(errorMessage = "Masukkan minimal 1 baris valid untuk diproses.")
            }
            return
        }
        if (state.scheduleValidationError != null) {
            _uiState.update { it.copy(errorMessage = state.scheduleValidationError) }
            return
        }
        val targetDeviceId = state.selectedTargetDeviceId?.takeIf { it.isNotBlank() }
        if (targetDeviceId == null) {
            _uiState.update {
                it.copy(errorMessage = "Perangkat belum terpairing. Lakukan pairing server terlebih dahulu.")
            }
            return
        }

        val enforcedCooldown = maxOf(
            state.minCooldownMinutes,
            LocalRandomRescheduler.MIN_ALLOWED_COOLDOWN_MINUTES,
        )
        val rawLines = state.parseReport.validLines.map { it.rawLine }

        submitJob?.cancel()
        submitJob = viewModelScope.launch {
            _uiState.update { it.copy(isSubmittingBatch = true, errorMessage = null) }
            try {
                val accepted = apiClient.createBatchJob(
                    BatchCreateRequestDto(
                        targetDeviceId = targetDeviceId,
                        rawLines = rawLines,
                        dailyQuota = state.effectiveDailyQuota,
                        windowStart = TIME_HHMM_FORMATTER.format(state.windowStart),
                        windowEnd = TIME_HHMM_FORMATTER.format(state.windowEnd),
                        minCooldownMinutes = enforcedCooldown,
                        globalKeywords = state.globalKeywords.trim().ifEmpty { null },
                    ),
                )
                val initialDetail = BatchJobDetailResponseDto(
                    id = accepted.id,
                    targetDeviceId = accepted.targetDeviceId,
                    totalItems = accepted.totalItems,
                    processedItems = accepted.processedItems,
                    succeededItems = accepted.succeededItems,
                    failedItems = accepted.failedItems,
                    status = accepted.status,
                    dailyQuota = accepted.dailyQuota,
                    windowStart = accepted.windowStart,
                    windowEnd = accepted.windowEnd,
                    minCooldownMinutes = accepted.minCooldownMinutes,
                    globalKeywords = accepted.globalKeywords,
                    createdAt = accepted.createdAt,
                    updatedAt = accepted.updatedAt,
                    items = emptyList(),
                )
                _uiState.update {
                    it.copy(
                        isSubmittingBatch = false,
                        activeBatchJob = initialDetail,
                        feedbackMessage = "Batch diterima (${accepted.totalItems} baris). Memantau progres...",
                    )
                }
                startMonitoringBatch(accepted.id)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: UnconfiguredServerException) {
                _uiState.update {
                    it.copy(
                        isSubmittingBatch = false,
                        errorMessage = ex.message ?: "Server belum dikonfigurasi.",
                    )
                }
            } catch (ex: ShoFastApiException) {
                _uiState.update {
                    it.copy(
                        isSubmittingBatch = false,
                        errorMessage = LogRedactor.redact(ex.message),
                    )
                }
            } catch (ex: Exception) {
                _uiState.update {
                    it.copy(
                        isSubmittingBatch = false,
                        errorMessage = LogRedactor.redact(ex.message ?: "Gagal mengirim batch ke server."),
                    )
                }
            }
        }
    }

    fun retryFailedLines() {
        val batchId = _uiState.value.activeBatchJob?.id ?: return
        if (_uiState.value.isBatchRunning || _uiState.value.isRetryingFailed) return

        viewModelScope.launch {
            _uiState.update { it.copy(isRetryingFailed = true, errorMessage = null) }
            try {
                val restarted = apiClient.retryFailedBatchLines(batchId)
                _uiState.update { state ->
                    val updated = state.activeBatchJob?.copy(
                        status = restarted.status,
                        processedItems = restarted.processedItems,
                        succeededItems = restarted.succeededItems,
                        failedItems = restarted.failedItems,
                        updatedAt = restarted.updatedAt,
                    )
                    state.copy(
                        isRetryingFailed = false,
                        activeBatchJob = updated,
                        feedbackMessage = "Mengulang baris batch yang gagal...",
                    )
                }
                startMonitoringBatch(batchId)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: ShoFastApiException) {
                _uiState.update {
                    it.copy(
                        isRetryingFailed = false,
                        errorMessage = LogRedactor.redact(ex.message),
                    )
                }
            } catch (ex: Exception) {
                _uiState.update {
                    it.copy(
                        isRetryingFailed = false,
                        errorMessage = LogRedactor.redact(ex.message ?: "Gagal mengulang baris batch."),
                    )
                }
            }
        }
    }

    private fun startMonitoringBatch(batchId: String) {
        monitorJob?.cancel()
        sseJob?.cancel()
        val terminalHandled = AtomicBoolean(false)

        suspend fun onBatchDetailFetched(detail: BatchJobDetailResponseDto) {
            if (detail.status !in ACTIVE_BATCH_STATUSES) {
                if (terminalHandled.compareAndSet(false, true)) {
                    runCatching { repository.refreshQueueFromServer() }
                    preDownloadScheduler.enqueueImmediateSyncAndPreDownload(reason = "batch_completed")
                    applyBatchDetail(detail)
                    sseJob?.cancel()
                    monitorJob?.cancel()
                }
            } else if (!terminalHandled.get()) {
                applyBatchDetail(detail)
            }
        }

        // SSE listener accelerates batch detail refresh immediately when backend emits `batch.progress`
        sseJob = viewModelScope.launch {
            try {
                apiClient.streamEvents(reconnect = sseReconnectEnabled).collect { frame ->
                    if (frame.event == "batch.progress" && frame.data.contains(batchId)) {
                        try {
                            val detail = apiClient.getBatchJob(batchId)
                            onBatchDetailFetched(detail)
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (_: Exception) {
                            // Polling loop below guarantees convergence
                        }
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                // Polling loop below guarantees convergence even without SSE
            }
        }

        monitorJob = viewModelScope.launch {
            while (isActive && !terminalHandled.get()) {
                try {
                    val detail = apiClient.getBatchJob(batchId)
                    onBatchDetailFetched(detail)
                    if (terminalHandled.get()) break
                } catch (ex: CancellationException) {
                    throw ex
                } catch (_: Exception) {
                    // Keep polling silently on transient disconnect
                }
                delay(pollIntervalMs)
            }
        }
    }

    private fun applyBatchDetail(detail: BatchJobDetailResponseDto) {
        _uiState.update { it.copy(activeBatchJob = detail) }
    }

    fun resetForm() {
        previewJob?.cancel()
        submitJob?.cancel()
        monitorJob?.cancel()
        sseJob?.cancel()
        val devices = _uiState.value.availableDevices
        val currentDevId = securePrefs.getDeviceId()
        _uiState.value = BatchUiState(
            availableDevices = devices,
            currentDeviceId = currentDevId,
            selectedTargetDeviceId = currentDevId ?: devices.firstOrNull()?.id,
            feedbackMessage = "Form Batch direset.",
        )
        revalidateSchedule()
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun clearFeedback() {
        _uiState.update { it.copy(feedbackMessage = null) }
    }

    private fun revalidateSchedule() {
        val state = _uiState.value
        val quota = state.effectiveDailyQuota
        val err = when {
            quota !in 1..MAX_DAILY_QUOTA -> "Target harian harus antara 1 hingga $MAX_DAILY_QUOTA video/hari."
            else -> try {
                localRescheduler.validateWindowParameters(
                    dailyQuota = quota,
                    windowStart = state.windowStart,
                    windowEnd = state.windowEnd,
                    minCooldownMinutes = maxOf(
                        state.minCooldownMinutes,
                        LocalRandomRescheduler.MIN_ALLOWED_COOLDOWN_MINUTES,
                    ),
                )
                null
            } catch (ex: IllegalArgumentException) {
                ex.message ?: "Rentang jam aktif tidak layak untuk target harian & cooldown 45 menit."
            }
        }
        _uiState.update { it.copy(scheduleValidationError = err) }
    }

    companion object {
        const val MAX_DAILY_QUOTA = 30
        private val ACTIVE_BATCH_STATUSES = setOf("pending", "processing")
        private const val DEFAULT_POLL_INTERVAL_MS = 2_000L
        private val TIME_HHMM_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    }
}
