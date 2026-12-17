package com.shofast.app.ui.navigation

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.shofast.app.ui.batch.BatchScreen
import com.shofast.app.ui.home.HomeScreen
import com.shofast.app.ui.queue.QueueScreen
import com.shofast.app.ui.studio.StudioScreen

@Composable
fun ShoFastNavHost(
    navController: NavHostController,
    contentPadding: PaddingValues,
    onOpenServerPairing: () -> Unit,
    onOpenPermissionChecker: () -> Unit,
    dndAppsCount: Int = 0,
    onOpenDndApps: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    NavHost(
        navController = navController,
        startDestination = ShoFastRoutes.HOME,
        modifier = modifier
            .fillMaxSize()
            .padding(contentPadding)
            .consumeWindowInsets(contentPadding),
    ) {
        composable(ShoFastRoutes.HOME) {
            HomeScreen(
                onOpenPermissionChecker = onOpenPermissionChecker,
                onOpenServerPairing = onOpenServerPairing,
                dndAppsCount = dndAppsCount,
                onOpenDndApps = onOpenDndApps,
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
            QueueScreen(
                onOpenPermissionChecker = onOpenPermissionChecker,
                onNavigateToStudioCreate = {
                    navController.navigate(ShoFastRoutes.STUDIO) {
                        popUpTo(navController.graph.findStartDestination().id) {
                            saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
                onEditQueueItem = { queueId ->
                    navController.navigate(ShoFastRoutes.studioEditRoute(queueId)) {
                        launchSingleTop = true
                    }
                },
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
