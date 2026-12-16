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
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.ShoppingBag
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.shofast.app.data.local.PairedDeviceSummary
import com.shofast.app.ui.common.ShoFastFormatters
import com.shofast.app.ui.components.TargetDevicePickerRow
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens
import com.shofast.app.ui.theme.ShoFastTheme
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StudioScreen(
    onOpenPermissionChecker: () -> Unit = {},
    onNavigateBack: (() -> Unit)? = null,
    onSavedNavigateToQueue: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: StudioViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val clipboardManager = LocalClipboardManager.current
    val snackbarHostState = remember { SnackbarHostState() }

    var showAddTagDialog by rememberSaveable { mutableStateOf(false) }
    var showAddProductSheet by rememberSaveable { mutableStateOf(false) }
    var showDatePicker by rememberSaveable { mutableStateOf(false) }
    var showTimePicker by rememberSaveable { mutableStateOf(false) }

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

    LaunchedEffect(state.savedSuccessfully) {
        if (state.savedSuccessfully) {
            viewModel.consumeSavedNavigationEvent()
            if (state.isEditMode && onNavigateBack != null) {
                onNavigateBack()
            } else {
                viewModel.resetForm(showFeedback = false)
                onSavedNavigateToQueue()
            }
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        StudioScreenContent(
            state = state,
            onNavigateBack = onNavigateBack,
            onResetForm = { viewModel.resetForm() },
            onSelectTargetDevice = viewModel::onSelectTargetDevice,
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
            onOpenAddProduct = {
                viewModel.clearProductSheetError()
                showAddProductSheet = true
            },
            onRemoveProduct = viewModel::removeProduct,
            onOpenDatePicker = { showDatePicker = true },
            onOpenTimePicker = { showTimePicker = true },
            onImmediateToggled = viewModel::onImmediateToggled,
            onSubmitPost = { viewModel.submitPost(context) },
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

    if (showAddProductSheet) {
        AddProductBottomSheet(
            currentCount = state.products.size,
            maxCount = StudioViewModel.MAX_PRODUCTS,
            isResolving = state.isResolvingProduct,
            errorMessage = state.productSheetError,
            onDismiss = { showAddProductSheet = false },
            onSubmitShopeeUrl = { rawUrl ->
                viewModel.resolveAndAddShopeeProduct(rawUrl) {
                    showAddProductSheet = false
                }
            },
        )
    }

    if (showDatePicker) {
        val initialDateMillis = remember(state.scheduledAtWib) {
            state.scheduledAtWib.toLocalDate()
                .atStartOfDay(ZoneOffset.UTC)
                .toInstant()
                .toEpochMilli()
        }
        val datePickerState = rememberDatePickerState(initialSelectedDateMillis = initialDateMillis)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { millis ->
                            val pickedDate = Instant.ofEpochMilli(millis)
                                .atZone(ZoneOffset.UTC)
                                .toLocalDate()
                            viewModel.onScheduleDateSelected(pickedDate)
                        }
                        showDatePicker = false
                    },
                ) {
                    Text("Pilih", color = ShoFastColors.ShoFastRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) {
                    Text("Batal", color = ShoFastColors.TextSecondary)
                }
            },
        ) {
            DatePicker(state = datePickerState)
        }
    }

    if (showTimePicker) {
        val timePickerState = rememberTimePickerState(
            initialHour = state.scheduledAtWib.hour,
            initialMinute = state.scheduledAtWib.minute,
            is24Hour = true,
        )
        AlertDialog(
            onDismissRequest = { showTimePicker = false },
            containerColor = ShoFastColors.SurfaceWhite,
            title = {
                Text(
                    text = "Pilih Jam Posting (WIB)",
                    style = MaterialTheme.typography.titleMedium,
                    color = ShoFastColors.TextPrimary,
                )
            },
            text = {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    TimePicker(state = timePickerState)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.onScheduleTimeSelected(timePickerState.hour, timePickerState.minute)
                        showTimePicker = false
                    },
                    shape = ShoFastShapeTokens.CtaButton,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ShoFastColors.ShoFastRed,
                        contentColor = ShoFastColors.SurfaceWhite,
                    ),
                ) {
                    Text("Simpan Jam")
                }
            },
            dismissButton = {
                TextButton(onClick = { showTimePicker = false }) {
                    Text("Batal", color = ShoFastColors.TextSecondary)
                }
            },
        )
    }

    if (!state.immediateStubDialogMessage.isNullOrBlank()) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissImmediateStubDialog(navigateToQueue = true) },
            containerColor = ShoFastColors.SurfaceWhite,
            title = {
                Text(
                    text = "Posting Langsung Disimpan",
                    style = MaterialTheme.typography.titleMedium,
                    color = ShoFastColors.TextPrimary,
                )
            },
            text = {
                Text(
                    text = state.immediateStubDialogMessage!!,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ShoFastColors.TextSecondary,
                )
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.dismissImmediateStubDialog(navigateToQueue = true) },
                    shape = ShoFastShapeTokens.CtaButton,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ShoFastColors.ShoFastRed,
                        contentColor = ShoFastColors.SurfaceWhite,
                    ),
                ) {
                    Text("Lihat Antrean")
                }
            },
            dismissButton = if (state.promptOpenPermissions) {
                {
                    TextButton(
                        onClick = {
                            viewModel.dismissImmediateStubDialog(navigateToQueue = false)
                            onOpenPermissionChecker()
                        },
                    ) {
                        Text("Cek Izin", color = ShoFastColors.ShoFastRed)
                    }
                }
            } else {
                null
            },
        )
    }
}

