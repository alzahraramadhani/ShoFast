package com.shofast.app.ui.studio

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.shofast.app.ui.common.ShoFastFormatters
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens
import com.shofast.app.ui.theme.ShoFastTheme
import java.io.File

@Composable
fun StudioScreen(
    modifier: Modifier = Modifier,
    viewModel: StudioViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val clipboardManager = LocalClipboardManager.current
    val snackbarHostState = remember { SnackbarHostState() }
    var showAddTagDialog by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(state.feedbackMessage) {
        val msg = state.feedbackMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg, duration = SnackbarDuration.Short)
        viewModel.clearFeedback()
    }

    LaunchedEffect(state.errorMessage) {
        val err = state.errorMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(err, duration = SnackbarDuration.Long)
        viewModel.clearError()
    }

    Box(modifier = modifier.fillMaxSize()) {
        StudioScreenPartAContent(
            state = state,
            onResetForm = viewModel::resetForm,
            onTikTokUrlChanged = viewModel::onTikTokUrlChanged,
            onPasteTikTokUrl = {
                val clipText = runCatching { clipboardManager.getText()?.text }.getOrNull()
                viewModel.onPasteTikTokUrl(clipText)
            },
            onFetchTikTok = { viewModel.fetchTikTokVideo() },
            onOpenVideoPreview = viewModel::openVideoPreview,
            onKeywordsChanged = viewModel::onKeywordsChanged,
            onGenerateCaption = viewModel::generateCaption,
            onCaptionChanged = viewModel::onCaptionTextChanged,
            onCopyCaption = {
                val text = state.fullCaptionForClipboard
                if (text.isNotBlank()) {
                    clipboardManager.setText(AnnotatedString(text))
                    viewModel.notifyCaptionCopied()
                }
            },
            onRemoveHashtag = viewModel::removeHashtag,
            onOpenAddHashtag = { showAddTagDialog = true },
        )

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) { data ->
            Snackbar(
                snackbarData = data,
                containerColor = ShoFastColors.NavDarkPill,
                contentColor = ShoFastColors.SurfaceWhite,
                shape = ShoFastShapeTokens.Input,
            )
        }
    }

    if (state.showVideoPreviewModal && state.fetchedVideo != null) {
        VideoPreviewModal(
            video = state.fetchedVideo!!,
            serverBaseUrl = state.serverBaseUrl,
            onDismiss = viewModel::closeVideoPreview,
        )
    }

    if (showAddTagDialog) {
        AddHashtagDialog(
            onDismiss = { showAddTagDialog = false },
            onAddTag = { raw ->
                viewModel.addHashtag(raw)
                showAddTagDialog = false
            },
        )
    }
}

