package com.shofast.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shofast.app.ui.navigation.ShoFastBottomTab
import com.shofast.app.ui.theme.ShoFastColors
import com.shofast.app.ui.theme.ShoFastShapeTokens
import com.shofast.app.ui.theme.ShoFastTheme

/**
 * Floating dark capsule bottom navigation bar matching the 4 Figma designs (`#161719`).
 * Strictly 3 tabs: Home, Studio, Antrean (no Komisi tab per AGENTS.md Anti-Bot Rule #2).
 */
@Composable
fun FloatingBottomNavBar(
    currentRoute: String?,
    activeQueueCount: Int,
    onSelectTab: (ShoFastBottomTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp),
            shape = ShoFastShapeTokens.FloatingNavPill,
            color = ShoFastColors.NavDarkPill,
            shadowElevation = 8.dp,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ShoFastBottomTab.entries.forEach { tab ->
                    val selected = currentRoute == tab.route ||
                        (tab == ShoFastBottomTab.STUDIO && currentRoute?.startsWith("${tab.route}/") == true)
                    val badgeCount = if (tab == ShoFastBottomTab.QUEUE) activeQueueCount else 0
                    FloatingNavTabItem(
                        label = tab.label,
                        icon = tab.icon(),
                        selected = selected,
                        badgeCount = badgeCount,
                        onClick = { onSelectTab(tab) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun FloatingNavTabItem(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    badgeCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val contentColor = if (selected) ShoFastColors.SurfaceWhite else ShoFastColors.TextMuted
    val pillBg = if (selected) ShoFastColors.ShoFastRed else ShoFastColors.NavDarkPill

    Box(
        modifier = modifier
            .height(48.dp)
            .clip(ShoFastShapeTokens.Pill)
            .background(pillBg)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(contentAlignment = Alignment.TopEnd) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = contentColor,
                    modifier = Modifier.size(20.dp),
                )
                if (badgeCount > 0) {
                    Box(
                        modifier = Modifier
                            .offset(x = 10.dp, y = (-5).dp)
                            .clip(CircleShape)
                            .background(
                                if (selected) ShoFastColors.SurfaceWhite else ShoFastColors.ShoFastRed,
                            )
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (badgeCount > 99) "99+" else badgeCount.toString(),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                            color = if (selected) ShoFastColors.ShoFastRed else ShoFastColors.SurfaceWhite,
                        )
                    }
                }
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = contentColor,
            )
        }
    }
}

private fun ShoFastBottomTab.icon(): ImageVector = when (this) {
    ShoFastBottomTab.HOME -> Icons.Rounded.Home
    ShoFastBottomTab.STUDIO -> Icons.Rounded.AutoFixHigh
    ShoFastBottomTab.QUEUE -> Icons.AutoMirrored.Rounded.ViewList
}

@Preview(showBackground = true)
@Composable
private fun FloatingBottomNavBarPreview() {
    ShoFastTheme {
        FloatingBottomNavBar(
            currentRoute = ShoFastBottomTab.HOME.route,
            activeQueueCount = 5,
            onSelectTab = {},
        )
    }
}
