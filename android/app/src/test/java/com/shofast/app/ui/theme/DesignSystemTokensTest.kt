package com.shofast.app.ui.theme

import androidx.compose.ui.graphics.toArgb
import com.shofast.app.ui.navigation.ShoFastBottomTab
import com.shofast.app.ui.navigation.ShoFastRoutes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class DesignSystemTokensTest {

    @Test
    fun colorPaletteMatchesFigmaSvgHexTokens100Percent() {
        assertEquals(0xFFCD2F34.toInt(), ShoFastColors.ShoFastRed.toArgb())
        assertEquals(0xFFD62828.toInt(), ShoFastColors.ShoFastRedBatchAccent.toArgb())
        assertEquals(0xFFFDECEB.toInt(), ShoFastColors.ShoFastRedSoft.toArgb())
        assertEquals(0xFFFBF9F7.toInt(), ShoFastColors.BackgroundCream.toArgb())
        assertEquals(0xFFFFFFFF.toInt(), ShoFastColors.SurfaceWhite.toArgb())
        assertEquals(0xFFF4F1ED.toInt(), ShoFastColors.InputBackground.toArgb())
        assertEquals(0xFFF7F5F4.toInt(), ShoFastColors.BatchEditorBackground.toArgb())
        assertEquals(0xFF161719.toInt(), ShoFastColors.NavDarkPill.toArgb())
        assertEquals(0xFF2E7D32.toInt(), ShoFastColors.StatusGreen.toArgb())
        assertEquals(0xFFE8F5E9.toInt(), ShoFastColors.StatusGreenBg.toArgb())
        assertEquals(0xFF1E2022.toInt(), ShoFastColors.TextPrimary.toArgb())
        assertEquals(0xFF171717.toInt(), ShoFastColors.TextPrimaryBatch.toArgb())
        assertEquals(0xFF686E74.toInt(), ShoFastColors.TextSecondary.toArgb())
        assertEquals(0xFF7A7F85.toInt(), ShoFastColors.TextMicro.toArgb())
        assertEquals(0xFF9EA3A8.toInt(), ShoFastColors.TextMuted.toArgb())
        assertEquals(0xFFE5E5E5.toInt(), ShoFastColors.BorderSubtle.toArgb())
        assertEquals(0xFFEAEEF4.toInt(), ShoFastColors.DividerSubtle.toArgb())
    }

    @Test
    fun bottomNavigationStrictlyHasThreeTabsWithoutKomisiTab() {
        val tabs = ShoFastBottomTab.entries
        assertEquals(3, tabs.size)
        assertEquals(listOf("Home", "Studio", "Antrean"), tabs.map { it.label })
        assertEquals(
            listOf(ShoFastRoutes.HOME, ShoFastRoutes.STUDIO, ShoFastRoutes.QUEUE),
            tabs.map { it.route },
        )
        assertFalse(tabs.any { it.label.contains("komisi", ignoreCase = true) })
        assertFalse(tabs.any { it.route.contains("commission", ignoreCase = true) })
    }
}
