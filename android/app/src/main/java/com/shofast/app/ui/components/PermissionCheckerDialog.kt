package com.shofast.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.shofast.app.BuildConfig
import com.shofast.app.domain.permissions.DevicePermissionChecker
import com.shofast.app.domain.permissions.PermissionStatusItem
import com.shofast.app.domain.permissions.ShoFastPermissionType
import com.shofast.app.service.DebugInspectorTriggerResult
import com.shofast.app.service.ShoFastAccessibilityService
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens

@Composable
fun PermissionCheckerDialog(
    onDismiss: () -> Unit,
    checker: DevicePermissionChecker = remember { DevicePermissionChecker() },
) {
    val context = LocalContext.current
    var report by remember { mutableStateOf(checker.inspect(context)) }
    var debugInspectorFeedback by remember { mutableStateOf<String?>(null) }

    // Re-evaluate automatically when user returns from Android Settings
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        report = checker.inspect(context)
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 620.dp),
            shape = ShoFastShapeTokens.Card,
            color = ShoFastColors.SurfaceWhite,
            border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Kesehatan 5 Izin & OneUI",
                            style = MaterialTheme.typography.titleMedium,
                            color = ShoFastColors.TextPrimary,
                        )
                        Text(
                            text = if (report.allGranted) {
                                "Semua izin aktif — perangkat siap Autopilot"
                            } else {
                                "${report.grantedCount}/${report.totalCount} izin aktif"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (report.allGranted) ShoFastColors.StatusGreen else ShoFastColors.ShoFastRed,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(ShoFastShapeTokens.Pill)
                            .background(
                                if (report.allGranted) ShoFastColors.StatusGreenBg else ShoFastColors.ShoFastRedSoft,
                            )
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = "${report.grantedCount}/${report.totalCount}",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (report.allGranted) ShoFastColors.StatusGreen else ShoFastColors.ShoFastRed,
                        )
                    }
                }

                // Samsung OneUI Android 13+ Allow Restricted Settings Guidance
                if (report.needsRestrictedSettingsGuide) {
                    Surface(
                        shape = ShoFastShapeTokens.Input,
                        color = ShoFastColors.ShoFastRedSoft,
                        border = BorderStroke(1.dp, ShoFastColors.ShoFastRed.copy(alpha = 0.25f)),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Shield,
                                    contentDescription = null,
                                    tint = ShoFastColors.ShoFastRed,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = "Panduan Sideload Android 13+ / Samsung OneUI",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = ShoFastColors.ShoFastRed,
                                )
                            }
                            Text(
                                text = "1. Buka Info Aplikasi ShoFast.\n" +
                                    "2. Ketuk menu titik tiga (⋮) di pojok kanan atas.\n" +
                                    "3. Pilih 'Izinkan pengaturan terbatas' (Allow restricted settings).\n" +
                                    "4. Kembali ke sini lalu aktifkan Accessibility Service.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = ShoFastColors.TextPrimary,
                            )
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        context.startActivity(checker.buildAppInfoIntent(context))
                                    }
                                },
                                shape = ShoFastShapeTokens.Input,
                                border = BorderStroke(1.dp, ShoFastColors.ShoFastRed),
                            ) {
                                Text(
                                    text = "Buka Info Aplikasi",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = ShoFastColors.ShoFastRed,
                                )
                            }
                        }
                    }
                }

                report.items.forEach { item ->
                    PermissionRowCard(
                        item = item,
                        onOpenSettings = { type ->
                            runCatching {
                                context.startActivity(checker.buildSettingsIntent(context, type))
                            }.onFailure {
                                runCatching {
                                    context.startActivity(checker.buildAppInfoIntent(context))
                                }
                            }
                        },
                    )
                }

                // Debug-only Live Shopee Node Inspector (no USB cable needed; saves <= 4 KB PII-redacted dump to automation_logs)
                if (BuildConfig.DEBUG) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = ShoFastShapeTokens.Input,
                        color = ShoFastColors.BackgroundCream,
                        border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Live Shopee Node Inspector (Debug)",
                                style = MaterialTheme.typography.titleSmall,
                                color = ShoFastColors.TextPrimary,
                            )
                            Text(
                                text = "Tangkap struktur UI com.shopee.id ter-redaksi PII (<= 4 KB) langsung ke Log tanpa kabel USB.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = ShoFastColors.TextSecondary,
                            )
                            OutlinedButton(
                                onClick = {
                                    debugInspectorFeedback = when (val res = ShoFastAccessibilityService.triggerDebugInspectorFromUi()) {
                                        is DebugInspectorTriggerResult.CapturedImmediately ->
                                            "Dump Shopee (${res.byteSize} B) tersimpan di Log."

                                        DebugInspectorTriggerResult.ArmedForNextShopeeScreen ->
                                            "Inspector aktif — buka halaman Shopee Video sekarang, dump otomatis masuk ke Log."

                                        DebugInspectorTriggerResult.ServiceNotConnected ->
                                            "Aktifkan Accessibility Service ShoFast terlebih dahulu."

                                        DebugInspectorTriggerResult.NotDebugBuild -> null
                                    }
                                },
                                shape = ShoFastShapeTokens.Input,
                                border = BorderStroke(1.dp, ShoFastColors.NavDarkPill),
                            ) {
                                Text(
                                    text = "Inspeksi Node Shopee",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = ShoFastColors.NavDarkPill,
                                )
                            }
                            debugInspectorFeedback?.let { feedback ->
                                Text(
                                    text = feedback,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ShoFastColors.ShoFastRed,
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = { report = checker.inspect(context) },
                    ) {
                        Text("Muat Ulang", color = ShoFastColors.TextSecondary)
                    }
                    Button(
                        onClick = onDismiss,
                        shape = ShoFastShapeTokens.CtaButton,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ShoFastColors.NavDarkPill,
                            contentColor = ShoFastColors.SurfaceWhite,
                        ),
                    ) {
                        Text("Tutup", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionRowCard(
    item: PermissionStatusItem,
    onOpenSettings: (ShoFastPermissionType) -> Unit,
) {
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
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(
                                if (item.isGranted) ShoFastColors.StatusGreenBg else ShoFastColors.ShoFastRedSoft,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (item.isGranted) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = if (item.isGranted) ShoFastColors.StatusGreen else ShoFastColors.ShoFastRed,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = item.type.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = ShoFastColors.TextPrimary,
                    )
                }

                if (item.isGranted) {
                    Box(
                        modifier = Modifier
                            .clip(ShoFastShapeTokens.Pill)
                            .background(ShoFastColors.StatusGreenBg)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = "Aktif",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.StatusGreen,
                        )
                    }
                } else {
                    TextButton(onClick = { onOpenSettings(item.type) }) {
                        Text(
                            text = "Aktifkan >",
                            style = MaterialTheme.typography.labelMedium,
                            color = ShoFastColors.ShoFastRed,
                        )
                    }
                }
            }

            Text(
                text = item.type.description,
                style = MaterialTheme.typography.bodyMedium,
                color = ShoFastColors.TextSecondary,
            )

            if (!item.hint.isNullOrBlank()) {
                Text(
                    text = item.hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = ShoFastColors.ShoFastRed,
                )
            }
        }
    }
}
