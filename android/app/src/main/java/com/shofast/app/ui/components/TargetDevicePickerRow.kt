package com.shofast.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.shofast.app.data.local.PairedDeviceSummary
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens

/**
 * Compact target device selector chips (e.g., Samsung A53 / Samsung A54) reused in Studio & Batch.
 */
@Composable
fun TargetDevicePickerRow(
    devices: List<PairedDeviceSummary>,
    selectedDeviceId: String?,
    currentDeviceId: String?,
    onSelectDevice: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (devices.isEmpty()) return

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "Target Perangkat Eksekutor",
            style = MaterialTheme.typography.labelMedium,
            color = ShoFastColors.TextSecondary,
        )
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(end = 4.dp),
        ) {
            items(devices, key = { it.id }) { device ->
                val selected = device.id == selectedDeviceId
                val isThisPhone = device.id == currentDeviceId
                val label = buildString {
                    append(device.deviceName.ifBlank { "HP ${device.id.take(6)}" })
                    if (isThisPhone) append(" • HP Ini")
                }

                Surface(
                    shape = ShoFastShapeTokens.Pill,
                    color = if (selected) ShoFastColors.ShoFastRedSoft else ShoFastColors.SurfaceWhite,
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (selected) ShoFastColors.ShoFastRed else ShoFastColors.BorderSubtle,
                    ),
                    modifier = Modifier.clickable { onSelectDevice(device.id) },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = if (selected) Icons.Rounded.CheckCircle else Icons.Rounded.Smartphone,
                            contentDescription = null,
                            tint = if (selected) ShoFastColors.ShoFastRed else ShoFastColors.TextSecondary,
                            modifier = Modifier.size(15.dp),
                        )
                        Column {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) ShoFastColors.ShoFastRed else ShoFastColors.TextPrimary,
                            )
                            if (device.shopeeAccountLabel.isNotBlank()) {
                                Text(
                                    text = device.shopeeAccountLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (selected) {
                                        ShoFastColors.ShoFastRed.copy(alpha = 0.85f)
                                    } else {
                                        ShoFastColors.TextMicro
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
