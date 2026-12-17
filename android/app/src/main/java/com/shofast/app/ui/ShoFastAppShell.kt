package com.shofast.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.shofast.app.ui.components.DndAppsDialog
import com.shofast.app.ui.components.FloatingBottomNavBar
import com.shofast.app.ui.components.PermissionCheckerDialog
import com.shofast.app.ui.components.ServerPairingDialog
import com.shofast.app.ui.components.ShoFastTopBar
import com.shofast.app.ui.home.AllLogsSheet
import com.shofast.app.ui.navigation.ShoFastBottomTab
import com.shofast.app.ui.navigation.ShoFastNavHost
import com.shofast.app.ui.navigation.ShoFastRoutes
import com.shofast.app.ui.theme.ShoFastColors

@Composable
fun ShoFastAppShell(
    modifier: Modifier = Modifier,
    viewModel: AppShellViewModel = hiltViewModel(),
) {
    val navController = rememberNavController()
    val lifecycleOwner = LocalLifecycleOwner.current
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val showGlobalChrome = currentRoute != ShoFastRoutes.BATCH

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.collectForegroundSseEvents()
        }
    }

    val activeQueueCount by viewModel.activeQueueCount.collectAsStateWithLifecycle()
    val unreadErrorCount by viewModel.unreadErrorCount.collectAsStateWithLifecycle()
    val allLogs by viewModel.allLogs.collectAsStateWithLifecycle()
    val dndAppsCount by viewModel.dndAppsCount.collectAsStateWithLifecycle()

    var showServerPairingDialog by rememberSaveable { mutableStateOf(false) }
    var showPermissionCheckerDialog by rememberSaveable { mutableStateOf(false) }
    var showDndAppsDialog by rememberSaveable { mutableStateOf(false) }
    var showGlobalLogsSheet by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = ShoFastColors.BackgroundCream,
        topBar = {
            if (showGlobalChrome) {
                ShoFastTopBar(
                    unreadNotificationCount = unreadErrorCount,
                    onNotificationClick = { showGlobalLogsSheet = true },
                    onAvatarClick = { showServerPairingDialog = true },
                )
            }
        },
        bottomBar = {
            if (showGlobalChrome) {
                FloatingBottomNavBar(
                    currentRoute = currentRoute,
                    activeQueueCount = activeQueueCount,
                    onSelectTab = { tab: ShoFastBottomTab ->
                        navController.navigate(tab.route) {
                            popUpTo(navController.graph.findStartDestination().id) {
                                saveState = true
                            }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                )
            }
        },
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize()) {
            ShoFastNavHost(
                navController = navController,
                contentPadding = innerPadding,
                dndAppsCount = dndAppsCount,
                onOpenServerPairing = { showServerPairingDialog = true },
                onOpenPermissionChecker = { showPermissionCheckerDialog = true },
                onOpenDndApps = { showDndAppsDialog = true },
            )
        }
    }

    if (showServerPairingDialog) {
        ServerPairingDialog(onDismiss = { showServerPairingDialog = false })
    }

    if (showPermissionCheckerDialog) {
        PermissionCheckerDialog(onDismiss = { showPermissionCheckerDialog = false })
    }

    if (showDndAppsDialog) {
        DndAppsDialog(onDismiss = { showDndAppsDialog = false })
    }

    if (showGlobalLogsSheet) {
        AllLogsSheet(
            logs = allLogs,
            onDismiss = { showGlobalLogsSheet = false },
            onAcknowledgeRead = viewModel::acknowledgeAllLogsRead,
        )
    }
}
