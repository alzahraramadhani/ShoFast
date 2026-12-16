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
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.shofast.app.ui.batch.BatchScreen
import com.shofast.app.ui.home.HomeScreen
import com.shofast.app.ui.studio.StudioScreen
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
            HomeScreen(
                onOpenPermissionChecker = onOpenPermissionChecker,
                onOpenServerPairing = onOpenServerPairing,
                onNavigateToStudio = {
                    navController.navigate(ShoFastRoutes.STUDIO) {
                        popUpTo(navController.graph.findStartDestination().id) {
                            saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
                onNavigateToBatch = {
                    navController.navigate(ShoFastRoutes.BATCH) {
                        launchSingleTop = true
                    }
                },
                onEditQueueItem = { queueId ->
                    navController.navigate(ShoFastRoutes.studioEditRoute(queueId)) {
                        launchSingleTop = true
                    }
                },
            )
        }
        composable(ShoFastRoutes.STUDIO) {
            StudioScreen(
                onOpenPermissionChecker = onOpenPermissionChecker,
                onSavedNavigateToQueue = {
                    navController.navigate(ShoFastRoutes.QUEUE) {
                        popUpTo(navController.graph.findStartDestination().id) {
                            saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
            )
        }
        composable(
            route = ShoFastRoutes.STUDIO_EDIT,
            arguments = listOf(
                navArgument(ShoFastRoutes.STUDIO_EDIT_ARG) { type = NavType.StringType },
            ),
        ) {
            StudioScreen(
                onOpenPermissionChecker = onOpenPermissionChecker,
                onNavigateBack = { navController.popBackStack() },
                onSavedNavigateToQueue = { navController.popBackStack() },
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
            BatchScreen(
                onNavigateBack = { navController.popBackStack() },
                onNavigateToQueue = {
                    navController.navigate(ShoFastRoutes.QUEUE) {
                        popUpTo(navController.graph.findStartDestination().id) {
                            saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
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
