package com.shofast.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.shofast.app.ui.theme.PlusJakartaSansFontFamily
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens
import com.shofast.app.ui.theme.ShoFastTheme
import kotlinx.coroutines.launch

/**
 * Pure calculation & validation logic for the Samsung Alarm-style vertical scroll
 * and manual numeric 24-hour time picker.
 */
object TimeWheelLogic {
    const val HOURS_COUNT = 24
    const val MINUTES_COUNT = 60
    const val VIRTUAL_LOOP_MULTIPLIER = 1000

    data class ManualTimeValidation(
        val hour: Int?,
        val minute: Int?,
        val errorMessage: String?,
    )

    fun totalLoopItems(count: Int): Int = count * VIRTUAL_LOOP_MULTIPLIER

    fun initialLoopIndex(value: Int, count: Int): Int {
        require(count > 0) { "count must be positive" }
        return (VIRTUAL_LOOP_MULTIPLIER / 2) * count + value.coerceIn(0, count - 1)
    }

    fun valueForIndex(index: Int, count: Int): Int {
        require(count > 0) { "count must be positive" }
        return ((index % count) + count) % count
    }

    fun resolveCenteredIndex(
        firstVisibleItemIndex: Int,
        firstVisibleItemScrollOffset: Int,
        itemHeightPx: Int,
    ): Int {
        val snapForward = itemHeightPx > 0 && firstVisibleItemScrollOffset >= itemHeightPx / 2
        return firstVisibleItemIndex + if (snapForward) 1 else 0
    }

    fun sanitizeTimeDigits(raw: String, maxDigits: Int = 2): String =
        raw.filter { it.isDigit() }.take(maxDigits)

    fun parseHourOrNull(raw: String): Int? =
        raw.trim().toIntOrNull()?.takeIf { it in 0 until HOURS_COUNT }

    fun parseMinuteOrNull(raw: String): Int? =
        raw.trim().toIntOrNull()?.takeIf { it in 0 until MINUTES_COUNT }

    fun formatTwoDigits(value: Int): String =
        value.coerceAtLeast(0).toString().padStart(2, '0')

    fun validateManualTime(hourText: String, minuteText: String): ManualTimeValidation {
        val hour = parseHourOrNull(hourText)
        if (hour == null) {
            return ManualTimeValidation(
                hour = null,
                minute = null,
                errorMessage = "Jam harus antara 00–23.",
            )
        }
        val minute = parseMinuteOrNull(minuteText)
        if (minute == null) {
            return ManualTimeValidation(
                hour = null,
                minute = null,
                errorMessage = "Menit harus antara 00–59.",
            )
        }
        return ManualTimeValidation(hour = hour, minute = minute, errorMessage = null)
    }
}

/**
 * Samsung Alarm-style 24-hour time picker dialog supporting:
 * - Vertical looping snap-scroll wheels for Hour (00–23) and Minute (00–59).
 * - Tap-to-type numeric manual keyboard mode (via toggle button or tapping the centered digit).
 */