@Composable
internal fun StudioScreenPartAContent(
    state: StudioUiState,
    onResetForm: () -> Unit,
    onTikTokUrlChanged: (String) -> Unit,
    onPasteTikTokUrl: () -> Unit,
    onFetchTikTok: () -> Unit,
    onOpenVideoPreview: () -> Unit,
    onKeywordsChanged: (String) -> Unit,
    onGenerateCaption: () -> Unit,
    onCaptionChanged: (String) -> Unit,
    onCopyCaption: () -> Unit,
    onRemoveHashtag: (String) -> Unit,
    onOpenAddHashtag: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(ShoFastColors.BackgroundCream),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Header: Content Studio + Reset Form pill
        item(key = "studio_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (state.isEditMode) "Edit Post Studio" else "Content Studio",
                        style = MaterialTheme.typography.headlineMedium,
                        color = ShoFastColors.TextPrimary,
                    )
                    Text(
                        text = "Buat Postingan Satuan Otomatis",
                        style = MaterialTheme.typography.bodyMedium,
                        color = ShoFastColors.TextSecondary,
                    )
                }
                Row(
                    modifier = Modifier
                        .clip(ShoFastShapeTokens.Pill)
                        .background(ShoFastColors.ShoFastRedSoft)
                        .clickable(onClick = onResetForm)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        tint = ShoFastColors.ShoFastRed,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "Reset Form",
                        style = MaterialTheme.typography.labelMedium,
                        color = ShoFastColors.ShoFastRed,
                    )
                }
            }
        }

        // Step 1: Sumber Video TikTok
        item(key = "step_1_tiktok") {
            TikTokSourceStepCard(
                tiktokUrl = state.tiktokUrl,
                tiktokUrlError = state.tiktokUrlError,
                isFetching = state.isFetchingVideo,
                needsRefetch = state.needsVideoRefetch,
                fetchedVideo = state.fetchedVideo,
                serverBaseUrl = state.serverBaseUrl,
                onUrlChanged = onTikTokUrlChanged,
                onPasteClick = onPasteTikTokUrl,
                onFetchClick = onFetchTikTok,
                onOpenPreview = onOpenVideoPreview,
            )
        }

        // Step 2: Caption & Hashtag
        item(key = "step_2_caption") {
            CaptionHashtagStepCard(
                keywords = state.keywords,
                captionText = state.captionText,
                hashtags = state.hashtags,
                isGenerating = state.isGeneratingCaption,
                canGenerate = state.canGenerateCaption,
                hasVideoTitle = state.hasValidVideoTitle,
                hasProducts = state.products.isNotEmpty(),
                onKeywordsChanged = onKeywordsChanged,
                onGenerateClick = onGenerateCaption,
                onCaptionChanged = onCaptionChanged,
                onCopyClick = onCopyCaption,
                onRemoveHashtag = onRemoveHashtag,
                onAddHashtagClick = onOpenAddHashtag,
            )
        }

        item(key = "bottom_spacer") {
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
internal fun StepBadge(number: Int) {
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(CircleShape)
            .background(ShoFastColors.ShoFastRedSoft),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = number.toString(),
            style = MaterialTheme.typography.labelLarge,
            color = ShoFastColors.ShoFastRed,
        )
    }
}

@Composable
internal fun TikTokSourceStepCard(
    tiktokUrl: String,
    tiktokUrlError: String?,
    isFetching: Boolean,
    needsRefetch: Boolean,
    fetchedVideo: FetchedTikTokVideo?,
    serverBaseUrl: String?,
    onUrlChanged: (String) -> Unit,
    onPasteClick: () -> Unit,
    onFetchClick: () -> Unit,
    onOpenPreview: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ShoFastShapeTokens.Card,
        color = ShoFastColors.SurfaceWhite,
        border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
        shadowElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StepBadge(number = 1)
                Column {
                    Text(
                        text = "Sumber Video TikTok",
                        style = MaterialTheme.typography.titleMedium,
                        color = ShoFastColors.TextPrimary,
                    )
                    Text(
                        text = "Unduh bersih tanpa watermark & bersihkan sidik jari media",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextSecondary,
                    )
                }
            }

            OutlinedTextField(
                value = tiktokUrl,
                onValueChange = onUrlChanged,
                placeholder = {
                    Text(
                        text = "https://vt.tiktok.com/... atau tiktok.com/@user/video/...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = ShoFastColors.TextMuted,
                    )
                },
                trailingIcon = {
                    IconButton(onClick = onPasteClick) {
                        Icon(
                            imageVector = Icons.Rounded.ContentPaste,
                            contentDescription = "Tempel tautan TikTok",
                            tint = ShoFastColors.ShoFastRed,
                        )
                    }
                },
                singleLine = true,
                isError = tiktokUrlError != null,
                shape = ShoFastShapeTokens.Input,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = ShoFastColors.InputBackground,
                    unfocusedContainerColor = ShoFastColors.InputBackground,
                    focusedBorderColor = ShoFastColors.ShoFastRed,
                    unfocusedBorderColor = ShoFastColors.BorderSubtle,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            if (tiktokUrlError != null) {
                Text(
                    text = tiktokUrlError,
                    style = MaterialTheme.typography.labelSmall,
                    color = ShoFastColors.ShoFastRedBatchAccent,
                )
            } else if (needsRefetch) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ShoFastShapeTokens.Input)
                        .background(ShoFastColors.ShoFastRedSoft)
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = ShoFastColors.ShoFastRed,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "URL TikTok diubah — tekan Fetch Video ulang untuk memproses video baru.",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.ShoFastRed,
                    )
                }
            }

            Button(
                onClick = onFetchClick,
                enabled = !isFetching,
                shape = ShoFastShapeTokens.CtaButton,
                colors = ButtonDefaults.buttonColors(
                    containerColor = ShoFastColors.ShoFastRed,
                    contentColor = ShoFastColors.SurfaceWhite,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
            ) {
                if (isFetching) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = ShoFastColors.SurfaceWhite,
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "Memproses Clean HD...",
                        style = MaterialTheme.typography.labelLarge,
                    )
                } else {
                    Text(
                        text = "Fetch Video (Tanpa Watermark)",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }

            if (fetchedVideo != null) {
                CleanHdPreviewCard(
                    video = fetchedVideo,
                    serverBaseUrl = serverBaseUrl,
                    onOpenPreview = onOpenPreview,
                )
            }
        }
    }
}

