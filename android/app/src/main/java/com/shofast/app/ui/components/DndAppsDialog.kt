package com.shofast.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DoNotDisturbOn
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens

@Composable
fun DndAppsDialog(
    onDismiss: () -> Unit,
    viewModel: DndAppsViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    // Re-check Usage Access permission automatically when user returns from Android Settings
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshUsagePermission()
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp),
            shape = ShoFastShapeTokens.Card,
            color = ShoFastColors.SurfaceWhite,
            border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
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
                        Icon(
                            imageVector = Icons.Rounded.DoNotDisturbOn,
                            contentDescription = null,
                            tint = ShoFastColors.ShoFastRed,
                            modifier = Modifier.size(22.dp),
                        )
                        Column {
                            Text(
                                text = "Aplikasi Jangan Ganggu",
                                style = MaterialTheme.typography.titleMedium,
                                color = ShoFastColors.TextPrimary,
                            )
                            Text(
                                text = "Autopilot otomatis tunda sampai aplikasi dipilih ditutup.",
                                style = MaterialTheme.typography.labelSmall,
                                color = ShoFastColors.TextSecondary,
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .clip(ShoFastShapeTokens.Pill)
                            .background(
                                if (state.selectedCount > 0) ShoFastColors.StatusGreenBg else ShoFastColors.InputBackground,
                            )
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = "${state.selectedCount} dipilih",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (state.selectedCount > 0) ShoFastColors.StatusGreen else ShoFastColors.TextSecondary,
                        )
                    }
                }

                if (!state.hasUsageStatsPermission) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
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
                                    text = "Izin Akses Penggunaan Diperlukan",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = ShoFastColors.ShoFastRed,
                                )
                            }
                            Text(
                                text = if (state.needsRestrictedSettingsHint) {
                                    "Aktifkan 'Akses data penggunaan' (Usage Access) untuk ShoFast agar aplikasi penting di layar dapat dideteksi. " +
                                        "Jika tombol redup di Android 13+: buka Info Aplikasi → ⋮ → Izinkan pengaturan terbatas."
                                } else {
                                    "Aktifkan 'Akses data penggunaan' (Usage Access) untuk ShoFast agar aplikasi penting di layar dapat dideteksi."
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = ShoFastColors.TextPrimary,
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(viewModel.buildUsageAccessSettingsIntent())
                                        }.onFailure {
                                            runCatching {
                                                context.startActivity(viewModel.buildFallbackUsageAccessIntent())
                                            }.onFailure {
                                                runCatching {
                                                    context.startActivity(viewModel.buildAppInfoIntent())
                                                }
                                            }
                                        }
                                    },
                                    shape = ShoFastShapeTokens.Input,
                                    border = BorderStroke(1.dp, ShoFastColors.ShoFastRed),
                                ) {
                                    Text(
                                        text = "Aktifkan Akses Penggunaan >",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = ShoFastColors.ShoFastRed,
                                    )
                                }
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = state.searchQuery,
                    onValueChange = viewModel::onSearchQueryChanged,
                    placeholder = {
                        Text(
                            text = "Cari aplikasi (Banking, Maps, Kamera, Game)...",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = null,
                            tint = ShoFastColors.TextSecondary,
                        )
                    },
                    trailingIcon = {
                        if (state.searchQuery.isNotEmpty()) {
                            IconButton(onClick = { viewModel.onSearchQueryChanged("") }) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Hapus pencarian",
                                    tint = ShoFastColors.TextSecondary,
                                )
                            }
                        }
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

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 320.dp),
                ) {
                    when {
                        state.isLoading -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(160.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(
                                    color = ShoFastColors.ShoFastRed,
                                    modifier = Modifier.size(28.dp),
                                )
                            }
                        }

                        state.apps.isEmpty() -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(120.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = if (state.searchQuery.isBlank()) {
                                        "Tidak ada aplikasi terpasang yang dapat dipilih."
                                    } else {
                                        "Tidak ada aplikasi yang cocok dengan \"${state.searchQuery}\"."
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = ShoFastColors.TextSecondary,
                                )
                            }
                        }

                        else -> {
                            LazyColumn(
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                items(
                                    items = state.apps,
                                    key = { it.packageName },
                                ) { app ->
                                    DndAppPickerRow(
                                        item = app,
                                        onToggle = { viewModel.toggleApp(app.packageName) },
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (state.selectedCount > 0) {
                        TextButton(onClick = viewModel::clearAll) {
                            Text(
                                text = "Hapus Semua",
                                style = MaterialTheme.typography.labelMedium,
                                color = ShoFastColors.ShoFastRed,
                            )
                        }
                    } else {
                        Spacer(modifier = Modifier.size(1.dp))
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
private fun DndAppPickerRow(
    item: InstalledAppItem,
    onToggle: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle),
        shape = ShoFastShapeTokens.Input,
        color = if (item.isSelected) ShoFastColors.ShoFastRedSoft.copy(alpha = 0.45f) else ShoFastColors.BackgroundCream,
        border = BorderStroke(
            1.dp,
            if (item.isSelected) ShoFastColors.ShoFastRed.copy(alpha = 0.35f) else ShoFastColors.BorderSubtle,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(
                checked = item.isSelected,
                onCheckedChange = { onToggle() },
                colors = CheckboxDefaults.colors(
                    checkedColor = ShoFastColors.ShoFastRed,
                    checkmarkColor = ShoFastColors.SurfaceWhite,
                ),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = item.appName,
                        style = MaterialTheme.typography.titleSmall,
                        color = ShoFastColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (!item.categoryHint.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(ShoFastShapeTokens.Pill)
                                .background(ShoFastColors.SurfaceWhite)
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = item.categoryHint,
                                style = MaterialTheme.typography.labelSmall,
                                color = ShoFastColors.TextSecondary,
                            )
                        }
                    }
                }
                Text(
                    text = item.packageName,
                    style = MaterialTheme.typography.labelSmall,
                    color = ShoFastColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
