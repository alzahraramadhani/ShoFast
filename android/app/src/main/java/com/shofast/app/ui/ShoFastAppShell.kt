package com.shofast.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.shofast.app.ui.components.FloatingBottomNavBar
import com.shofast.app.ui.components.ShoFastTopBar
import com.shofast.app.ui.navigation.ShoFastBottomTab
import com.shofast.app.ui.navigation.ShoFastNavHost
import com.shofast.app.ui.navigation.ShoFastRoutes
import com.shofast.app.ui.theme.ShoFastColors

@Composable
fun ShoFastAppShell(
    unreadErrorCount: Int = 0,
    activeQueueCount: Int = 0,
    onOpenServerPairing: () -> Unit = {},
    onOpenPermissionChecker: () -> Unit = {},
    onNotificationClick: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val showGlobalChrome = currentRoute != ShoFastRoutes.BATCH

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = ShoFastColors.BackgroundCream,
        topBar = {
            if (showGlobalChrome) {
                ShoFastTopBar(
                    unreadNotificationCount = unreadErrorCount,
                    onNotificationClick = onNotificationClick,
                    onAvatarClick = onOpenServerPairing,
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
                onOpenServerPairing = onOpenServerPairing,
                onOpenPermissionChecker = onOpenPermissionChecker,
            )
        }
    }
}
