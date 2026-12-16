package com.shofast.app.ui.batch

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.shofast.app.data.local.PairedDeviceSummary
import com.shofast.app.data.remote.dto.BatchJobDetailResponseDto
import com.shofast.app.data.remote.dto.BatchJobItemResponseDto
import com.shofast.app.ui.components.TargetDevicePickerRow
import com.shofast.app.ui.studio.StepBadge
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens
import com.shofast.app.ui.theme.ShoFastTheme
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class BatchTimeField {
    START,
    END,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BatchScreen(
    onNavigateBack: () -> Unit,
    onNavigateToQueue: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: BatchViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var editingTimeField by rememberSaveable { mutableStateOf<BatchTimeField?>(null) }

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
        BatchScreenContent(
            state = state,
            onNavigateBack = onNavigateBack,
            onResetForm = viewModel::resetForm,
            onSelectTargetDevice = viewModel::onSelectTargetDevice,
            onBulkInputChanged = viewModel::onBulkInputChanged,
            onClearInput = viewModel::clearBulkInput,
            onFillSample = viewModel::fillSampleLinks,
            onSelectQuotaPreset = viewModel::onSelectQuotaPreset,
            onCustomQuotaChanged = viewModel::onCustomQuotaChanged,
            onPickWindowStart = { editingTimeField = BatchTimeField.START },
            onPickWindowEnd = { editingTimeField = BatchTimeField.END },
            onGlobalKeywordsChanged = viewModel::onGlobalKeywordsChanged,
            onGeneratePreview = viewModel::generatePreviewCaption,
            onSubmitBatch = viewModel::submitBatchJob,
            onRetryFailed = viewModel::retryFailedLines,
            onNavigateToQueue = onNavigateToQueue,
        )

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) { data ->
            Snackbar(
                snackbarData = data,
                containerColor = ShoFastColors.NavDarkPill,
                contentColor = ShoFastColors.SurfaceWhite,
                shape = ShoFastShapeTokens.Input,
            )
        }
    }

    val activeField = editingTimeField
    if (activeField != null) {
        val initialTime = if (activeField == BatchTimeField.START) state.windowStart else state.windowEnd
        val timePickerState = rememberTimePickerState(
            initialHour = initialTime.hour,
            initialMinute = initialTime.minute,
            is24Hour = true,
        )
        AlertDialog(
            onDismissRequest = { editingTimeField = null },
            containerColor = ShoFastColors.SurfaceWhite,
            title = {
                Text(
                    text = if (activeField == BatchTimeField.START) {
                        "Pilih Jam Mulai (WIB)"
                    } else {
                        "Pilih Jam Selesai (WIB)"
                    },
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
                        if (activeField == BatchTimeField.START) {
                            viewModel.onWindowStartSelected(timePickerState.hour, timePickerState.minute)
                        } else {
                            viewModel.onWindowEndSelected(timePickerState.hour, timePickerState.minute)
                        }
                        editingTimeField = null
                    },
                    shape = ShoFastShapeTokens.CtaButton,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ShoFastColors.ShoFastRed,
                        contentColor = ShoFastColors.SurfaceWhite,
                    ),
                ) {
                    Text("Simpan")
                }
            },
            dismissButton = {
                TextButton(onClick = { editingTimeField = null }) {
                    Text("Batal", color = ShoFastColors.TextSecondary)
                }
            },
        )
    }
}

