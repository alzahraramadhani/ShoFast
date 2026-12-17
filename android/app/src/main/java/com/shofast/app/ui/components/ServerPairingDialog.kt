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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.shofast.app.data.security.ServerTransportMode
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens

@Composable
fun ServerPairingDialog(
    onDismiss: () -> Unit,
    viewModel: ServerPairingViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var tokenVisible by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.reloadFromPrefs()
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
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
                Text(
                    text = "Pairing Server & Perangkat",
                    style = MaterialTheme.typography.titleMedium,
                    color = ShoFastColors.TextPrimary,
                )
                Text(
                    text = "Hubungkan HP ini (Samsung A53/A54) ke backend FastAPI melalui HTTPS (VPS / Tailscale Serve *.ts.net) atau DNS lokal (*.ts.net / *.local).",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ShoFastColors.TextSecondary,
                )

                // Current paired device label badge
                if (state.isPaired) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = ShoFastShapeTokens.Input,
                        color = ShoFastColors.StatusGreenBg,
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Smartphone,
                                contentDescription = null,
                                tint = ShoFastColors.StatusGreen,
                                modifier = Modifier.size(20.dp),
                            )
                            Column {
                                Text(
                                    text = state.pairedDeviceName.ifBlank { "Perangkat Terpairing" },
                                    style = MaterialTheme.typography.titleSmall,
                                    color = ShoFastColors.StatusGreen,
                                )
                                val subtitle = if (state.pairedShopeeAccountLabel.isNotBlank()) {
                                    "Akun Shopee: ${state.pairedShopeeAccountLabel}"
                                } else {
                                    "ID: ${state.pairedDeviceId.take(8)}..."
                                }
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ShoFastColors.TextPrimary,
                                )
                            }
                        }
                    }
                }

                // Server Base URL input
                OutlinedTextField(
                    value = state.serverUrl,
                    onValueChange = viewModel::onServerUrlChanged,
                    label = { Text("Server Base URL") },
                    placeholder = { Text("https://api.domain.com atau https://pc.tailnet.ts.net") },
                    supportingText = {
                        Text(
                            text = "Release APK memakai HTTPS / Tailscale (*.ts.net) / mDNS (*.local), bukan HTTP IP LAN mentah.",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.TextSecondary,
                        )
                    },
                    singleLine = true,
                    isError = state.urlError != null,
                    shape = ShoFastShapeTokens.Input,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = ShoFastColors.InputBackground,
                        unfocusedContainerColor = ShoFastColors.InputBackground,
                        focusedBorderColor = ShoFastColors.ShoFastRed,
                        unfocusedBorderColor = ShoFastColors.BorderSubtle,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                // Transport / URL status indicator
                if (state.urlError != null) {
                    Text(
                        text = state.urlError!!,
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.ShoFastRedBatchAccent,
                    )
                } else if (state.urlWarning != null) {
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
                            text = state.urlWarning!!,
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.ShoFastRed,
                        )
                    }
                } else if (state.transportMode == ServerTransportMode.HTTPS_PUBLIC ||
                    state.transportMode == ServerTransportMode.HTTPS_LOCAL_OR_TAILSCALE
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            tint = ShoFastColors.StatusGreen,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "Koneksi terenkripsi HTTPS tervalidasi.",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.StatusGreen,
                        )
                    }
                }

                // 256-bit Device Token input
                OutlinedTextField(
                    value = state.deviceToken,
                    onValueChange = viewModel::onDeviceTokenChanged,
                    label = { Text("Device Token (256-bit)") },
                    placeholder = { Text("Tempel token pairing perangkat") },
                    singleLine = true,
                    visualTransformation = if (tokenVisible) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { tokenVisible = !tokenVisible }) {
                            Icon(
                                imageVector = if (tokenVisible) {
                                    Icons.Rounded.VisibilityOff
                                } else {
                                    Icons.Rounded.Visibility
                                },
                                contentDescription = "Tampilkan/sembunyikan token",
                            )
                        }
                    },
                    shape = ShoFastShapeTokens.Input,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = ShoFastColors.InputBackground,
                        unfocusedContainerColor = ShoFastColors.InputBackground,
                        focusedBorderColor = ShoFastColors.ShoFastRed,
                        unfocusedBorderColor = ShoFastColors.BorderSubtle,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                // Strict HTTPS production toggle
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Mode Produksi Ketat (Wajib HTTPS)",
                            style = MaterialTheme.typography.titleSmall,
                            color = ShoFastColors.TextPrimary,
                        )
                        Text(
                            text = "Aktifkan setelah migrasi ke VPS Linux HTTPS 24/7.",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.TextSecondary,
                        )
                    }
                    Switch(
                        checked = state.strictHttpsOnly,
                        onCheckedChange = viewModel::onStrictHttpsToggled,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = ShoFastColors.SurfaceWhite,
                            checkedTrackColor = ShoFastColors.ShoFastRed,
                        ),
                    )
                }

                // Result banners
                if (!state.statusMessage.isNullOrBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(ShoFastShapeTokens.Input)
                            .background(ShoFastColors.StatusGreenBg)
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = ShoFastColors.StatusGreen,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = state.statusMessage!!,
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.StatusGreen,
                        )
                    }
                }

                if (!state.errorMessage.isNullOrBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(ShoFastShapeTokens.Input)
                            .background(ShoFastColors.ShoFastRedSoft)
                            .padding(10.dp),
                    ) {
                        Text(
                            text = state.errorMessage!!,
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.ShoFastRedBatchAccent,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))
                Button(
                    onClick = viewModel::testAndSavePairing,
                    enabled = !state.isTesting,
                    shape = ShoFastShapeTokens.CtaButton,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ShoFastColors.ShoFastRed,
                        contentColor = ShoFastColors.SurfaceWhite,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                ) {
                    if (state.isTesting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            color = ShoFastColors.SurfaceWhite,
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Text(
                            text = "Test Koneksi & Simpan",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (state.isPaired) {
                        OutlinedButton(
                            onClick = viewModel::clearPairing,
                            shape = ShoFastShapeTokens.Input,
                            border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
                        ) {
                            Text(
                                text = "Hapus Pairing",
                                style = MaterialTheme.typography.labelMedium,
                                color = ShoFastColors.ShoFastRed,
                            )
                        }
                    } else {
                        Spacer(modifier = Modifier.size(1.dp))
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Tutup", color = ShoFastColors.TextSecondary)
                    }
                }
            }
        }
    }
}