@Composable
internal fun StudioScreenContent(
    state: StudioUiState,
    onNavigateBack: (() -> Unit)?,
    onResetForm: () -> Unit,
    onSelectTargetDevice: (String) -> Unit,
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
    onOpenAddProduct: () -> Unit,
    onRemoveProduct: (String) -> Unit,
    onOpenDatePicker: () -> Unit,
    onOpenTimePicker: () -> Unit,
    onImmediateToggled: (Boolean) -> Unit,
    onSubmitPost: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(ShoFastColors.BackgroundCream),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Header: Content Studio + Reset Form pill (or Back arrow in Edit Mode)
        item(key = "studio_header") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (state.isEditMode && onNavigateBack != null) {
                            IconButton(
                                onClick = onNavigateBack,
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                    contentDescription = "Kembali",
                                    tint = ShoFastColors.TextPrimary,
                                )
                            }
                        }
                        Column {
                            Text(
                                text = if (state.isEditMode) "Edit Post Studio" else "Content Studio",
                                style = MaterialTheme.typography.headlineMedium,
                                color = ShoFastColors.TextPrimary,
                            )
                            Text(
                                text = if (state.isEditMode) {
                                    "Perbarui video, produk affiliate, atau jadwal WIB"
                                } else {
                                    "Buat Postingan Satuan Otomatis"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = ShoFastColors.TextSecondary,
                            )
                        }
                    }

                    if (!state.isEditMode) {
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

                // Target HP Picker (Samsung A53 / A54)
                TargetDevicePickerRow(
                    devices = state.availableDevices,
                    selectedDeviceId = state.selectedTargetDeviceId,
                    currentDeviceId = state.currentDeviceId,
                    onSelectDevice = onSelectTargetDevice,
                )
            }
        }

        if (state.isLoadingEditItem) {
            item(key = "edit_loading") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = ShoFastShapeTokens.Card,
                    color = ShoFastColors.SurfaceWhite,
                    border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
                ) {
                    Row(
                        modifier = Modifier.padding(20.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = ShoFastColors.ShoFastRed,
                        )
                        Text(
                            text = "Memuat data postingan...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = ShoFastColors.TextSecondary,
                        )
                    }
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

        // Step 3: Produk Affiliate (1-6 Produk)
        item(key = "step_3_products") {
            AffiliateProductsStepCard(
                products = state.products,
                canAddMore = state.canAddMoreProducts,
                onAddProductClick = onOpenAddProduct,
                onRemoveProduct = onRemoveProduct,
            )
        }

        // Step 4: Waktu Posting (WIB) + Toggle Posting Langsung (Create Mode only)
        item(key = "step_4_schedule") {
            PostingScheduleStepCard(
                isEditMode = state.isEditMode,
                scheduledAtWib = state.scheduledAtWib,
                isImmediate = state.isImmediate,
                onPickDate = onOpenDatePicker,
                onPickTime = onOpenTimePicker,
                onImmediateToggled = onImmediateToggled,
            )
        }

        // Primary Bottom CTA
        item(key = "submit_cta") {
            val ctaLabel = when {
                state.isEditMode -> "SIMPAN PERUBAHAN POST"
                state.isImmediate -> "POSTING SEKARANG"
                else -> "SIMPAN KE ANTREAN POSTING"
            }
            Button(
                onClick = onSubmitPost,
                enabled = state.canSubmit,
                shape = ShoFastShapeTokens.CtaButton,
                colors = ButtonDefaults.buttonColors(
                    containerColor = ShoFastColors.ShoFastRed,
                    contentColor = ShoFastColors.SurfaceWhite,
                    disabledContainerColor = ShoFastColors.ShoFastRed.copy(alpha = 0.4f),
                    disabledContentColor = ShoFastColors.SurfaceWhite.copy(alpha = 0.85f),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
            ) {
                if (state.isSubmitting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = ShoFastColors.SurfaceWhite,
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text("Menyimpan...", style = MaterialTheme.typography.labelLarge)
                } else {
                    Text(text = ctaLabel, style = MaterialTheme.typography.labelLarge)
                }
            }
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
                        text = "URL TikTok diubah — wajib tekan Fetch Video ulang sebelum menyimpan.",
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
    val resolvedRemoteThumb = ShoFastFormatters.resolveMediaUrl(video.thumbnailUrl, serverBaseUrl)
    val thumbModel: Any? = when {
        localThumb != null && localThumb.exists() -> localThumb
        else -> resolvedRemoteThumb
    }
    val thumbCacheKey = remember(video.taskId, resolvedRemoteThumb) {
        ShoFastFormatters.thumbnailCacheKey(video.taskId, resolvedRemoteThumb)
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
                                .apply {
                                    if (thumbCacheKey != null && thumbModel is String) {
                                        diskCacheKey(thumbCacheKey)
                                        memoryCacheKey(thumbCacheKey)
                                    }
                                }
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
internal fun AffiliateProductsStepCard(
    products: List<StudioProductItem>,
    canAddMore: Boolean,
    onAddProductClick: () -> Unit,
    onRemoveProduct: (String) -> Unit,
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
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    StepBadge(number = 3)
                    Column {
                        Text(
                            text = "Produk Affiliate",
                            style = MaterialTheme.typography.titleMedium,
                            color = ShoFastColors.TextPrimary,
                        )
                        Text(
                            text = "Sematkan 1 hingga 6 keranjang produk Shopee",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.TextSecondary,
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .clip(ShoFastShapeTokens.Pill)
                        .background(
                            if (products.isEmpty()) ShoFastColors.InputBackground else ShoFastColors.ShoFastRedSoft,
                        )
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "${products.size}/${StudioViewModel.MAX_PRODUCTS}",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (products.isEmpty()) ShoFastColors.TextSecondary else ShoFastColors.ShoFastRed,
                    )
                }
            }

            if (products.isEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = ShoFastShapeTokens.Input,
                    color = ShoFastColors.BackgroundCream,
                    border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
                ) {
                    Text(
                        text = "Belum ada produk Shopee. Tambahkan minimal 1 produk untuk disematkan ke keranjang oranye.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = ShoFastColors.TextSecondary,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    products.forEachIndexed { index, product ->
                        StudioProductCard(
                            order = index + 1,
                            product = product,
                            onRemove = { onRemoveProduct(product.localKey) },
                        )
                    }
                }
            }

            if (canAddMore) {
                OutlinedButton(
                    onClick = onAddProductClick,
                    shape = ShoFastShapeTokens.CtaButton,
                    border = BorderStroke(1.dp, ShoFastColors.ShoFastRed),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = null,
                        tint = ShoFastColors.ShoFastRed,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (products.isEmpty()) "Tambah Produk Shopee" else "Tambah Produk Lain",
                        style = MaterialTheme.typography.labelLarge,
                        color = ShoFastColors.ShoFastRed,
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ShoFastShapeTokens.Input)
                        .background(ShoFastColors.StatusGreenBg)
                        .padding(10.dp),
                ) {
                    Text(
                        text = "Batas optimal maksimal ${StudioViewModel.MAX_PRODUCTS} produk per video tercapai.",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.StatusGreen,
                    )
                }
            }
        }
    }
}

