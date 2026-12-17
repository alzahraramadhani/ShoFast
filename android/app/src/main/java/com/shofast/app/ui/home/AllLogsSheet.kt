package com.shofast.app.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shofast.app.data.local.LogEntity
import com.shofast.app.data.security.LogRedactor
import com.shofast.app.ui.common.ShoFastFormatters
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens
import kotlinx.coroutines.delay
import java.time.Instant

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AllLogsSheet(
    logs: List<LogEntity>,
    onDismiss: () -> Unit,
    onAcknowledgeRead: () -> Unit,
    nowInstant: Instant = Instant.now(),
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    LaunchedEffect(Unit) {
        onAcknowledgeRead()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = ShoFastColors.SurfaceWhite,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .padding(horizontal = 20.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Semua Log Aktivitas",
                        style = MaterialTheme.typography.titleMedium,
                        color = ShoFastColors.TextPrimary,
                    )
                    Text(
                        text = "Riwayat eksekusi & peringatan (data sensitif otomatis disensor)",
                        style = MaterialTheme.typography.bodyMedium,
                        color = ShoFastColors.TextSecondary,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Tutup log",
                        tint = ShoFastColors.TextSecondary,
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (logs.isEmpty()) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    shape = ShoFastShapeTokens.Input,
                    color = ShoFastColors.BackgroundCream,
                    border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Belum ada log aktivitas",
                            style = MaterialTheme.typography.titleSmall,
                            color = ShoFastColors.TextPrimary,
                        )
                        Text(
                            text = "Catatan unggahan, peringatan keranjang, dan error sistem akan muncul di sini.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = ShoFastColors.TextSecondary,
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(logs, key = { it.id }) { log ->
                        LogDetailCard(log = log, nowInstant = nowInstant)
                    }
                }
            }
        }
    }
}

@Composable
private fun LogDetailCard(
    log: LogEntity,
    nowInstant: Instant,
) {
    val clipboardManager = LocalClipboardManager.current
    var expandedDump by remember(log.id) { mutableStateOf(false) }
    var copied by remember(log.id) { mutableStateOf(false) }
    val visual = logStatusVisual(log.status)
    val safeMessage = remember(log.message) { LogRedactor.redact(log.message) }
    val safeDump = remember(log.debugNodeDump) {
        log.debugNodeDump?.takeIf { it.isNotBlank() }?.let { LogRedactor.redactNodeDump(it) }
    }

    LaunchedEffect(copied) {
        if (copied) {
            delay(2_000L)
            copied = false
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ShoFastShapeTokens.Input,
        color = ShoFastColors.BackgroundCream,
        border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(visual.bgColor),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = visual.icon,
                            contentDescription = null,
                            tint = visual.tintColor,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                    Text(
                        text = log.stepName,
                        style = MaterialTheme.typography.labelMedium,
                        color = ShoFastColors.TextPrimary,
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(ShoFastShapeTokens.Pill)
                        .background(visual.bgColor)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = visual.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = visual.tintColor,
                    )
                }
            }

            Text(
                text = safeMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = ShoFastColors.TextPrimary,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = ShoFastFormatters.formatLogTimestampWib(log.createdAt, nowInstant),
                    style = MaterialTheme.typography.labelSmall,
                    color = ShoFastColors.TextMicro,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (safeDump != null) {
                        Text(
                            text = if (expandedDump) "Sembunyikan Debug ▲" else "Lihat Debug (Disensor) ▼",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.ShoFastRed,
                            modifier = Modifier.clickable { expandedDump = !expandedDump },
                        )
                    }
                    Surface(
                        shape = ShoFastShapeTokens.Pill,
                        color = if (copied) ShoFastColors.StatusGreenBg else ShoFastColors.SurfaceWhite,
                        border = BorderStroke(
                            1.dp,
                            if (copied) ShoFastColors.StatusGreen.copy(alpha = 0.35f) else ShoFastColors.BorderSubtle,
                        ),
                        modifier = Modifier.clickable {
                            val payload = formatLogForClipboard(log = log, nowInstant = nowInstant)
                            clipboardManager.setText(AnnotatedString(payload))
                            copied = true
                        },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                contentDescription = "Salin log",
                                tint = if (copied) ShoFastColors.StatusGreen else ShoFastColors.TextPrimary,
                                modifier = Modifier.size(13.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = if (copied) "Tersalin" else "Salin",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (copied) ShoFastColors.StatusGreen else ShoFastColors.TextPrimary,
                            )
                        }
                    }
                }
            }

            if (expandedDump && safeDump != null) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = ShoFastShapeTokens.Input,
                    color = ShoFastColors.SurfaceWhite,
                    border = BorderStroke(1.dp, ShoFastColors.DividerSubtle),
                ) {
                    Text(
                        text = safeDump,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        ),
                        color = ShoFastColors.TextSecondary,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
        }
    }
}

internal fun formatLogForClipboard(
    log: LogEntity,
    nowInstant: Instant = Instant.now(),
): String = buildString {
    val label = logStatusVisual(log.status).label
    append('[').append(label).append("] ").append(log.stepName.trim())
    append('\n')
    append("Waktu: ").append(ShoFastFormatters.formatLogTimestampWib(log.createdAt, nowInstant))
    append('\n')
    append(LogRedactor.redact(log.message))
    val dump = log.debugNodeDump?.takeIf { it.isNotBlank() }
    if (dump != null) {
        append("\n\n--- Debug Node Dump ---\n")
        append(LogRedactor.redactNodeDump(dump))
    }
}

internal data class LogStatusVisual(
    val label: String,
    val icon: ImageVector,
    val tintColor: Color,
    val bgColor: Color,
)

internal fun logStatusVisual(status: String): LogStatusVisual = when (status.lowercase()) {
    "success" -> LogStatusVisual(
        label = "Berhasil",
        icon = Icons.Rounded.CheckCircle,
        tintColor = ShoFastColors.StatusGreen,
        bgColor = ShoFastColors.StatusGreenBg,
    )

    "error" -> LogStatusVisual(
        label = "Error",
        icon = Icons.Rounded.ErrorOutline,
        tintColor = ShoFastColors.ShoFastRed,
        bgColor = ShoFastColors.ShoFastRedSoft,
    )

    "warning" -> LogStatusVisual(
        label = "Peringatan",
        icon = Icons.Rounded.WarningAmber,
        tintColor = Color(0xFFB45309),
        bgColor = Color(0xFFFEF3C7),
    )

    else -> LogStatusVisual(
        label = "Info",
        icon = Icons.Rounded.Info,
        tintColor = ShoFastColors.TextSecondary,
        bgColor = ShoFastColors.InputBackground,
    )
}