@Composable
internal fun BatchScreenContent(
    state: BatchUiState,
    onNavigateBack: () -> Unit,
    onResetForm: () -> Unit,
    onSelectTargetDevice: (String) -> Unit,
    onBulkInputChanged: (String) -> Unit,
    onClearInput: () -> Unit,
    onFillSample: () -> Unit,
    onSelectQuotaPreset: (BatchQuotaPreset) -> Unit,
    onCustomQuotaChanged: (String) -> Unit,
    onPickWindowStart: () -> Unit,
    onPickWindowEnd: () -> Unit,
    onGlobalKeywordsChanged: (String) -> Unit,
    onGeneratePreview: () -> Unit,
    onSubmitBatch: () -> Unit,
    onRetryFailed: () -> Unit,
    onNavigateToQueue: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(ShoFastColors.BackgroundCream),
    ) {
        // Local Top Bar for Batch Screen (Figma Batch Page.svg)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(ShoFastColors.BackgroundCream)
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onNavigateBack,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Kembali",
                        tint = ShoFastColors.TextPrimary,
                    )
                }
                Column {
                    Text(
                        text = "Batch Ingestion",
                        style = MaterialTheme.typography.headlineMedium,
                        color = ShoFastColors.TextPrimary,
                    )
                    Text(
                        text = "Otomatisasi posting multi-link",
                        style = MaterialTheme.typography.bodyMedium,
                        color = ShoFastColors.TextSecondary,
                    )
                }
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

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "batch_device_picker") {
                TargetDevicePickerRow(
                    devices = state.availableDevices,
                    selectedDeviceId = state.selectedTargetDeviceId,
                    currentDeviceId = state.currentDeviceId,
                    onSelectDevice = onSelectTargetDevice,
                )
            }

            // Card 1: Input Link Masal
            item(key = "card_1_bulk_links") {
                BulkLinkInputCard(
                    rawInput = state.rawBulkInput,
                    parseReport = state.parseReport,
                    onInputChanged = onBulkInputChanged,
                    onClear = onClearInput,
                    onFillSample = onFillSample,
                )
            }

            // Card 2: Jadwal Acak Anti-Bot (Stratified Random Windowing)
            item(key = "card_2_random_window") {
                RandomWindowScheduleCard(
                    quotaPreset = state.quotaPreset,
                    customQuotaInput = state.customQuotaInput,
                    windowStart = state.windowStart,
                    windowEnd = state.windowEnd,
                    scheduleValidationError = state.scheduleValidationError,
                    onSelectPreset = onSelectQuotaPreset,
                    onCustomQuotaChanged = onCustomQuotaChanged,
                    onPickStart = onPickWindowStart,
                    onPickEnd = onPickWindowEnd,
                )
            }

            // Card 3: 3 Caption & Hashtag (strictly numbered 3 per Docs/08)
            item(key = "card_3_smart_caption") {
                SmartBatchCaptionCard(
                    globalKeywords = state.globalKeywords,
                    isGeneratingPreview = state.isGeneratingPreview,
                    canGeneratePreview = state.canGeneratePreview,
                    previewProductName = state.previewProductName,
                    previewCaptionText = state.previewCaptionText,
                    previewHashtags = state.previewHashtags,
                    onKeywordsChanged = onGlobalKeywordsChanged,
                    onGeneratePreview = onGeneratePreview,
                )
            }

            // Async 202 Progress Monitor Card (when batch is submitted)
            if (state.activeBatchJob != null) {
                item(key = "batch_progress") {
                    BatchProgressMonitorCard(
                        job = state.activeBatchJob,
                        isRetrying = state.isRetryingFailed,
                        onRetryFailed = onRetryFailed,
                        onOpenQueue = onNavigateToQueue,
                    )
                }
            }

            // Bottom Primary CTA
            item(key = "submit_batch_cta") {
                Button(
                    onClick = onSubmitBatch,
                    enabled = state.canSubmitBatch,
                    shape = ShoFastShapeTokens.CtaButton,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ShoFastColors.ShoFastRed,
                        contentColor = ShoFastColors.SurfaceWhite,
                        disabledContainerColor = ShoFastColors.ShoFastRed.copy(alpha = 0.4f),
                        disabledContentColor = ShoFastColors.SurfaceWhite.copy(alpha = 0.85f),
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .navigationBarsPadding(),
                ) {
                    if (state.isSubmittingBatch) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = ShoFastColors.SurfaceWhite,
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text("Mengirim Batch...", style = MaterialTheme.typography.labelLarge)
                    } else {
                        Text(
                            text = "PROSES & BUAT ANTREAN MASAL",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun BulkLinkInputCard(
    rawInput: String,
    parseReport: BatchParseReport,
    onInputChanged: (String) -> Unit,
    onClear: () -> Unit,
    onFillSample: () -> Unit,
) {
    val validCount = parseReport.validLines.size
    val invalidLineNumbers = remember(parseReport) {
        parseReport.invalidLines.map { it.lineNumber }.toSet()
    }
    val visualLineCount = maxOf(5, rawInput.split('\n').size)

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
                    StepBadge(number = 1)
                    Text(
                        text = "Input Link Masal",
                        style = MaterialTheme.typography.titleMedium,
                        color = ShoFastColors.TextPrimary,
                    )
                }

                Box(
                    modifier = Modifier
                        .clip(ShoFastShapeTokens.Pill)
                        .background(
                            if (validCount > 0) ShoFastColors.ShoFastRedSoft else ShoFastColors.InputBackground,
                        )
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "• $validCount Pasang Terdeteksi",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (validCount > 0) ShoFastColors.ShoFastRed else ShoFastColors.TextSecondary,
                    )
                }
            }

            Text(
                text = "Mendukung 1–6 link produk per baris, dipisah koma setelah tanda '|' (maks. 50 baris).",
                style = MaterialTheme.typography.bodyMedium,
                color = ShoFastColors.TextSecondary,
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(ShoFastShapeTokens.Input)
                    .background(ShoFastColors.InputBackground)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = "Link TikTok | Link Produk 1, Link Produk 2",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = ShoFastColors.TextPrimaryBatch,
                )
            }

            // Line-numbered monospace bulk editor (#F7F5F4)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = ShoFastShapeTokens.Input,
                color = ShoFastColors.BatchEditorBackground,
                border = BorderStroke(
                    1.dp,
                    if (parseReport.invalidLines.isNotEmpty() || parseReport.exceedsMaxLines) {
                        ShoFastColors.ShoFastRedBatchAccent
                    } else {
                        ShoFastColors.BorderSubtle
                    },
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    // Gutter: 01, 02, 03...
                    Column(horizontalAlignment = Alignment.End) {
                        for (lineNo in 1..visualLineCount) {
                            val isInvalid = lineNo in invalidLineNumbers
                            Text(
                                text = lineNo.toString().padStart(2, '0'),
                                style = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 20.sp,
                                    color = if (isInvalid) {
                                        ShoFastColors.ShoFastRedBatchAccent
                                    } else {
                                        ShoFastColors.TextMuted
                                    },
                                ),
                            )
                        }
                    }

                    val horizontalScrollState = rememberScrollState()
                    BoxWithConstraints(modifier = Modifier.weight(1f)) {
                        val minEditorWidth = maxWidth
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(horizontalScrollState),
                        ) {
                            if (rawInput.isEmpty()) {
                                Text(
                                    text = "https://vt.tiktok.com/... | https://s.shopee.co.id/...",
                                    maxLines = 1,
                                    softWrap = false,
                                    style = TextStyle(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        lineHeight = 20.sp,
                                        color = ShoFastColors.TextMuted,
                                    ),
                                )
                            }
                            BasicTextField(
                                value = rawInput,
                                onValueChange = onInputChanged,
                                textStyle = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 20.sp,
                                    color = ShoFastColors.TextPrimaryBatch,
                                ),
                                cursorBrush = SolidColor(ShoFastColors.ShoFastRed),
                                minLines = 5,
                                modifier = Modifier.widthIn(min = minEditorWidth),
                            )
                        }
                    }
                }
            }

            if (parseReport.exceedsMaxLines) {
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
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = ShoFastColors.ShoFastRedBatchAccent,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "Melebihi batas maksimal ${BatchLineParser.MAX_BATCH_LINES} baris per batch (${parseReport.nonEmptyLineCount} baris terdeteksi).",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.ShoFastRedBatchAccent,
                    )
                }
            }

            if (parseReport.invalidLines.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ShoFastShapeTokens.Input)
                        .background(ShoFastColors.ShoFastRedSoft)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "${parseReport.invalidLines.size} baris perlu diperbaiki:",
                        style = MaterialTheme.typography.labelMedium,
                        color = ShoFastColors.ShoFastRedBatchAccent,
                    )
                    parseReport.invalidLines.take(4).forEach { invalid ->
                        Text(
                            text = "• Baris ${invalid.lineNumber.toString().padStart(2, '0')}: ${invalid.errorReason}",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.ShoFastRedBatchAccent,
                        )
                    }
                    if (parseReport.invalidLines.size > 4) {
                        Text(
                            text = "...dan ${parseReport.invalidLines.size - 4} baris invalid lainnya.",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.ShoFastRedBatchAccent,
                        )
                    }
                }
            }

            if (parseReport.duplicateCount > 0) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ShoFastShapeTokens.Input)
                        .background(ShoFastColors.InputBackground)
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
                        text = "Peringatan: Terdeteksi ${parseReport.duplicateCount} tautan TikTok duplikat dalam daftar batch ini.",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextPrimary,
                    )
                }
            }

            // Footer: Bersihkan & Isi Sampel Link
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onClear,
                    enabled = rawInput.isNotEmpty(),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteSweep,
                        contentDescription = null,
                        tint = ShoFastColors.TextSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Bersihkan", color = ShoFastColors.TextSecondary)
                }

                TextButton(onClick = onFillSample) {
                    Text(
                        text = "Isi Sampel Link",
                        style = MaterialTheme.typography.labelMedium,
                        color = ShoFastColors.ShoFastRed,
                    )
                }
            }
        }
    }
}