@Composable
private fun StudioProductCard(
    order: Int,
    product: StudioProductItem,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ShoFastShapeTokens.Input,
        color = ShoFastColors.BackgroundCream,
        border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(54.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(ShoFastColors.InputBackground),
                contentAlignment = Alignment.Center,
            ) {
                if (!product.thumbnailUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(product.thumbnailUrl)
                            .diskCachePolicy(CachePolicy.ENABLED)
                            .crossfade(true)
                            .build(),
                        contentDescription = product.productName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.ShoppingBag,
                        contentDescription = null,
                        tint = ShoFastColors.ShoFastRed,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "#$order",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.ShoFastRed,
                    )
                    // Optional commission badge only when public metadata is available (Docs/08)
                    val comm = product.commissionRate
                    if (comm != null && comm > 0.0) {
                        Box(
                            modifier = Modifier
                                .clip(ShoFastShapeTokens.Pill)
                                .background(ShoFastColors.StatusGreenBg)
                                .padding(horizontal = 6.dp, vertical = 1.dp),
                        ) {
                            Text(
                                text = "KOMISI ${String.format(Locale.US, "%.0f%%", comm)}",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = ShoFastColors.StatusGreen,
                            )
                        }
                    }
                }

                Text(
                    text = product.productName,
                    style = MaterialTheme.typography.titleSmall,
                    color = ShoFastColors.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                val priceText = product.price?.let { ShoFastFormatters.formatRupiah(it) }.orEmpty()
                val origText = product.originalPrice?.let { ShoFastFormatters.formatRupiah(it) }.orEmpty()
                if (priceText.isNotEmpty()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = priceText,
                            style = MaterialTheme.typography.labelMedium,
                            color = ShoFastColors.ShoFastRed,
                        )
                        if (origText.isNotEmpty() && origText != priceText) {
                            Text(
                                text = origText,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    textDecoration = TextDecoration.LineThrough,
                                ),
                                color = ShoFastColors.TextMuted,
                            )
                        }
                    }
                } else if (!product.itemId.isNullOrBlank()) {
                    Text(
                        text = "ID Produk: ${product.itemId}",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextMicro,
                    )
                }
            }

            IconButton(onClick = onRemove) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "Hapus produk",
                    tint = ShoFastColors.TextSecondary,
                )
            }
        }
    }
}

