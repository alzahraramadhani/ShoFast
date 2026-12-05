package com.shofast.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

private val ShoFastLightColorScheme = lightColorScheme(
    primary = ShoFastColors.ShoFastRed,
    onPrimary = ShoFastColors.SurfaceWhite,
    primaryContainer = ShoFastColors.ShoFastRedSoft,
    onPrimaryContainer = ShoFastColors.ShoFastRed,
    secondary = ShoFastColors.NavDarkPill,
    onSecondary = ShoFastColors.SurfaceWhite,
    secondaryContainer = ShoFastColors.InputBackground,
    onSecondaryContainer = ShoFastColors.TextPrimary,
    tertiary = ShoFastColors.StatusGreen,
    onTertiary = ShoFastColors.SurfaceWhite,
    tertiaryContainer = ShoFastColors.StatusGreenBg,
    onTertiaryContainer = ShoFastColors.StatusGreen,
    background = ShoFastColors.BackgroundCream,
    onBackground = ShoFastColors.TextPrimary,
    surface = ShoFastColors.SurfaceWhite,
    onSurface = ShoFastColors.TextPrimary,
    surfaceVariant = ShoFastColors.InputBackground,
    onSurfaceVariant = ShoFastColors.TextSecondary,
    outline = ShoFastColors.BorderSubtle,
    outlineVariant = ShoFastColors.DividerSubtle,
    error = ShoFastColors.ShoFastRedBatchAccent,
    onError = ShoFastColors.SurfaceWhite,
)

@Composable
fun ShoFastTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = ShoFastLightColorScheme,
        typography = ShoFastTypography,
        shapes = ShoFastShapes,
        content = content,
    )
}
