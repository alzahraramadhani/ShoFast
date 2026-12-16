package com.shofast.app.ui.studio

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
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ShoppingBag
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.unit.dp
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddProductBottomSheet(
    currentCount: Int,
    maxCount: Int,
    isResolving: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onSubmitShopeeUrl: (String) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val clipboardManager = LocalClipboardManager.current
    var shopeeUrl by remember { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = ShoFastColors.SurfaceWhite,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ShoppingBag,
                        contentDescription = null,
                        tint = ShoFastColors.ShoFastRed,
                        modifier = Modifier.size(20.dp),
                    )
                    Column {
                        Text(
                            text = "Tambah Produk Affiliate",
                            style = MaterialTheme.typography.titleMedium,
                            color = ShoFastColors.TextPrimary,
                        )
                        Text(
                            text = "Slot keranjang: $currentCount/$maxCount produk",
                            style = MaterialTheme.typography.labelSmall,
                            color = ShoFastColors.TextSecondary,
                        )
                    }
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Tutup",
                        tint = ShoFastColors.TextSecondary,
                    )
                }
            }

            Text(
                text = "Tempel tautan produk Shopee (shopee.co.id atau shortlink s.shopee.co.id / shp.ee).",
                style = MaterialTheme.typography.bodyMedium,
                color = ShoFastColors.TextSecondary,
            )

            OutlinedTextField(
                value = shopeeUrl,
                onValueChange = { shopeeUrl = it },
                placeholder = {
                    Text(
                        text = "https://s.shopee.co.id/... atau https://shopee.co.id/...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = ShoFastColors.TextMuted,
                    )
                },
                trailingIcon = {
                    IconButton(
                        onClick = {
                            val clip = runCatching { clipboardManager.getText()?.text }.getOrNull()?.trim()
                            if (!clip.isNullOrEmpty()) {
                                shopeeUrl = clip
                            }
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentPaste,
                            contentDescription = "Tempel tautan Shopee",
                            tint = ShoFastColors.ShoFastRed,
                        )
                    }
                },
                singleLine = true,
                isError = !errorMessage.isNullOrBlank(),
                shape = ShoFastShapeTokens.Input,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = ShoFastColors.InputBackground,
                    unfocusedContainerColor = ShoFastColors.InputBackground,
                    focusedBorderColor = ShoFastColors.ShoFastRed,
                    unfocusedBorderColor = ShoFastColors.BorderSubtle,
                ),
                modifier = Modifier.fillMaxWidth(),
            )

            if (!errorMessage.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ShoFastShapeTokens.Input)
                        .background(ShoFastColors.ShoFastRedSoft)
                        .padding(10.dp),
                ) {
                    Text(
                        text = errorMessage,
                        style = MaterialTheme.typography.labelSmall,
                        color = ShoFastColors.ShoFastRedBatchAccent,
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Button(
                onClick = { onSubmitShopeeUrl(shopeeUrl) },
                enabled = !isResolving && shopeeUrl.isNotBlank() && currentCount < maxCount,
                shape = ShoFastShapeTokens.CtaButton,
                colors = ButtonDefaults.buttonColors(
                    containerColor = ShoFastColors.ShoFastRed,
                    contentColor = ShoFastColors.SurfaceWhite,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
            ) {
                if (isResolving) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = ShoFastColors.SurfaceWhite,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Mengambil Info Produk...", style = MaterialTheme.typography.labelLarge)
                } else {
                    Text("Ambil & Tambah ke Keranjang", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}