@Composable
internal fun PostingScheduleStepCard(
    isEditMode: Boolean,
    scheduledAtWib: ZonedDateTime,
    isImmediate: Boolean,
    onPickDate: () -> Unit,
    onPickTime: () -> Unit,
    onImmediateToggled: (Boolean) -> Unit,
) {
    val dateFormatter = remember { DateTimeFormatter.ofPattern("dd MMM yyyy", Locale("id", "ID")) }
    val timeFormatter = remember { DateTimeFormatter.ofPattern("HH:mm", Locale("id", "ID")) }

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
                StepBadge(number = 4)
                Column {
                    Text(
                        text = "Waktu Posting",
                        style = MaterialTheme.typography.titleMedium,
                        color = ShoFastColors.TextPrimary,
                    )
                    Text(
                        text = "Zona waktu WIB (Asia/Jakarta)",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextSecondary,
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(if (isImmediate && !isEditMode) 0.45f else 1f),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    modifier = Modifier
                        .weight(1.2f)
                        .clickable(enabled = !isImmediate || isEditMode, onClick = onPickDate),
                    shape = ShoFastShapeTokens.Input,
                    color = ShoFastColors.InputBackground,
                    border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CalendarMonth,
                            contentDescription = null,
                            tint = ShoFastColors.ShoFastRed,
                            modifier = Modifier.size(18.dp),
                        )
                        Column {
                            Text(
                                text = "TANGGAL",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = ShoFastColors.TextMicro,
                            )
                            Text(
                                text = dateFormatter.format(scheduledAtWib),
                                style = MaterialTheme.typography.titleSmall,
                                color = ShoFastColors.TextPrimary,
                            )
                        }
                    }
                }

                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .clickable(enabled = !isImmediate || isEditMode, onClick = onPickTime),
                    shape = ShoFastShapeTokens.Input,
                    color = ShoFastColors.InputBackground,
                    border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Schedule,
                            contentDescription = null,
                            tint = ShoFastColors.ShoFastRed,
                            modifier = Modifier.size(18.dp),
                        )
                        Column {
                            Text(
                                text = "JAM WIB",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = ShoFastColors.TextMicro,
                            )
                            Text(
                                text = "${timeFormatter.format(scheduledAtWib)} WIB",
                                style = MaterialTheme.typography.titleSmall,
                                color = ShoFastColors.TextPrimary,
                            )
                        }
                    }
                }
            }

            if (isEditMode) {
                // Per /grill-me decision: hide Posting Langsung toggle in Edit Mode
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = ShoFastShapeTokens.Input,
                    color = ShoFastColors.BackgroundCream,
                    border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
                ) {
                    Text(
                        text = "Mode Edit memperbarui jadwal & detail antrean. " +
                            "Untuk eksekusi instan, gunakan tombol Jalankan Manual di Home atau menu ⋮ di Antrean.",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextSecondary,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            } else {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = ShoFastShapeTokens.Input,
                    color = if (isImmediate) ShoFastColors.ShoFastRedSoft else ShoFastColors.BackgroundCream,
                    border = BorderStroke(
                        1.dp,
                        if (isImmediate) ShoFastColors.ShoFastRed.copy(alpha = 0.35f) else ShoFastColors.BorderSubtle,
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Posting Langsung Sekarang",
                                style = MaterialTheme.typography.titleSmall,
                                color = ShoFastColors.TextPrimary,
                            )
                            // Subtext strictly aligned with Docs/08 (Autopilot Accessibility, never private API)
                            Text(
                                text = "Abaikan antrean & jalankan Autopilot Shopee Video saat ini juga",
                                style = MaterialTheme.typography.labelSmall,
                                color = ShoFastColors.TextSecondary,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = isImmediate,
                            onCheckedChange = onImmediateToggled,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = ShoFastColors.SurfaceWhite,
                                checkedTrackColor = ShoFastColors.ShoFastRed,
                            ),
                        )
                    }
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
private fun StudioScreenFullPreview() {
    ShoFastTheme {
        StudioScreenContent(
            state = StudioUiState(
                availableDevices = listOf(
                    PairedDeviceSummary("dev-a53", "Samsung A53", "Akun 1"),
                    PairedDeviceSummary("dev-a54", "Samsung A54", "Akun 2"),
                ),
                currentDeviceId = "dev-a53",
                selectedTargetDeviceId = "dev-a53",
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
                products = listOf(
                    StudioProductItem(
                        localKey = "p1",
                        shopeeUrl = "https://s.shopee.co.id/1",
                        shopId = "123",
                        itemId = "456",
                        productName = "Serum Acne Care 20ml BPOM Original",
                        price = 49000L,
                        originalPrice = 89000L,
                        commissionRate = 15.0,
                    ),
                ),
            ),
            onNavigateBack = null,
            onResetForm = {},
            onSelectTargetDevice = {},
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
            onOpenAddProduct = {},
            onRemoveProduct = {},
            onOpenDatePicker = {},
            onOpenTimePicker = {},
            onImmediateToggled = {},
            onSubmitPost = {},
        )
    }
}