@Composable
internal fun CleanHdPreviewCard(
    video: FetchedTikTokVideo,
    serverBaseUrl: String?,
    onOpenPreview: () -> Unit,
) {
    val context = LocalContext.current
    val localThumb = video.localThumbnailPath?.takeIf { it.isNotBlank() }?.let { File(it) }
    val thumbModel: Any? = when {
        localThumb != null && localThumb.exists() -> localThumb
        else -> ShoFastFormatters.resolveMediaUrl(video.thumbnailUrl, serverBaseUrl)
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (video.isDuplicateWarning) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(ShoFastShapeTokens.Input)
                    .background(ShoFastColors.ShoFastRedSoft)
                    .padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = ShoFastColors.ShoFastRed,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = "Peringatan Duplikat: Video ini pernah diunggah pada perangkat target.",
                    style = MaterialTheme.typography.labelSmall,
                    color = ShoFastColors.ShoFastRed,
                )
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = ShoFastShapeTokens.Input,
            color = ShoFastColors.BackgroundCream,
            border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Local/cached thumbnail with Play overlay
                Box(
                    modifier = Modifier
                        .size(width = 78.dp, height = 104.dp)
                        .clip(ShoFastShapeTokens.Input)
                        .background(ShoFastColors.InputBackground)
                        .clickable(onClick = onOpenPreview),
                    contentAlignment = Alignment.Center,
                ) {
                    if (thumbModel != null) {
                        AsyncImage(
                            model = ImageRequest.Builder(context)
                                .data(thumbModel)
                                .diskCachePolicy(CachePolicy.ENABLED)
                                .memoryCachePolicy(CachePolicy.ENABLED)
                                .crossfade(true)
                                .build(),
                            contentDescription = video.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.VideoLibrary,
                            contentDescription = null,
                            tint = ShoFastColors.TextMuted,
                            modifier = Modifier.size(28.dp),
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(ShoFastColors.NavDarkPill.copy(alpha = 0.72f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = "Putar pratinjau",
                            tint = ShoFastColors.SurfaceWhite,
                            modifier = Modifier.size(20.dp),
                        )
                    }

                    if (video.durationSec > 0) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(5.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(ShoFastColors.NavDarkPill.copy(alpha = 0.78f))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        ) {
                            Text(
                                text = ShoFastFormatters.formatDuration(video.durationSec),
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = ShoFastColors.SurfaceWhite,
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .clip(ShoFastShapeTokens.Pill)
                            .background(ShoFastColors.StatusGreenBg)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = ShoFastColors.StatusGreen,
                            modifier = Modifier.size(12.dp),
                        )
                        Text(
                            text = "Watermark Removed (Clean HD)",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = ShoFastColors.StatusGreen,
                        )
                    }

                    Text(
                        text = video.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = ShoFastColors.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    Text(
                        text = buildString {
                            if (video.author.isNotBlank()) {
                                append(if (video.author.startsWith("@")) video.author else "@${video.author}")
                                append(" • ")
                            }
                            append(ShoFastFormatters.formatFileSizeMb(video.sizeBytes))
                            if (video.resolution.isNotBlank()) {
                                append(" • ")
                                append(video.resolution)
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DownloadDone,
                                contentDescription = null,
                                tint = ShoFastColors.StatusGreen,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = "Siap Unduh",
                                style = MaterialTheme.typography.labelSmall,
                                color = ShoFastColors.StatusGreen,
                            )
                        }

                        Text(
                            text = "Pratinjau Full ›",
                            style = MaterialTheme.typography.labelMedium,
                            color = ShoFastColors.ShoFastRed,
                            modifier = Modifier.clickable(onClick = onOpenPreview),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CaptionHashtagStepCard(
    keywords: String,
    captionText: String,
    hashtags: List<String>,
    isGenerating: Boolean,
    canGenerate: Boolean,
    hasVideoTitle: Boolean,
    hasProducts: Boolean,
    onKeywordsChanged: (String) -> Unit,
    onGenerateClick: () -> Unit,
    onCaptionChanged: (String) -> Unit,
    onCopyClick: () -> Unit,
    onRemoveHashtag: (String) -> Unit,
    onAddHashtagClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ShoFastShapeTokens.Card,
        color = ShoFastColors.SurfaceWhite,
        border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
        shadowElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StepBadge(number = 2)
                Column {
                    Text(
                        text = "Caption & Hashtag",
                        style = MaterialTheme.typography.titleMedium,
                        color = ShoFastColors.TextPrimary,
                    )
                    Text(
                        text = "AI copywriting unik bergaya racun Shopee Video",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextSecondary,
                    )
                }
            }

            OutlinedTextField(
                value = keywords,
                onValueChange = onKeywordsChanged,
                label = { Text("Masukkan Kata Kunci (Opsional)") },
                placeholder = {
                    Text(
                        text = "Contoh: Serum Jerawat, Ampuh 7 Hari, Hemat 50%",
                        style = MaterialTheme.typography.bodyMedium,
                        color = ShoFastColors.TextMuted,
                    )
                },
                singleLine = true,
                shape = ShoFastShapeTokens.Input,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = ShoFastColors.InputBackground,
                    unfocusedContainerColor = ShoFastColors.InputBackground,
                    focusedBorderColor = ShoFastColors.ShoFastRed,
                    unfocusedBorderColor = ShoFastColors.BorderSubtle,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = onGenerateClick,
                enabled = canGenerate,
                shape = ShoFastShapeTokens.CtaButton,
                colors = ButtonDefaults.buttonColors(
                    containerColor = ShoFastColors.NavDarkPill,
                    contentColor = ShoFastColors.SurfaceWhite,
                    disabledContainerColor = ShoFastColors.NavDarkPill.copy(alpha = 0.35f),
                    disabledContentColor = ShoFastColors.SurfaceWhite.copy(alpha = 0.8f),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
            ) {
                if (isGenerating) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = ShoFastColors.SurfaceWhite,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Menghasilkan Caption AI...", style = MaterialTheme.typography.labelLarge)
                } else {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Generate Caption & Hashtag", style = MaterialTheme.typography.labelLarge)
                }
            }

            // Inline hint per /grill-me requirement: require >= 1 Shopee product before AI Caption
            if (!hasVideoTitle || !hasProducts) {
                val hintText = when {
                    !hasVideoTitle && !hasProducts -> {
                        "Fetch video TikTok & tambahkan minimal 1 produk Shopee pada Langkah 3 untuk mengaktifkan Generate Caption AI."
                    }

                    !hasProducts -> {
                        "Tambahkan minimal 1 produk Shopee pada Langkah 3 untuk mengaktifkan Generate Caption AI."
                    }

                    else -> {
                        "Ambil video TikTok di Langkah 1 terlebih dahulu untuk mengaktifkan Generate Caption AI."
                    }
                }
                Text(
                    text = hintText,
                    style = MaterialTheme.typography.labelSmall,
                    color = ShoFastColors.TextSecondary,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Pratinjau Caption (Dapat Diedit)",
                    style = MaterialTheme.typography.labelMedium,
                    color = ShoFastColors.TextSecondary,
                )
                Row(
                    modifier = Modifier
                        .clip(ShoFastShapeTokens.Pill)
                        .background(ShoFastColors.InputBackground)
                        .clickable(enabled = captionText.isNotBlank() || hashtags.isNotEmpty(), onClick = onCopyClick)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        tint = ShoFastColors.TextPrimary,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = "Salin",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextPrimary,
                    )
                }
            }

            OutlinedTextField(
                value = captionText,
                onValueChange = onCaptionChanged,
                placeholder = {
                    Text(
                        text = "Tulis manual atau generate caption AI dengan hook kuat & CTA keranjang oranye...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = ShoFastColors.TextMuted,
                    )
                },
                minLines = 3,
                maxLines = 6,
                shape = ShoFastShapeTokens.Input,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = ShoFastColors.InputBackground,
                    unfocusedContainerColor = ShoFastColors.InputBackground,
                    focusedBorderColor = ShoFastColors.ShoFastRed,
                    unfocusedBorderColor = ShoFastColors.BorderSubtle,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            // Hashtag Chips + "+ Tambah Tag"
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                hashtags.forEach { tag ->
                    Row(
                        modifier = Modifier
                            .clip(ShoFastShapeTokens.Pill)
                            .background(ShoFastColors.ShoFastRedSoft)
                            .padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = tag,
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.ShoFastRed,
                        )
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Hapus $tag",
                            tint = ShoFastColors.ShoFastRed,
                            modifier = Modifier
                                .size(14.dp)
                                .clickable { onRemoveHashtag(tag) },
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .clip(ShoFastShapeTokens.Pill)
                        .background(ShoFastColors.InputBackground)
                        .clickable(onClick = onAddHashtagClick)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = null,
                        tint = ShoFastColors.TextPrimary,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = "Tambah Tag",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextPrimary,
                    )
                }
            }
        }
    }
}

@Composable
internal fun AddHashtagDialog(
    onDismiss: () -> Unit,
    onAddTag: (String) -> Unit,
) {
    var input by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShoFastColors.SurfaceWhite,
        title = {
            Text(
                text = "Tambah Hashtag",
                style = MaterialTheme.typography.titleMedium,
                color = ShoFastColors.TextPrimary,
            )
        },
        text = {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it.take(40) },
                placeholder = { Text("Contoh: RacunShopee") },
                singleLine = true,
                shape = ShoFastShapeTokens.Input,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = ShoFastColors.InputBackground,
                    unfocusedContainerColor = ShoFastColors.InputBackground,
                    focusedBorderColor = ShoFastColors.ShoFastRed,
                    unfocusedBorderColor = ShoFastColors.BorderSubtle,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Button(
                onClick = { onAddTag(input) },
                enabled = input.isNotBlank(),
                shape = ShoFastShapeTokens.CtaButton,
                colors = ButtonDefaults.buttonColors(
                    containerColor = ShoFastColors.ShoFastRed,
                    contentColor = ShoFastColors.SurfaceWhite,
                ),
            ) {
                Text("Tambah")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Batal", color = ShoFastColors.TextSecondary)
            }
        },
    )
}