@Composable
private fun RandomWindowScheduleCard(
    quotaPreset: BatchQuotaPreset,
    customQuotaInput: String,
    windowStart: LocalTime,
    windowEnd: LocalTime,
    scheduleValidationError: String?,
    onSelectPreset: (BatchQuotaPreset) -> Unit,
    onCustomQuotaChanged: (String) -> Unit,
    onPickStart: () -> Unit,
    onPickEnd: () -> Unit,
) {
    val timeFormatter = remember { DateTimeFormatter.ofPattern("hh:mm a", Locale.US) }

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
                        text = "Jadwal Acak Anti-Bot",
                        style = MaterialTheme.typography.titleMedium,
                        color = ShoFastColors.TextPrimary,
                    )
                    Text(
                        text = "Stratified Random Windowing • WIB Timezone",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextSecondary,
                    )
                }
            }

            Text(
                text = "Target Posting Harian",
                style = MaterialTheme.typography.labelMedium,
                color = ShoFastColors.TextSecondary,
            )

            QuotaRadioCard(
                title = "3 Video / Hari",
                subtitle = "Distribusi merata di 3 jendela waktu acak",
                badge = "Rekomendasi Aman",
                selected = quotaPreset == BatchQuotaPreset.SAFE_3,
                onClick = { onSelectPreset(BatchQuotaPreset.SAFE_3) },
            )

            QuotaRadioCard(
                title = "5 Video / Hari",
                subtitle = "Frekuensi tinggi dengan jeda acak otomatis",
                badge = null,
                selected = quotaPreset == BatchQuotaPreset.HIGH_5,
                onClick = { onSelectPreset(BatchQuotaPreset.HIGH_5) },
            )

            // Custom Quota Option
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSelectPreset(BatchQuotaPreset.CUSTOM) },
                shape = ShoFastShapeTokens.Input,
                color = if (quotaPreset == BatchQuotaPreset.CUSTOM) {
                    ShoFastColors.ShoFastRedSoft.copy(alpha = 0.55f)
                } else {
                    ShoFastColors.BackgroundCream
                },
                border = BorderStroke(
                    1.dp,
                    if (quotaPreset == BatchQuotaPreset.CUSTOM) ShoFastColors.ShoFastRed else ShoFastColors.BorderSubtle,
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = if (quotaPreset == BatchQuotaPreset.CUSTOM) {
                                Icons.Rounded.RadioButtonChecked
                            } else {
                                Icons.Rounded.RadioButtonUnchecked
                            },
                            contentDescription = null,
                            tint = if (quotaPreset == BatchQuotaPreset.CUSTOM) {
                                ShoFastColors.ShoFastRed
                            } else {
                                ShoFastColors.TextMuted
                            },
                            modifier = Modifier.size(20.dp),
                        )
                        Column {
                            Text(
                                text = "Kustom Target",
                                style = MaterialTheme.typography.titleSmall,
                                color = ShoFastColors.TextPrimary,
                            )
                            Text(
                                text = "Tentukan kuota harian sendiri (maks. 30)",
                                style = MaterialTheme.typography.labelSmall,
                                color = ShoFastColors.TextSecondary,
                            )
                        }
                    }

                    OutlinedTextField(
                        value = customQuotaInput,
                        onValueChange = onCustomQuotaChanged,
                        singleLine = true,
                        suffix = { Text("vid", style = MaterialTheme.typography.labelSmall) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = ShoFastShapeTokens.Input,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = ShoFastColors.SurfaceWhite,
                            unfocusedContainerColor = ShoFastColors.SurfaceWhite,
                            focusedBorderColor = ShoFastColors.ShoFastRed,
                            unfocusedBorderColor = ShoFastColors.BorderSubtle,
                        ),
                        modifier = Modifier.width(96.dp),
                    )
                }
            }

            Text(
                text = "Rentang Jam Aktif (WIB)",
                style = MaterialTheme.typography.labelMedium,
                color = ShoFastColors.TextSecondary,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TimeWindowPickerBox(
                    label = "DARI JAM",
                    timeText = timeFormatter.format(windowStart),
                    onClick = onPickStart,
                    modifier = Modifier.weight(1f),
                )
                TimeWindowPickerBox(
                    label = "SAMPAI JAM",
                    timeText = timeFormatter.format(windowEnd),
                    onClick = onPickEnd,
                    modifier = Modifier.weight(1f),
                )
            }

            if (!scheduleValidationError.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ShoFastShapeTokens.Input)
                        .background(ShoFastColors.ShoFastRedSoft)
                        .padding(10.dp),
                ) {
                    Text(
                        text = scheduleValidationError,
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.ShoFastRedBatchAccent,
                    )
                }
            }

            // Soft-Red Anti-Bot Banner (#FDECEB / #D62828)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(ShoFastShapeTokens.Input)
                    .background(ShoFastColors.ShoFastRedSoft)
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Shield,
                    contentDescription = null,
                    tint = ShoFastColors.ShoFastRedBatchAccent,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "Waktu posting diacak hingga menit & detik tiap hari dengan cooldown minimum 45 menit antar posting untuk menghindari deteksi bot.",
                    style = MaterialTheme.typography.labelSmall,
                    color = ShoFastColors.ShoFastRedBatchAccent,
                )
            }
        }
    }
}

