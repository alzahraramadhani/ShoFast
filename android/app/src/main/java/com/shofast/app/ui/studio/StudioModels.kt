package com.shofast.app.ui.studio

data class FetchedTikTokVideo(
    val taskId: String,
    val tiktokVideoId: String?,
    val author: String,
    val title: String,
    val durationSec: Int,
    val sizeBytes: Long,
    val resolution: String,
    val isDuplicateWarning: Boolean,
    val thumbnailUrl: String?,
    val downloadUrl: String?,
    val fileHashSha256: String?,
    val localFilePath: String? = null,
    val localThumbnailPath: String? = null,
)

data class StudioProductItem(
    val localKey: String,
    val shopeeUrl: String,
    val resolvedUrl: String? = null,
    val shopId: String? = null,
    val itemId: String? = null,
    val productName: String,
    val price: Long? = null,
    val originalPrice: Long? = null,
    val commissionRate: Double? = null,
    val thumbnailUrl: String? = null,
)

data class StudioUiState(
    val isEditMode: Boolean = false,
    val editingQueueId: String? = null,
    val tiktokUrl: String = "",
    val tiktokUrlError: String? = null,
    val isFetchingVideo: Boolean = false,
    val fetchedVideo: FetchedTikTokVideo? = null,
    val needsVideoRefetch: Boolean = false,
    val keywords: String = "",
    val isGeneratingCaption: Boolean = false,
    val captionText: String = "",
    val hashtags: List<String> = emptyList(),
    val products: List<StudioProductItem> = emptyList(),
    val showVideoPreviewModal: Boolean = false,
    val serverBaseUrl: String? = null,
    val errorMessage: String? = null,
    val feedbackMessage: String? = null,
) {
    val hasValidVideoTitle: Boolean
        get() = !fetchedVideo?.title.isNullOrBlank()

    val canGenerateCaption: Boolean
        get() = products.isNotEmpty() && hasValidVideoTitle && !isGeneratingCaption

    val fullCaptionForClipboard: String
        get() = buildString {
            val cleanCaption = captionText.trim()
            if (cleanCaption.isNotEmpty()) {
                append(cleanCaption)
            }
            if (hashtags.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(hashtags.joinToString(" "))
            }
        }
}