@Preview(showBackground = true)
@Composable
private fun StudioScreenPartAPreview() {
    ShoFastTheme {
        StudioScreenPartAContent(
            state = StudioUiState(
                tiktokUrl = "https://vt.tiktok.com/ZS2sample/",
                fetchedVideo = FetchedTikTokVideo(
                    taskId = "sf_0123456789abcdef0123456789abcdef",
                    tiktokVideoId = "7340000111",
                    author = "@racunshopee_id",
                    title = "Serum Jerawat Ampuh 7 Hari Kulit Glowing",
                    durationSec = 42,
                    sizeBytes = 12_800_000L,
                    resolution = "1080p MP4",
                    isDuplicateWarning = false,
                    thumbnailUrl = null,
                    downloadUrl = null,
                    fileHashSha256 = "abc123",
                ),
                captionText = "Nyesel baru tahu serum ini! Cek keranjang oranye sekarang sebelum habis!",
                hashtags = listOf("#RacunShopee", "#ShopeeVideo", "#SkincareViral"),
            ),
            onResetForm = {},
            onTikTokUrlChanged = {},
            onPasteTikTokUrl = {},
            onFetchTikTok = {},
            onOpenVideoPreview = {},
            onKeywordsChanged = {},
            onGenerateCaption = {},
            onCaptionChanged = {},
            onCopyCaption = {},
            onRemoveHashtag = {},
            onOpenAddHashtag = {},
        )
    }
}
