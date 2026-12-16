package com.shofast.app.ui.batch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchLineParserTest {

    @Test
    fun parsesZeroOneSixSevenProductsBlankLinesAndDuplicatesCorrectly() {
        val sixProducts = (1..6).joinToString(", ") { "https://s.shopee.co.id/p$it" }
        val sevenProducts = (1..7).joinToString(", ") { "https://s.shopee.co.id/p$it" }

        val input = listOf(
            "", // blank line 1 ignored
            "https://vt.tiktok.com/vid1/ | https://s.shopee.co.id/only1", // line 2: 1 product (valid)
            "https://vt.tiktok.com/vid2/ | $sixProducts", // line 3: 6 products (valid)
            "https://vt.tiktok.com/vid3/ | ", // line 4: 0 products (invalid)
            "https://vt.tiktok.com/vid4/ | $sevenProducts", // line 5: 7 products (invalid)
            "https://vt.tiktok.com/vid1/ | https://shp.ee/dup1", // line 6: duplicate TikTok URL (valid + warning)
            "https://vt.tiktok.com/no-pipe", // line 7: missing '|' (invalid)
            "https://evil.com/vid | https://s.shopee.co.id/p1", // line 8: invalid TikTok domain (invalid)
            "https://vt.tiktok.com/vid9/ | https://shopee.co.id@evil.com/p", // line 9: userinfo spoofing (invalid)
        ).joinToString("\n")

        val report = BatchLineParser.parse(input)

        assertEquals(8, report.nonEmptyLineCount)
        assertEquals(3, report.validLines.size)
        assertEquals(5, report.invalidLines.size)
        assertEquals(1, report.duplicateCount)
        assertFalse(report.exceedsMaxLines)
        assertFalse(report.canSubmit)

        // Verify original 1-based line numbers preserved
        assertEquals(listOf(2, 3, 6), report.validLines.map { it.lineNumber })
        assertEquals(1, report.validLines[0].productUrls.size)
        assertEquals(6, report.validLines[1].productUrls.size)
        assertTrue(report.validLines[2].isDuplicateTikTokUrl)

        assertEquals(listOf(4, 5, 7, 8, 9), report.invalidLines.map { it.lineNumber })
        assertTrue(report.invalidLines[0].errorReason!!.contains("Minimal 1"))
        assertTrue(report.invalidLines[1].errorReason!!.contains("Maksimal 6"))
        assertTrue(report.invalidLines[2].errorReason!!.contains("'|'"))
    }

    @Test
    fun enforcesMax50LinesPerBatch() {
        val fiftyLines = (1..50).joinToString("\n") { idx ->
            "https://vt.tiktok.com/v$idx/ | https://s.shopee.co.id/p$idx"
        }
        val report50 = BatchLineParser.parse(fiftyLines)
        assertEquals(50, report50.validLines.size)
        assertFalse(report50.exceedsMaxLines)
        assertTrue(report50.canSubmit)

        val fiftyOneLines = "$fiftyLines\nhttps://vt.tiktok.com/v51/ | https://s.shopee.co.id/p51"
        val report51 = BatchLineParser.parse(fiftyOneLines)
        assertEquals(51, report51.nonEmptyLineCount)
        assertTrue(report51.exceedsMaxLines)
        assertFalse(report51.canSubmit)
    }

    @Test
    fun sampleBatchTextIs100PercentValid() {
        val report = BatchLineParser.parse(BatchLineParser.SAMPLE_BATCH_TEXT)
        assertEquals(3, report.validLines.size)
        assertTrue(report.invalidLines.isEmpty())
        assertTrue(report.canSubmit)
    }
}
