package com.shofast.app.ui.studio

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.data.local.QueueItemWithProducts
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.remote.ShoFastApiException
import com.shofast.app.data.remote.UnconfiguredServerException
import com.shofast.app.data.remote.dto.AiGenerateCaptionRequestDto
import com.shofast.app.data.remote.dto.QueueItemUpdateRequestDto
import com.shofast.app.data.remote.dto.QueueProductInputDto
import com.shofast.app.data.remote.dto.ShopeeResolveRequestDto
import com.shofast.app.data.remote.dto.SingleQueueCreateRequestDto
import com.shofast.app.data.remote.dto.TikTokFetchRequestDto
import com.shofast.app.data.repository.ShoFastRepository
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.domain.autopilot.AutopilotActionBridge
import com.shofast.app.domain.autopilot.AutopilotLaunchResult
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import com.shofast.app.ui.common.ClientUrlValidationResult
import com.shofast.app.ui.common.ClientUrlValidator
import com.shofast.app.ui.navigation.ShoFastRoutes
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class StudioViewModel @Inject constructor(
    private val apiClient: ShoFastApiClient,
    private val repository: ShoFastRepository,
    private val securePrefs: SecurePrefsManager,
    private val autopilotActionBridge: AutopilotActionBridge,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val editQueueId: String? = savedStateHandle
        .get<String>(ShoFastRoutes.STUDIO_EDIT_ARG)
        ?.takeIf { it.isNotBlank() }

    private val _uiState = MutableStateFlow(
        StudioUiState(
            isEditMode = editQueueId != null,
            editingQueueId = editQueueId,
            currentDeviceId = securePrefs.getDeviceId(),
            selectedTargetDeviceId = securePrefs.getDeviceId(),
            serverBaseUrl = securePrefs.getServerBaseUrl(),
        ),
    )
    val uiState: StateFlow<StudioUiState> = _uiState.asStateFlow()

    private var fetchJob: Job? = null
    private var captionJob: Job? = null
    private var productResolveJob: Job? = null
    private var submitJob: Job? = null

    // Snapshot of original Edit Mode fields & last fetched URL to detect changes cleanly
    private var lastFetchedTiktokUrl: String? = null
    private var hasFreshFetchInEdit: Boolean = false
    private var originalEditTiktokUrl: String? = null
    private var originalEditBackendTaskId: String? = null
    private var originalEditLocalFilePath: String? = null
    private var originalEditLocalThumbPath: String? = null
    private var originalEditTargetDeviceId: String? = null
    private var originalEditScheduledAtUtc: String? = null

    init {
        observeAvailableDevices()
        refreshDevicesInBackground()
        if (editQueueId != null) {
            loadEditQueueItem(editQueueId)
        }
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
                // Offline-first: cached devices & current paired device remain selectable
            }
        }
    }

    private fun loadEditQueueItem(queueId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingEditItem = true, errorMessage = null) }
            try {
                val cached = repository.getQueueItemWithProducts(queueId)
                if (cached != null) {
                    applyEditItemToState(cached)
                }
                if (securePrefs.isPaired()) {
                    try {
                        val fresh = repository.fetchQueueItemDetail(queueId)
                        applyEditItemToState(fresh)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (_: Exception) {
                        if (cached == null) {
                            _uiState.update {
                                it.copy(
                                    isLoadingEditItem = false,
                                    errorMessage = "Gagal memuat detail antrean dari server.",
                                )
                            }
                            return@launch
                        }
                    }
                } else if (cached == null) {
                    _uiState.update {
                        it.copy(
                            isLoadingEditItem = false,
                            errorMessage = "Item antrean tidak ditemukan di cache lokal.",
                        )
                    }
                    return@launch
                }
                _uiState.update { it.copy(isLoadingEditItem = false) }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingEditItem = false,
                        errorMessage = LogRedactor.redact(ex.message ?: "Gagal memuat item edit."),
                    )
                }
            }
        }
    }

    private fun applyEditItemToState(data: QueueItemWithProducts) {
        val item = data.item
        lastFetchedTiktokUrl = item.tiktokUrl.trim()
        hasFreshFetchInEdit = false
        originalEditTiktokUrl = item.tiktokUrl
        originalEditBackendTaskId = item.backendTaskId
        originalEditLocalFilePath = item.localFilePath
        originalEditLocalThumbPath = item.localThumbnailPath
        originalEditTargetDeviceId = item.targetDeviceId
        originalEditScheduledAtUtc = CanonicalTimestamp.normalizeToUtc(item.scheduledAt)

        val scheduledWib = CanonicalTimestamp.parseToZoneOrNull(
            item.scheduledAt,
            LocalRandomRescheduler.WIB_ZONE,
        ) ?: StudioUiState.defaultScheduleWib()

        val video = FetchedTikTokVideo(
            taskId = item.backendTaskId ?: item.thumbnailTaskId ?: item.id,
            tiktokVideoId = item.tiktokVideoId,
            author = item.tiktokAuthor.orEmpty(),
            title = item.videoTitle,
            durationSec = item.videoDurationSec,
            sizeBytes = item.videoSizeBytes,
            resolution = "MP4 HD",
            isDuplicateWarning = false,
            thumbnailUrl = item.thumbnailUrl,
            downloadUrl = item.processedDownloadUrl,
            fileHashSha256 = item.fileHashSha256,
            localFilePath = item.localFilePath,
            localThumbnailPath = item.localThumbnailPath,
        )

        val products = data.sortedProducts.take(MAX_PRODUCTS).map { prod ->
            StudioProductItem(
                localKey = prod.id,
                shopeeUrl = prod.shopeeUrl,
                resolvedUrl = prod.resolvedUrl,
                shopId = prod.shopId,
                itemId = prod.itemId,
                productName = prod.productName,
                price = prod.price.takeIf { it > 0L },
                originalPrice = prod.originalPrice.takeIf { it > 0L },
                commissionRate = prod.commissionRate.takeIf { it > 0.0 },
                thumbnailUrl = prod.thumbnailUrl,
            )
        }

        _uiState.update {
            it.copy(
                isEditMode = true,
                editingQueueId = item.id,
                editingVersion = item.version,
                selectedTargetDeviceId = item.targetDeviceId,
                tiktokUrl = item.tiktokUrl,
                tiktokUrlError = null,
                fetchedVideo = video,
                needsVideoRefetch = false,
                captionText = item.captionText,
                hashtags = item.hashtags,
                products = products,
                scheduledAtWib = scheduledWib,
                // Per /grill-me decision: Edit Mode does not expose Posting Langsung toggle
                isImmediate = false,
                serverBaseUrl = securePrefs.getServerBaseUrl(),
            )
        }
    }

    fun onSelectTargetDevice(deviceId: String) {
        _uiState.update { it.copy(selectedTargetDeviceId = deviceId, errorMessage = null) }
    }

    fun onTikTokUrlChanged(rawUrl: String) {
        _uiState.update { state ->
            val trimmedNew = rawUrl.trim()
            val needsRefetch = state.fetchedVideo != null &&
                trimmedNew != lastFetchedTiktokUrl
            state.copy(
                tiktokUrl = rawUrl,
                tiktokUrlError = null,
                errorMessage = null,
                needsVideoRefetch = needsRefetch,
            )
        }
    }

    fun onPasteTikTokUrl(clipboardText: String?) {
        val cleaned = clipboardText?.trim().orEmpty()
        if (cleaned.isEmpty()) {
            _uiState.update {
                it.copy(feedbackMessage = "Clipboard kosong — salin tautan TikTok terlebih dahulu.")
            }
            return
        }
        onTikTokUrlChanged(cleaned)
        _uiState.update { it.copy(feedbackMessage = "Tautan TikTok ditempel dari clipboard.") }
    }

    fun fetchTikTokVideo(targetDeviceIdOverride: String? = null) {
        val rawUrl = _uiState.value.tiktokUrl
        val validation = ClientUrlValidator.validateTikTokUrl(rawUrl)
        if (validation is ClientUrlValidationResult.Invalid) {
            _uiState.update { it.copy(tiktokUrlError = validation.reason) }
            return
        }
        val validUrl = (validation as ClientUrlValidationResult.Valid).normalizedUrl

        fetchJob?.cancel()
        fetchJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    tiktokUrl = validUrl,
                    tiktokUrlError = null,
                    isFetchingVideo = true,
                    errorMessage = null,
                    serverBaseUrl = securePrefs.getServerBaseUrl(),
                )
            }
            try {
                val targetDeviceId = targetDeviceIdOverride
                    ?: _uiState.value.selectedTargetDeviceId
                    ?: securePrefs.getDeviceId()
                val res = apiClient.fetchTikTok(
                    TikTokFetchRequestDto(
                        tiktokUrl = validUrl,
                        targetDeviceId = targetDeviceId,
                    ),
                )
                val fetched = FetchedTikTokVideo(
                    taskId = res.taskId,
                    tiktokVideoId = res.tiktokVideoId,
                    author = res.author,
                    title = res.title,
                    durationSec = res.durationSec,
                    sizeBytes = res.sizeBytes,
                    resolution = res.resolution,
                    isDuplicateWarning = res.isDuplicateWarning,
                    thumbnailUrl = res.thumbnailUrl,
                    downloadUrl = res.downloadUrl,
                    fileHashSha256 = res.fileHashSha256,
                )
                lastFetchedTiktokUrl = validUrl
                if (_uiState.value.isEditMode) {
                    hasFreshFetchInEdit = true
                }
                _uiState.update {
                    it.copy(
                        isFetchingVideo = false,
                        fetchedVideo = fetched,
                        needsVideoRefetch = false,
                        feedbackMessage = if (res.isDuplicateWarning) {
                            "Video berhasil diambil (Peringatan: pernah dipakai di perangkat ini)."
                        } else {
                            "Video TikTok Clean HD berhasil diproses."
                        },
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: UnconfiguredServerException) {
                _uiState.update {
                    it.copy(
                        isFetchingVideo = false,
                        errorMessage = ex.message ?: "Server belum dikonfigurasi.",
                    )
                }
            } catch (ex: ShoFastApiException) {
                _uiState.update {
                    it.copy(
                        isFetchingVideo = false,
                        errorMessage = LogRedactor.redact(ex.message),
                    )
                }
            } catch (ex: Exception) {
                _uiState.update {
                    it.copy(
                        isFetchingVideo = false,
                        errorMessage = LogRedactor.redact(
                            ex.message ?: "Gagal mengambil video TikTok dari server.",
                        ),
                    )
                }
            }
        }
    }

    fun onKeywordsChanged(value: String) {
        _uiState.update { it.copy(keywords = value.take(200)) }
    }

    fun onCaptionTextChanged(value: String) {
        _uiState.update { it.copy(captionText = value.take(600)) }
    }

    fun generateCaption() {
        val current = _uiState.value
        val videoTitle = current.fetchedVideo?.title?.trim().orEmpty()
        if (videoTitle.isEmpty()) {
            _uiState.update {
                it.copy(errorMessage = "Ambil video TikTok di Langkah 1 terlebih dahulu.")
            }
            return
        }
        if (current.products.isEmpty()) {
            _uiState.update {
                it.copy(
                    errorMessage = "Tambahkan minimal 1 produk Shopee pada Langkah 3 sebelum generate caption AI.",
                )
            }
            return
        }

        captionJob?.cancel()
        captionJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isGeneratingCaption = true,
                    errorMessage = null,
                )
            }
            try {
                val res = apiClient.generateAiCaption(
                    AiGenerateCaptionRequestDto(
                        keywords = current.keywords.trim().ifEmpty { null },
                        videoTitle = videoTitle.take(300),
                        productNames = current.products.take(MAX_PRODUCTS).map { it.productName.take(200) },
                    ),
                )
                val normalizedTags = res.hashtags
                    .mapNotNull { normalizeHashtag(it) }
                    .distinctBy { it.lowercase() }
                    .take(MAX_HASHTAGS)
                _uiState.update {
                    it.copy(
                        isGeneratingCaption = false,
                        captionText = res.captionText.take(600),
                        hashtags = normalizedTags,
                        feedbackMessage = "Caption & ${normalizedTags.size} hashtag berhasil dibuat AI.",
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: UnconfiguredServerException) {
                _uiState.update {
                    it.copy(
                        isGeneratingCaption = false,
                        errorMessage = ex.message ?: "Server belum dikonfigurasi.",
                    )
                }
            } catch (ex: ShoFastApiException) {
                _uiState.update {
                    it.copy(
                        isGeneratingCaption = false,
                        errorMessage = LogRedactor.redact(ex.message),
                    )
                }
            } catch (ex: Exception) {
                _uiState.update {
                    it.copy(
                        isGeneratingCaption = false,
                        errorMessage = LogRedactor.redact(
                            ex.message ?: "Gagal membuat caption AI.",
                        ),
                    )
                }
            }
        }
    }

    fun addHashtag(rawTag: String): Boolean {
        val normalized = normalizeHashtag(rawTag) ?: return false
        var added = false
        _uiState.update { state ->
            val exists = state.hashtags.any { it.equals(normalized, ignoreCase = true) }
            if (exists || state.hashtags.size >= MAX_HASHTAGS) {
                state
            } else {
                added = true
                state.copy(hashtags = state.hashtags + normalized)
            }
        }
        return added
    }

    fun removeHashtag(tag: String) {
        _uiState.update { state ->
            state.copy(hashtags = state.hashtags.filterNot { it.equals(tag, ignoreCase = true) })
        }
    }

    fun resolveAndAddShopeeProduct(
        rawShopeeUrl: String,
        onAdded: () -> Unit = {},
    ) {
        val current = _uiState.value
        if (current.products.size >= MAX_PRODUCTS) {
            _uiState.update {
                it.copy(productSheetError = "Maksimal $MAX_PRODUCTS produk affiliate per video.")
            }
            return
        }

        val validation = ClientUrlValidator.validateShopeeUrl(rawShopeeUrl)
        if (validation is ClientUrlValidationResult.Invalid) {
            _uiState.update { it.copy(productSheetError = validation.reason) }
            return
        }
        val validUrl = (validation as ClientUrlValidationResult.Valid).normalizedUrl

        productResolveJob?.cancel()
        productResolveJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isResolvingProduct = true,
                    productSheetError = null,
                )
            }
            try {
                val resolved = apiClient.resolveShopeeProduct(ShopeeResolveRequestDto(validUrl))
                val isDuplicate = _uiState.value.products.any { existing ->
                    (!existing.shopId.isNullOrBlank() &&
                        existing.shopId == resolved.shopId &&
                        existing.itemId == resolved.itemId) ||
                        existing.shopeeUrl.equals(resolved.shopeeUrl, ignoreCase = true)
                }
                if (isDuplicate) {
                    _uiState.update {
                        it.copy(
                            isResolvingProduct = false,
                            productSheetError = "Produk ini sudah ada di keranjang video ini.",
                        )
                    }
                    return@launch
                }

                if (_uiState.value.products.size >= MAX_PRODUCTS) {
                    _uiState.update {
                        it.copy(
                            isResolvingProduct = false,
                            productSheetError = "Maksimal $MAX_PRODUCTS produk affiliate per video.",
                        )
                    }
                    return@launch
                }

                val item = StudioProductItem(
                    localKey = UUID.randomUUID().toString(),
                    shopeeUrl = resolved.shopeeUrl,
                    resolvedUrl = resolved.resolvedUrl,
                    shopId = resolved.shopId,
                    itemId = resolved.itemId,
                    productName = resolved.productName,
                    price = resolved.price,
                    originalPrice = resolved.originalPrice,
                    commissionRate = resolved.commissionRate,
                    thumbnailUrl = resolved.thumbnailUrl,
                )
                _uiState.update { state ->
                    state.copy(
                        isResolvingProduct = false,
                        productSheetError = null,
                        products = state.products + item,
                        feedbackMessage = "Produk '${item.productName.take(36)}' ditambahkan (${state.products.size + 1}/$MAX_PRODUCTS).",
                    )
                }
                onAdded()
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: UnconfiguredServerException) {
                _uiState.update {
                    it.copy(
                        isResolvingProduct = false,
                        productSheetError = ex.message ?: "Server belum dikonfigurasi.",
                    )
                }
            } catch (ex: ShoFastApiException) {
                _uiState.update {
                    it.copy(
                        isResolvingProduct = false,
                        productSheetError = LogRedactor.redact(ex.message),
                    )
                }
            } catch (ex: Exception) {
                _uiState.update {
                    it.copy(
                        isResolvingProduct = false,
                        productSheetError = LogRedactor.redact(
                            ex.message ?: "Gagal mengambil metadata produk Shopee.",
                        ),
                    )
                }
            }
        }
    }

    fun removeProduct(localKey: String) {
        _uiState.update { state ->
            state.copy(products = state.products.filterNot { it.localKey == localKey })
        }
    }

    fun clearProductSheetError() {
        _uiState.update { it.copy(productSheetError = null) }
    }

    fun onScheduleDateSelected(dateWib: LocalDate) {
        _uiState.update { state ->
            val time = state.scheduledAtWib.toLocalTime()
            state.copy(
                scheduledAtWib = ZonedDateTime.of(dateWib, time, LocalRandomRescheduler.WIB_ZONE),
                errorMessage = null,
            )
        }
    }

    fun onScheduleTimeSelected(hour: Int, minute: Int) {
        _uiState.update { state ->
            val date = state.scheduledAtWib.toLocalDate()
            val safeHour = hour.coerceIn(0, 23)
            val safeMinute = minute.coerceIn(0, 59)
            state.copy(
                scheduledAtWib = ZonedDateTime.of(
                    date,
                    LocalTime.of(safeHour, safeMinute, 0),
                    LocalRandomRescheduler.WIB_ZONE,
                ),
                errorMessage = null,
            )
        }
    }

    fun onImmediateToggled(enabled: Boolean) {
        _uiState.update { state ->
            // Edit Mode hides & locks Posting Langsung toggle per /grill-me decision
            if (state.isEditMode) {
                state.copy(isImmediate = false)
            } else {
                state.copy(isImmediate = enabled, errorMessage = null)
            }
        }
    }

    fun submitPost(context: Context) {
        val state = _uiState.value
        val video = state.fetchedVideo
        if (video == null) {
            _uiState.update { it.copy(errorMessage = "Fetch video TikTok terlebih dahulu di Langkah 1.") }
            return
        }
        if (state.needsVideoRefetch) {
            _uiState.update {
                it.copy(errorMessage = "URL TikTok diubah — tekan Fetch Video ulang sebelum menyimpan.")
            }
            return
        }
        if (state.products.isEmpty() || state.products.size > MAX_PRODUCTS) {
            _uiState.update {
                it.copy(errorMessage = "Wajib menyematkan 1 hingga $MAX_PRODUCTS produk affiliate Shopee.")
            }
            return
        }
        val targetDeviceId = state.selectedTargetDeviceId?.takeIf { it.isNotBlank() }
        if (targetDeviceId == null) {
            _uiState.update {
                it.copy(errorMessage = "Perangkat belum terpairing. Lakukan pairing server terlebih dahulu.")
            }
            return
        }

        val productInputs = state.products.map { prod ->
            QueueProductInputDto(
                shopeeUrl = prod.shopeeUrl,
                resolvedUrl = prod.resolvedUrl,
                shopId = prod.shopId,
                itemId = prod.itemId,
                productName = prod.productName,
                price = prod.price ?: 0L,
                originalPrice = prod.originalPrice ?: 0L,
                commissionRate = prod.commissionRate ?: 0.0,
                thumbnailUrl = prod.thumbnailUrl,
            )
        }

        submitJob?.cancel()
        submitJob = viewModelScope.launch {
            _uiState.update { it.copy(isSubmitting = true, errorMessage = null) }
            try {
                if (state.isEditMode && !state.editingQueueId.isNullOrBlank()) {
                    val queueId = state.editingQueueId
                    val newScheduledAtUtc = CanonicalTimestamp.formatUtc(state.scheduledAtWib.toInstant())
                    val urlChanged = originalEditTiktokUrl != null &&
                        state.tiktokUrl.trim() != originalEditTiktokUrl?.trim()
                    val taskChanged = hasFreshFetchInEdit ||
                        (originalEditBackendTaskId != null && video.taskId != originalEditBackendTaskId)
                    val targetDeviceChanged = originalEditTargetDeviceId != null &&
                        targetDeviceId != originalEditTargetDeviceId
                    val scheduleChanged = originalEditScheduledAtUtc != null &&
                        newScheduledAtUtc != originalEditScheduledAtUtc
                    val mediaInvalidated = urlChanged || taskChanged || targetDeviceChanged

                    val updateRequest = QueueItemUpdateRequestDto(
                        expectedVersion = state.editingVersion,
                        targetDeviceId = targetDeviceId,
                        tiktokUrl = state.tiktokUrl.trim(),
                        backendTaskId = if (taskChanged || urlChanged) video.taskId else null,
                        fileHashSha256 = if (taskChanged || urlChanged) video.fileHashSha256 else null,
                        videoTitle = video.title,
                        captionText = state.captionText.trim(),
                        hashtags = state.hashtags,
                        scheduledAt = newScheduledAtUtc,
                        products = productInputs,
                    )

                    val updated = repository.updateQueueItem(
                        queueId = queueId,
                        request = updateRequest,
                        clearLocalMedia = mediaInvalidated,
                    )

                    if (mediaInvalidated) {
                        autopilotActionBridge.cancelAlarmAndCleanupLocalFiles(
                            context = context,
                            queueId = queueId,
                            localFilePath = originalEditLocalFilePath,
                            localThumbnailPath = originalEditLocalThumbPath,
                        )
                    } else if (scheduleChanged) {
                        autopilotActionBridge.cancelScheduledAlarm(
                            context = context,
                            queueId = queueId,
                        )
                        val updatedInstant = CanonicalTimestamp.parseInstantOrNull(updated.item.scheduledAt)
                        val currentDeviceId = securePrefs.getDeviceId()
                        if (updatedInstant != null &&
                            !currentDeviceId.isNullOrBlank() &&
                            updated.item.targetDeviceId == currentDeviceId
                        ) {
                            autopilotActionBridge.scheduleExactAlarm(
                                queueId = updated.item.id,
                                triggerAtMillis = updatedInstant.toEpochMilli(),
                            )
                        }
                    }
                    autopilotActionBridge.triggerSyncAndPreDownload(
                        queueId = if (mediaInvalidated) updated.item.id else null,
                        reason = "studio_edit",
                    )

                    hasFreshFetchInEdit = false
                    originalEditTiktokUrl = updated.item.tiktokUrl
                    originalEditBackendTaskId = updated.item.backendTaskId
                    originalEditLocalFilePath = updated.item.localFilePath
                    originalEditLocalThumbPath = updated.item.localThumbnailPath
                    originalEditTargetDeviceId = updated.item.targetDeviceId
                    originalEditScheduledAtUtc = CanonicalTimestamp.normalizeToUtc(updated.item.scheduledAt)
                    lastFetchedTiktokUrl = updated.item.tiktokUrl.trim()

                    _uiState.update {
                        it.copy(
                            isSubmitting = false,
                            editingVersion = updated.item.version,
                            savedSuccessfully = true,
                            feedbackMessage = "Perubahan Video #${updated.item.sequenceNumber} berhasil disimpan.",
                        )
                    }
                } else {
                    val effectiveScheduledAt = if (state.isImmediate) {
                        CanonicalTimestamp.formatUtc(Instant.now())
                    } else {
                        CanonicalTimestamp.formatUtc(state.scheduledAtWib.toInstant())
                    }
                    val createRequest = SingleQueueCreateRequestDto(
                        targetDeviceId = targetDeviceId,
                        tiktokUrl = state.tiktokUrl.trim(),
                        tiktokVideoId = video.tiktokVideoId,
                        tiktokAuthor = video.author.ifBlank { null },
                        videoTitle = video.title,
                        videoDurationSec = video.durationSec,
                        videoSizeBytes = video.sizeBytes,
                        backendTaskId = video.taskId,
                        fileHashSha256 = video.fileHashSha256,
                        captionText = state.captionText.trim(),
                        hashtags = state.hashtags,
                        isImmediate = state.isImmediate,
                        scheduledAt = effectiveScheduledAt,
                        products = productInputs,
                    )

                    val created = repository.createSingleQueueItem(createRequest)
                    if (state.isImmediate) {
                        val launchResult = autopilotActionBridge.notifyImmediatePostPersisted(
                            context = context,
                            item = created.item,
                        )
                        val (dialogMsg, promptPerms) = when (launchResult) {
                            is AutopilotLaunchResult.MissingPermissions -> launchResult.message to true
                            is AutopilotLaunchResult.PendingLocalMedia -> launchResult.message to false
                            is AutopilotLaunchResult.ReadyStub -> launchResult.message to false
                            is AutopilotLaunchResult.WrongDevice -> launchResult.message to false
                        }
                        _uiState.update {
                            it.copy(
                                isSubmitting = false,
                                immediateStubDialogMessage = dialogMsg,
                                promptOpenPermissions = promptPerms,
                            )
                        }
                    } else {
                        autopilotActionBridge.triggerSyncAndPreDownload(
                            queueId = created.item.id,
                            reason = "studio_create",
                        )
                        _uiState.update {
                            it.copy(
                                isSubmitting = false,
                                savedSuccessfully = true,
                                feedbackMessage = "Video #${created.item.sequenceNumber} berhasil masuk antrean.",
                            )
                        }
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: UnconfiguredServerException) {
                _uiState.update {
                    it.copy(
                        isSubmitting = false,
                        errorMessage = ex.message ?: "Server belum dikonfigurasi.",
                    )
                }
            } catch (ex: ShoFastApiException) {
                val friendly = if (ex.statusCode == 409) {
                    "Data antrean berubah di server (konflik versi). Muat ulang sebelum menyimpan."
                } else {
                    LogRedactor.redact(ex.message)
                }
                _uiState.update {
                    it.copy(
                        isSubmitting = false,
                        errorMessage = friendly,
                    )
                }
            } catch (ex: Exception) {
                _uiState.update {
                    it.copy(
                        isSubmitting = false,
                        errorMessage = LogRedactor.redact(
                            ex.message ?: "Gagal menyimpan postingan ke server.",
                        ),
                    )
                }
            }
        }
    }

    fun dismissImmediateStubDialog(navigateToQueue: Boolean = true) {
        if (!_uiState.value.isEditMode) {
            // Post is already persisted on server + Room; always reset form to avoid accidental duplicate submit
            resetForm(showFeedback = false)
            if (navigateToQueue) {
                _uiState.update { it.copy(savedSuccessfully = true) }
            }
        } else {
            _uiState.update {
                it.copy(
                    immediateStubDialogMessage = null,
                    promptOpenPermissions = false,
                )
            }
        }
    }

    fun consumeSavedNavigationEvent() {
        _uiState.update { it.copy(savedSuccessfully = false) }
    }

    internal fun setProductsForState(products: List<StudioProductItem>) {
        _uiState.update { it.copy(products = products.take(MAX_PRODUCTS)) }
    }

    fun openVideoPreview() {
        if (_uiState.value.fetchedVideo != null) {
            _uiState.update { it.copy(showVideoPreviewModal = true) }
        }
    }

    fun closeVideoPreview() {
        _uiState.update { it.copy(showVideoPreviewModal = false) }
    }

    fun notifyCaptionCopied() {
        _uiState.update { it.copy(feedbackMessage = "Caption & hashtag disalin ke clipboard.") }
    }

    fun resetForm(showFeedback: Boolean = true) {
        fetchJob?.cancel()
        captionJob?.cancel()
        productResolveJob?.cancel()
        submitJob?.cancel()

        lastFetchedTiktokUrl = null
        hasFreshFetchInEdit = false
        originalEditTiktokUrl = null
        originalEditBackendTaskId = null
        originalEditLocalFilePath = null
        originalEditLocalThumbPath = null
        originalEditTargetDeviceId = null
        originalEditScheduledAtUtc = null

        val currentDevices = _uiState.value.availableDevices
        val currentDevId = securePrefs.getDeviceId()
        _uiState.value = StudioUiState(
            isEditMode = false,
            availableDevices = currentDevices,
            currentDeviceId = currentDevId,
            selectedTargetDeviceId = currentDevId ?: currentDevices.firstOrNull()?.id,
            serverBaseUrl = securePrefs.getServerBaseUrl(),
            feedbackMessage = if (showFeedback) "Form Studio berhasil direset." else null,
        )
    }

    fun clearFeedback() {
        _uiState.update { it.copy(feedbackMessage = null) }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    companion object {
        const val MAX_HASHTAGS = 12
        const val MAX_PRODUCTS = 6

        internal fun normalizeHashtag(raw: String): String? {
            val cleaned = raw.trim()
                .removePrefix("#")
                .replace(Regex("\\s+"), "")
                .replace(Regex("[^\\p{L}\\p{N}_]"), "")
            if (cleaned.isEmpty()) return null
            return "#${cleaned.take(36)}"
        }
    }
}