@Composable
private fun QuotaRadioCard(
    title: String,
    subtitle: String,
    badge: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = ShoFastShapeTokens.Input,
        color = if (selected) ShoFastColors.ShoFastRedSoft.copy(alpha = 0.55f) else ShoFastColors.BackgroundCream,
        border = BorderStroke(1.dp, if (selected) ShoFastColors.ShoFastRed else ShoFastColors.BorderSubtle),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (selected) Icons.Rounded.RadioButtonChecked else Icons.Rounded.RadioButtonUnchecked,
                contentDescription = null,
                tint = if (selected) ShoFastColors.ShoFastRed else ShoFastColors.TextMuted,
                modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        color = ShoFastColors.TextPrimary,
                    )
                    if (!badge.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(ShoFastShapeTokens.Pill)
                                .background(ShoFastColors.StatusGreenBg)
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = badge,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = ShoFastColors.StatusGreen,
                            )
                        }
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = ShoFastColors.TextSecondary,
                )
            }
        }
    }
}

@Composable
private fun TimeWindowPickerBox(
    label: String,
    timeText: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.clickable(onClick = onClick),
        shape = ShoFastShapeTokens.Input,
        color = ShoFastColors.InputBackground,
        border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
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
                    text = label,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = ShoFastColors.TextMicro,
                )
                Text(
                    text = timeText,
                    style = MaterialTheme.typography.titleSmall,
                    color = ShoFastColors.TextPrimary,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SmartBatchCaptionCard(
    globalKeywords: String,
    isGeneratingPreview: Boolean,
    canGeneratePreview: Boolean,
    previewProductName: String?,
    previewCaptionText: String,
    previewHashtags: List<String>,
    onKeywordsChanged: (String) -> Unit,
    onGeneratePreview: () -> Unit,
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
                StepBadge(number = 3)
                Column {
                    Text(
                        text = "Caption & Hashtag",
                        style = MaterialTheme.typography.titleMedium,
                        color = ShoFastColors.TextPrimary,
                    )
                    Text(
                        text = "Backend AI membuat caption unik per baris video secara otomatis",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextSecondary,
                    )
                }
            }

            OutlinedTextField(
                value = globalKeywords,
                onValueChange = onKeywordsChanged,
                label = { Text("Kata Kunci / Gaya Bahasa Global (Opsional)") },
                placeholder = {
                    Text(
                        text = "Contoh: Racun Shopee, Diskon Kilat, Cek Keranjang Oranye",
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
                onClick = onGeneratePreview,
                enabled = canGeneratePreview,
                shape = ShoFastShapeTokens.CtaButton,
                colors = ButtonDefaults.buttonColors(
                    containerColor = ShoFastColors.NavDarkPill,
                    contentColor = ShoFastColors.SurfaceWhite,
                    disabledContainerColor = ShoFastColors.NavDarkPill.copy(alpha = 0.35f),
                    disabledContentColor = ShoFastColors.SurfaceWhite.copy(alpha = 0.8f),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                if (isGeneratingPreview) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = ShoFastColors.SurfaceWhite,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Membuat Pratinjau Baris #1...", style = MaterialTheme.typography.labelLarge)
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

            if (previewCaptionText.isNotBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = ShoFastShapeTokens.Input,
                    color = ShoFastColors.InputBackground,
                    border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (!previewProductName.isNullOrBlank()) {
                                "Pratinjau Caption (Produk Baris #1: ${previewProductName.take(40)})"
                            } else {
                                "Pratinjau Caption Shopee Video"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.TextSecondary,
                        )
                        Text(
                            text = previewCaptionText,
                            style = MaterialTheme.typography.bodyLarge,
                            color = ShoFastColors.TextPrimary,
                        )
                        if (previewHashtags.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                previewHashtags.forEach { tag ->
                                    Box(
                                        modifier = Modifier
                                            .clip(ShoFastShapeTokens.Pill)
                                            .background(ShoFastColors.ShoFastRedSoft)
                                            .padding(horizontal = 9.dp, vertical = 4.dp),
                                    ) {
                                        Text(
                                            text = tag,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = ShoFastColors.ShoFastRed,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BatchProgressMonitorCard(
    job: BatchJobDetailResponseDto,
    isRetrying: Boolean,
    onRetryFailed: () -> Unit,
    onOpenQueue: () -> Unit,
) {
    val progress = if (job.totalItems > 0) {
        (job.processedItems.toFloat() / job.totalItems.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val isRunning = job.status in setOf("pending", "processing")
    val statusText = when (job.status) {
        "pending" -> "Menunggu Worker"
        "processing" -> "Memproses (${job.processedItems}/${job.totalItems})"
        "completed" -> "Selesai 100%"
        "partial_failed" -> "Sebagian Gagal"
        "failed" -> "Gagal"
        else -> job.status
    }
    val statusBg = when (job.status) {
        "completed" -> ShoFastColors.StatusGreenBg
        "partial_failed", "failed" -> ShoFastColors.ShoFastRedSoft
        else -> ShoFastColors.InputBackground
    }
    val statusFg = when (job.status) {
        "completed" -> ShoFastColors.StatusGreen
        "partial_failed", "failed" -> ShoFastColors.ShoFastRed
        else -> ShoFastColors.TextPrimary
    }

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
                Text(
                    text = "Progres Batch Async",
                    style = MaterialTheme.typography.titleMedium,
                    color = ShoFastColors.TextPrimary,
                )
                Box(
                    modifier = Modifier
                        .clip(ShoFastShapeTokens.Pill)
                        .background(statusBg)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusFg,
                    )
                }
            }

            LinearProgressIndicator(
                progress = { progress },
                color = if (job.failedItems > 0 && !isRunning) ShoFastColors.ShoFastRed else ShoFastColors.StatusGreen,
                trackColor = ShoFastColors.InputBackground,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp)),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Berhasil: ${job.succeededItems}",
                    style = MaterialTheme.typography.labelMedium,
                    color = ShoFastColors.StatusGreen,
                )
                Text(
                    text = "Gagal: ${job.failedItems}",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (job.failedItems > 0) ShoFastColors.ShoFastRed else ShoFastColors.TextSecondary,
                )
                Text(
                    text = "Total: ${job.totalItems}",
                    style = MaterialTheme.typography.labelMedium,
                    color = ShoFastColors.TextSecondary,
                )
            }

            if (job.items.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    job.items.forEach { lineItem ->
                        BatchLineResultRow(item = lineItem)
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (!isRunning && job.failedItems > 0) {
                    OutlinedButton(
                        onClick = onRetryFailed,
                        enabled = !isRetrying,
                        shape = ShoFastShapeTokens.CtaButton,
                        border = BorderStroke(1.dp, ShoFastColors.ShoFastRed),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Replay,
                            contentDescription = null,
                            tint = ShoFastColors.ShoFastRed,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isRetrying) "Mengulang..." else "Ulangi Gagal",
                            style = MaterialTheme.typography.labelMedium,
                            color = ShoFastColors.ShoFastRed,
                        )
                    }
                }

                if (!isRunning && job.succeededItems > 0) {
                    Button(
                        onClick = onOpenQueue,
                        shape = ShoFastShapeTokens.CtaButton,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ShoFastColors.NavDarkPill,
                            contentColor = ShoFastColors.SurfaceWhite,
                        ),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Lihat Antrean", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun BatchLineResultRow(item: BatchJobItemResponseDto) {
    val isSuccess = item.status == "succeeded"
    val isFailed = item.status == "failed"
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ShoFastShapeTokens.Input,
        color = ShoFastColors.BackgroundCream,
        border = BorderStroke(1.dp, ShoFastColors.DividerSubtle),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = when {
                    isSuccess -> Icons.Rounded.CheckCircle
                    isFailed -> Icons.Rounded.ErrorOutline
                    else -> Icons.Rounded.Schedule
                },
                contentDescription = null,
                tint = when {
                    isSuccess -> ShoFastColors.StatusGreen
                    isFailed -> ShoFastColors.ShoFastRed
                    else -> ShoFastColors.TextMuted
                },
                modifier = Modifier.size(16.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Baris ${item.lineNumber.toString().padStart(2, '0')} • ${item.status.uppercase(Locale.US)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = ShoFastColors.TextPrimary,
                )
                if (!item.errorMessage.isNullOrBlank()) {
                    Text(
                        text = item.errorMessage,
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.ShoFastRedBatchAccent,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun BatchScreenPreview() {
    ShoFastTheme {
        BatchScreenContent(
            state = BatchUiState(
                availableDevices = listOf(
                    PairedDeviceSummary("dev-a53", "Samsung A53", "Akun 1"),
                    PairedDeviceSummary("dev-a54", "Samsung A54", "Akun 2"),
                ),
                currentDeviceId = "dev-a53",
                selectedTargetDeviceId = "dev-a53",
                rawBulkInput = BatchLineParser.SAMPLE_BATCH_TEXT,
                parseReport = BatchLineParser.parse(BatchLineParser.SAMPLE_BATCH_TEXT),
            ),
            onNavigateBack = {},
            onResetForm = {},
            onSelectTargetDevice = {},
            onBulkInputChanged = {},
            onClearInput = {},
            onFillSample = {},
            onSelectQuotaPreset = {},
            onCustomQuotaChanged = {},
            onPickWindowStart = {},
            onPickWindowEnd = {},
            onGlobalKeywordsChanged = {},
            onGeneratePreview = {},
            onSubmitBatch = {},
            onRetryFailed = {},
            onNavigateToQueue = {},
        )
    }
}
