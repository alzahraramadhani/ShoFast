package com.shofast.app.ui.studio

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.shofast.app.data.remote.ShoFastApiClient
import com.shofast.app.data.remote.ShoFastApiException
import com.shofast.app.data.remote.UnconfiguredServerException
import com.shofast.app.data.remote.dto.AiGenerateCaptionRequestDto
import com.shofast.app.data.remote.dto.TikTokFetchRequestDto
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.data.security.SecurePrefsManager
import com.shofast.app.ui.common.ClientUrlValidationResult
import com.shofast.app.ui.common.ClientUrlValidator
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class StudioViewModel @Inject constructor(
    private val apiClient: ShoFastApiClient,
    private val securePrefs: SecurePrefsManager,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        StudioUiState(serverBaseUrl = securePrefs.getServerBaseUrl()),
    )
    val uiState: StateFlow<StudioUiState> = _uiState.asStateFlow()

    private var fetchJob: Job? = null
    private var captionJob: Job? = null

    fun onTikTokUrlChanged(rawUrl: String) {
        _uiState.update { state ->
            val urlChangedAfterFetch = state.fetchedVideo != null &&
                rawUrl.trim() != state.tiktokUrl.trim()
            state.copy(
                tiktokUrl = rawUrl,
                tiktokUrlError = null,
                errorMessage = null,
                needsVideoRefetch = state.needsVideoRefetch || urlChangedAfterFetch,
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
                val targetDeviceId = targetDeviceIdOverride ?: securePrefs.getDeviceId()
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
                        productNames = current.products.take(6).map { it.productName.take(200) },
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

    /**
     * Temporary seam for Part A tests and Part B Step 3 product picker.
     */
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

    fun resetForm() {
        fetchJob?.cancel()
        captionJob?.cancel()
        _uiState.value = StudioUiState(
            serverBaseUrl = securePrefs.getServerBaseUrl(),
            feedbackMessage = "Form Studio berhasil direset.",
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