@Composable
fun SamsungStyleTimePickerDialog(
    title: String,
    initialHour: Int,
    initialMinute: Int,
    confirmLabel: String = "Simpan",
    onDismiss: () -> Unit,
    onConfirm: (hour: Int, minute: Int) -> Unit,
    initialManualMode: Boolean = false,
) {
    val safeHour = initialHour.coerceIn(0, TimeWheelLogic.HOURS_COUNT - 1)
    val safeMinute = initialMinute.coerceIn(0, TimeWheelLogic.MINUTES_COUNT - 1)

    var isManualInput by rememberSaveable { mutableStateOf(initialManualMode) }
    var focusTarget by rememberSaveable { mutableStateOf("hour") }
    var hourText by rememberSaveable { mutableStateOf(TimeWheelLogic.formatTwoDigits(safeHour)) }
    var minuteText by rememberSaveable { mutableStateOf(TimeWheelLogic.formatTwoDigits(safeMinute)) }
    var validationError by remember { mutableStateOf<String?>(null) }

    val hourListState = rememberLazyListState(
        initialFirstVisibleItemIndex = TimeWheelLogic.initialLoopIndex(safeHour, TimeWheelLogic.HOURS_COUNT),
    )
    val minuteListState = rememberLazyListState(
        initialFirstVisibleItemIndex = TimeWheelLogic.initialLoopIndex(safeMinute, TimeWheelLogic.MINUTES_COUNT),
    )

    val itemHeight = 56.dp
    val itemHeightPx = with(LocalDensity.current) { itemHeight.roundToPx() }
    val coroutineScope = rememberCoroutineScope()

    val centeredHourIndex by remember {
        derivedStateOf {
            TimeWheelLogic.resolveCenteredIndex(
                firstVisibleItemIndex = hourListState.firstVisibleItemIndex,
                firstVisibleItemScrollOffset = hourListState.firstVisibleItemScrollOffset,
                itemHeightPx = itemHeightPx,
            )
        }
    }
    val centeredMinuteIndex by remember {
        derivedStateOf {
            TimeWheelLogic.resolveCenteredIndex(
                firstVisibleItemIndex = minuteListState.firstVisibleItemIndex,
                firstVisibleItemScrollOffset = minuteListState.firstVisibleItemScrollOffset,
                itemHeightPx = itemHeightPx,
            )
        }
    }

    val selectedHour by remember {
        derivedStateOf { TimeWheelLogic.valueForIndex(centeredHourIndex, TimeWheelLogic.HOURS_COUNT) }
    }
    val selectedMinute by remember {
        derivedStateOf { TimeWheelLogic.valueForIndex(centeredMinuteIndex, TimeWheelLogic.MINUTES_COUNT) }
    }

    fun switchToManual(targetField: String) {
        hourText = TimeWheelLogic.formatTwoDigits(selectedHour)
        minuteText = TimeWheelLogic.formatTwoDigits(selectedMinute)
        validationError = null
        focusTarget = targetField
        isManualInput = true
    }

    fun switchToWheel() {
        if (hourText.isBlank() && minuteText.isBlank()) {
            validationError = null
            isManualInput = false
            return
        }
        val validated = TimeWheelLogic.validateManualTime(hourText, minuteText)
        if (validated.errorMessage != null) {
            validationError = validated.errorMessage
            return
        }
        val targetHour = validated.hour ?: return
        val targetMinute = validated.minute ?: return
        validationError = null
        isManualInput = false
        coroutineScope.launch {
            hourListState.scrollToItem(TimeWheelLogic.initialLoopIndex(targetHour, TimeWheelLogic.HOURS_COUNT))
            minuteListState.scrollToItem(TimeWheelLogic.initialLoopIndex(targetMinute, TimeWheelLogic.MINUTES_COUNT))
        }
    }

    fun attemptConfirm() {
        if (!isManualInput) {
            onConfirm(selectedHour, selectedMinute)
            return
        }
        val validated = TimeWheelLogic.validateManualTime(hourText, minuteText)
        if (validated.errorMessage != null) {
            validationError = validated.errorMessage
            return
        }
        onConfirm(validated.hour!!, validated.minute!!)
    }

    Dialog(onDismissRequest = onDismiss) {
        SamsungTimePickerDialogContent(
            title = title,
            confirmLabel = confirmLabel,
            isManualInput = isManualInput,
            focusTarget = focusTarget,
            hourText = hourText,
            minuteText = minuteText,
            validationError = validationError,
            hourListState = hourListState,
            minuteListState = minuteListState,
            centeredHourIndex = centeredHourIndex,
            centeredMinuteIndex = centeredMinuteIndex,
            itemHeight = itemHeight,
            onToggleMode = {
                if (isManualInput) switchToWheel() else switchToManual("hour")
            },
            onCenterDigitTapped = ::switchToManual,
            onScrollWheelItemClick = { listState, index ->
                coroutineScope.launch { listState.animateScrollToItem(index) }
            },
            onHourTextChanged = { updated ->
                hourText = updated
                validationError = null
            },
            onMinuteTextChanged = { updated ->
                minuteText = updated
                validationError = null
            },
            onDismiss = onDismiss,
            onConfirmClick = ::attemptConfirm,
        )
    }
}

