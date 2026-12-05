package com.shofast.app.ui.navigation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens

@Composable
fun ShoFastNavHost(
    navController: NavHostController,
    contentPadding: PaddingValues,
    onOpenServerPairing: () -> Unit,
    onOpenPermissionChecker: () -> Unit,
    modifier: Modifier = Modifier,
) {
    NavHost(
        navController = navController,
        startDestination = ShoFastRoutes.HOME,
        modifier = modifier
            .fillMaxSize()
            .padding(contentPadding),
    ) {
        composable(ShoFastRoutes.HOME) {
            PhaseFourShellPlaceholder(
                title = "Dashboard ShoFast",
                subtitle = "App Shell Phase 4 aktif. Layar penuh HomeScreen akan diimplementasikan di Phase 5.",
                primaryActionLabel = "Cek 5 Izin & OneUI",
                onPrimaryAction = onOpenPermissionChecker,
                secondaryActionLabel = "Pairing Server",
                onSecondaryAction = onOpenServerPairing,
            )
        }
        composable(ShoFastRoutes.STUDIO) {
            PhaseFourShellPlaceholder(
                title = "Content Studio",
                subtitle = "Route Studio siap. Implementasi StudioScreen dimulai di Phase 5.",
                primaryActionLabel = "Pengaturan Server",
                onPrimaryAction = onOpenServerPairing,
            )
        }
        composable(ShoFastRoutes.QUEUE) {
            PhaseFourShellPlaceholder(
                title = "Manajemen Antrean",
                subtitle = "Route Antrean siap (Room Offline DB & Sync aktif). Implementasi QueueScreen dimulai di Phase 5.",
                primaryActionLabel = "Cek Izin Perangkat",
                onPrimaryAction = onOpenPermissionChecker,
            )
        }
        composable(ShoFastRoutes.BATCH) {
            PhaseFourShellPlaceholder(
                title = "Batch Ingestion",
                subtitle = "Sub-route Batch siap. Implementasi BatchScreen dimulai di Phase 5.",
                primaryActionLabel = "Kembali",
                onPrimaryAction = { navController.popBackStack() },
            )
        }
    }
}

@Composable
private fun PhaseFourShellPlaceholder(
    title: String,
    subtitle: String,
    primaryActionLabel: String,
    onPrimaryAction: () -> Unit,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = ShoFastShapeTokens.Card,
            color = ShoFastColors.SurfaceWhite,
            border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
            shadowElevation = 2.dp,
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineMedium,
                    color = ShoFastColors.TextPrimary,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ShoFastColors.TextSecondary,
                )
                Spacer(modifier = Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onPrimaryAction,
                        shape = ShoFastShapeTokens.CtaButton,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ShoFastColors.ShoFastRed,
                            contentColor = ShoFastColors.SurfaceWhite,
                        ),
                    ) {
                        Text(text = primaryActionLabel, style = MaterialTheme.typography.labelLarge)
                    }
                    if (secondaryActionLabel != null && onSecondaryAction != null) {
                        OutlinedButton(
                            onClick = onSecondaryAction,
                            shape = ShoFastShapeTokens.CtaButton,
                            border = BorderStroke(1.dp, ShoFastColors.BorderSubtle),
                        ) {
                            Text(
                                text = secondaryActionLabel,
                                style = MaterialTheme.typography.labelLarge,
                                color = ShoFastColors.TextPrimary,
                            )
                        }
                    }
                }
            }
        }
    }
}