@Composable
private fun SamsungTimePickerDialogContent(
    title: String,
    confirmLabel: String,
    isManualInput: Boolean,
    focusTarget: String,
    hourText: String,
    minuteText: String,
    validationError: String?,
    hourListState: LazyListState,
    minuteListState: LazyListState,
    centeredHourIndex: Int,
    centeredMinuteIndex: Int,
    itemHeight: Dp,
    onToggleMode: () -> Unit,
    onCenterDigitTapped: (String) -> Unit,
    onScrollWheelItemClick: (LazyListState, Int) -> Unit,
    onHourTextChanged: (String) -> Unit,
    onMinuteTextChanged: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirmClick: () -> Unit,
) {
    val hourFocusRequester = remember { FocusRequester() }
    val minuteFocusRequester = remember { FocusRequester() }
    var hourFocused by remember { mutableStateOf(false) }
    var minuteFocused by remember { mutableStateOf(false) }

    LaunchedEffect(isManualInput, focusTarget) {
        if (isManualInput) {
            if (focusTarget == "minute") {
                minuteFocusRequester.requestFocus()
            } else {
                hourFocusRequester.requestFocus()
            }
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ShoFastShapeTokens.Card,
        color = ShoFastColors.SurfaceWhite,
        border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
        shadowElevation = 6.dp,
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Header + mode toggle pill
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = ShoFastColors.TextPrimary,
                    )
                    Text(
                        text = "Zona waktu WIB (24 jam)",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextSecondary,
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    modifier = Modifier
                        .clip(ShoFastShapeTokens.Pill)
                        .clickable(onClick = onToggleMode),
                    shape = ShoFastShapeTokens.Pill,
                    color = ShoFastColors.ShoFastRedSoft,
                    border = BorderStroke(1.dp, ShoFastColors.ShoFastRed.copy(alpha = 0.25f)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = if (isManualInput) Icons.Rounded.SwapVert else Icons.Rounded.Keyboard,
                            contentDescription = if (isManualInput) "Mode Scroll" else "Mode Ketik",
                            tint = ShoFastColors.ShoFastRed,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = if (isManualInput) "Scroll" else "Ketik",
                            style = MaterialTheme.typography.labelMedium,
                            color = ShoFastColors.ShoFastRed,
                        )
                    }
                }
            }

            if (!isManualInput) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.width(232.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "JAM",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.TextMicro,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.width(96.dp),
                        )
                        Spacer(modifier = Modifier.width(40.dp))
                        Text(
                            text = "MENIT",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.TextMicro,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.width(96.dp),
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(itemHeight * 3),
                        contentAlignment = Alignment.Center,
                    ) {
                        // Centered selection highlight band
                        Box(
                            modifier = Modifier
                                .width(232.dp)
                                .height(itemHeight)
                                .clip(ShoFastShapeTokens.Input)
                                .background(ShoFastColors.InputBackground)
                                .border(1.dp, ShoFastColors.BorderSubtle, ShoFastShapeTokens.Input),
                        )

                        Row(
                            modifier = Modifier.width(232.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            WheelNumberColumn(
                                listState = hourListState,
                                centeredIndex = centeredHourIndex,
                                valueCount = TimeWheelLogic.HOURS_COUNT,
                                itemHeight = itemHeight,
                                onCenterTapped = { onCenterDigitTapped("hour") },
                                onAdjacentTapped = { index -> onScrollWheelItemClick(hourListState, index) },
                                modifier = Modifier.width(96.dp),
                            )

                            Text(
                                text = ":",
                                style = TextStyle(
                                    fontFamily = PlusJakartaSansFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 32.sp,
                                    color = ShoFastColors.TextPrimary,
                                ),
                                textAlign = TextAlign.Center,
                                modifier = Modifier.width(40.dp),
                            )

                            WheelNumberColumn(
                                listState = minuteListState,
                                centeredIndex = centeredMinuteIndex,
                                valueCount = TimeWheelLogic.MINUTES_COUNT,
                                itemHeight = itemHeight,
                                onCenterTapped = { onCenterDigitTapped("minute") },
                                onAdjacentTapped = { index -> onScrollWheelItemClick(minuteListState, index) },
                                modifier = Modifier.width(96.dp),
                            )
                        }
                    }

                    Text(
                        text = "Geser vertikal atau ketuk angka tengah untuk ketik manual",
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.TextSecondary,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.width(232.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "JAM (00–23)",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.TextMicro,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.width(96.dp),
                        )
                        Spacer(modifier = Modifier.width(40.dp))
                        Text(
                            text = "MENIT (00–59)",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.TextMicro,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.width(96.dp),
                        )
                    }

                    Row(
                        modifier = Modifier.width(232.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ManualTimeDigitBox(
                            value = hourText,
                            isFocused = hourFocused,
                            focusRequester = hourFocusRequester,
                            imeAction = ImeAction.Next,
                            onFocusChanged = { hourFocused = it },
                            onValueChanged = { raw ->
                                val cleaned = TimeWheelLogic.sanitizeTimeDigits(raw)
                                onHourTextChanged(cleaned)
                                if (cleaned.length == 2 && TimeWheelLogic.parseHourOrNull(cleaned) != null) {
                                    minuteFocusRequester.requestFocus()
                                }
                            },
                            onImeAction = { minuteFocusRequester.requestFocus() },
                        )

                        Text(
                            text = ":",
                            style = TextStyle(
                                fontFamily = PlusJakartaSansFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 32.sp,
                                color = ShoFastColors.TextPrimary,
                            ),
                            textAlign = TextAlign.Center,
                            modifier = Modifier.width(40.dp),
                        )

                        ManualTimeDigitBox(
                            value = minuteText,
                            isFocused = minuteFocused,
                            focusRequester = minuteFocusRequester,
                            imeAction = ImeAction.Done,
                            onFocusChanged = { minuteFocused = it },
                            onValueChanged = { raw ->
                                onMinuteTextChanged(TimeWheelLogic.sanitizeTimeDigits(raw))
                            },
                            onImeAction = onConfirmClick,
                        )
                    }

                    if (!validationError.isNullOrBlank()) {
                        Text(
                            text = validationError,
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.ShoFastRedBatchAccent,
                            textAlign = TextAlign.Center,
                        )
                    } else {
                        Text(
                            text = "Ketik angka jam dan menit lalu tekan $confirmLabel",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.TextSecondary,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            // Bottom action buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    Text("Batal", color = ShoFastColors.TextSecondary)
                }
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = onConfirmClick,
                    shape = ShoFastShapeTokens.CtaButton,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ShoFastColors.ShoFastRed,
                        contentColor = ShoFastColors.SurfaceWhite,
                    ),
                ) {
                    Text(
                        text = confirmLabel,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}

@Composable
private fun WheelNumberColumn(
    listState: LazyListState,
    centeredIndex: Int,
    valueCount: Int,
    itemHeight: Dp,
    onCenterTapped: () -> Unit,
    onAdjacentTapped: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val snapFlingBehavior = rememberSnapFlingBehavior(lazyListState = listState)

    LazyColumn(
        state = listState,
        flingBehavior = snapFlingBehavior,
        contentPadding = PaddingValues(vertical = itemHeight),
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.height(itemHeight * 3),
    ) {
        items(count = TimeWheelLogic.totalLoopItems(valueCount)) { index ->
            val value = TimeWheelLogic.valueForIndex(index, valueCount)
            val isCentered = index == centeredIndex
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(itemHeight)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        if (isCentered) {
                            onCenterTapped()
                        } else {
                            onAdjacentTapped(index)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = TimeWheelLogic.formatTwoDigits(value),
                    style = TextStyle(
                        fontFamily = PlusJakartaSansFontFamily,
                        fontWeight = if (isCentered) FontWeight.Bold else FontWeight.Medium,
                        fontSize = if (isCentered) 34.sp else 24.sp,
                        color = if (isCentered) {
                            ShoFastColors.TextPrimary
                        } else {
                            ShoFastColors.TextMuted.copy(alpha = 0.6f)
                        },
                    ),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun ManualTimeDigitBox(
    value: String,
    isFocused: Boolean,
    focusRequester: FocusRequester,
    imeAction: ImeAction,
    onFocusChanged: (Boolean) -> Unit,
    onValueChanged: (String) -> Unit,
    onImeAction: () -> Unit,
) {
    val borderWidth = if (isFocused) 1.5.dp else 1.dp
    val borderColor = if (isFocused) ShoFastColors.ShoFastRed else ShoFastColors.BorderSubtle
    val containerColor = if (isFocused) ShoFastColors.ShoFastRedSoft.copy(alpha = 0.45f) else ShoFastColors.InputBackground

    // Keep cursor at the end without resetting selection on every recomposition
    var fieldValue by remember(value) {
        mutableStateOf(
            TextFieldValue(
                text = value,
                selection = TextRange(value.length),
            ),
        )
    }

    Box(
        modifier = Modifier
            .width(96.dp)
            .height(68.dp)
            .clip(ShoFastShapeTokens.Input)
            .background(containerColor)
            .border(borderWidth, borderColor, ShoFastShapeTokens.Input)
            .clickable { focusRequester.requestFocus() },
        contentAlignment = Alignment.Center,
    ) {
        BasicTextField(
            value = fieldValue,
            onValueChange = { updated ->
                val cleaned = TimeWheelLogic.sanitizeTimeDigits(updated.text)
                fieldValue = updated.copy(
                    text = cleaned,
                    selection = TextRange(cleaned.length),
                )
                onValueChanged(cleaned)
            },
            singleLine = true,
            cursorBrush = SolidColor(ShoFastColors.ShoFastRed),
            textStyle = TextStyle(
                fontFamily = PlusJakartaSansFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 34.sp,
                color = ShoFastColors.TextPrimary,
                textAlign = TextAlign.Center,
            ),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Number,
                imeAction = imeAction,
            ),
            keyboardActions = KeyboardActions(
                onNext = { onImeAction() },
                onDone = { onImeAction() },
            ),
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(focusRequester)
                .onFocusChanged { focusState ->
                    onFocusChanged(focusState.isFocused)
                    if (focusState.isFocused) {
                        fieldValue = fieldValue.copy(selection = TextRange(0, fieldValue.text.length))
                    }
                },
            decorationBox = { innerTextField ->
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    if (fieldValue.text.isEmpty()) {
                        Text(
                            text = "00",
                            style = TextStyle(
                                fontFamily = PlusJakartaSansFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 34.sp,
                                color = ShoFastColors.TextMuted.copy(alpha = 0.5f),
                                textAlign = TextAlign.Center,
                            ),
                        )
                    }
                    innerTextField()
                }
            },
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun SamsungStyleTimePickerScrollPreview() {
    ShoFastTheme {
        SamsungStyleTimePickerDialog(
            title = "Pilih Jam Posting (WIB)",
            initialHour = 8,
            initialMinute = 15,
            confirmLabel = "Simpan Jam",
            onDismiss = {},
            onConfirm = { _, _ -> },
            initialManualMode = false,
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun SamsungStyleTimePickerManualPreview() {
    ShoFastTheme {
        SamsungStyleTimePickerDialog(
            title = "Pilih Jam Mulai (WIB)",
            initialHour = 8,
            initialMinute = 15,
            confirmLabel = "Simpan",
            onDismiss = {},
            onConfirm = { _, _ -> },
            initialManualMode = true,
        )
    }
}
