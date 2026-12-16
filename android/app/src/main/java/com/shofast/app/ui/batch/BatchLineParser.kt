package com.shofast.app.ui.batch

import com.shofast.app.ui.common.ClientUrlValidationResult
import com.shofast.app.ui.common.ClientUrlValidator

data class ParsedBatchLine(
    val lineNumber: Int,
    val rawLine: String,
    val tiktokUrl: String? = null,
    val productUrls: List<String> = emptyList(),
    val errorReason: String? = null,
    val isDuplicateTikTokUrl: Boolean = false,
) {
    val isValid: Boolean
        get() = errorReason == null && !tiktokUrl.isNullOrBlank() && productUrls.size in 1..BatchLineParser.MAX_PRODUCTS_PER_LINE
}

data class BatchParseReport(
    val lines: List<ParsedBatchLine>,
    val validLines: List<ParsedBatchLine>,
    val invalidLines: List<ParsedBatchLine>,
    val duplicateCount: Int,
    val exceedsMaxLines: Boolean,
) {
    val nonEmptyLineCount: Int
        get() = lines.size

    val canSubmit: Boolean
        get() = validLines.isNotEmpty() && invalidLines.isEmpty() && !exceedsMaxLines
}

/**
 * Pure live parser for Batch Ingestion editor input:
 * `Link TikTok | Link Produk 1, Link Produk 2, ...` (1..6 Shopee products, max 50 lines).
 */
object BatchLineParser {

    const val MAX_BATCH_LINES = 50
    const val MAX_PRODUCTS_PER_LINE = 6
    const val MAX_RAW_LINE_LENGTH = 2000

    fun parse(rawInput: String): BatchParseReport {
        if (rawInput.isBlank()) {
            return BatchParseReport(
                lines = emptyList(),
                validLines = emptyList(),
                invalidLines = emptyList(),
                duplicateCount = 0,
                exceedsMaxLines = false,
            )
        }

        val rawLines = rawInput.split('\n')
        val parsed = mutableListOf<ParsedBatchLine>()
        val seenTikTokUrls = mutableSetOf<String>()
        var duplicateCount = 0

        rawLines.forEachIndexed { index, raw ->
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return@forEachIndexed
            val lineNo = index + 1

            if (trimmed.length > MAX_RAW_LINE_LENGTH) {
                parsed.add(
                    ParsedBatchLine(
                        lineNumber = lineNo,
                        rawLine = trimmed,
                        errorReason = "Baris terlalu panjang (maksimal $MAX_RAW_LINE_LENGTH karakter).",
                    ),
                )
                return@forEachIndexed
            }

            val pipeIdx = trimmed.indexOf('|')
            if (pipeIdx < 0) {
                parsed.add(
                    ParsedBatchLine(
                        lineNumber = lineNo,
                        rawLine = trimmed,
                        errorReason = "Wajib memakai pemisah '|' antara link TikTok dan link Shopee.",
                    ),
                )
                return@forEachIndexed
            }

            val rawTikTok = trimmed.substring(0, pipeIdx).trim()
            val rawProductsPart = trimmed.substring(pipeIdx + 1)
            val rawProductList = rawProductsPart
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            val tiktokValidation = ClientUrlValidator.validateTikTokUrl(rawTikTok)
            if (tiktokValidation is ClientUrlValidationResult.Invalid) {
                parsed.add(
                    ParsedBatchLine(
                        lineNumber = lineNo,
                        rawLine = trimmed,
                        errorReason = "TikTok: ${tiktokValidation.reason}",
                    ),
                )
                return@forEachIndexed
            }
            val validTikTokUrl = (tiktokValidation as ClientUrlValidationResult.Valid).normalizedUrl

            if (rawProductList.isEmpty()) {
                parsed.add(
                    ParsedBatchLine(
                        lineNumber = lineNo,
                        rawLine = trimmed,
                        tiktokUrl = validTikTokUrl,
                        errorReason = "Minimal 1 link produk Shopee wajib diisi setelah tanda '|'.",
                    ),
                )
                return@forEachIndexed
            }

            if (rawProductList.size > MAX_PRODUCTS_PER_LINE) {
                parsed.add(
                    ParsedBatchLine(
                        lineNumber = lineNo,
                        rawLine = trimmed,
                        tiktokUrl = validTikTokUrl,
                        errorReason = "Maksimal $MAX_PRODUCTS_PER_LINE link produk Shopee per baris (terdeteksi ${rawProductList.size}).",
                    ),
                )
                return@forEachIndexed
            }

            val validProducts = mutableListOf<String>()
            var productError: String? = null
            for ((prodIdx, prodUrl) in rawProductList.withIndex()) {
                when (val prodVal = ClientUrlValidator.validateShopeeUrl(prodUrl)) {
                    is ClientUrlValidationResult.Valid -> validProducts.add(prodVal.normalizedUrl)
                    is ClientUrlValidationResult.Invalid -> {
                        productError = "Produk #${prodIdx + 1}: ${prodVal.reason}"
                        break
                    }
                }
            }

            if (productError != null) {
                parsed.add(
                    ParsedBatchLine(
                        lineNumber = lineNo,
                        rawLine = trimmed,
                        tiktokUrl = validTikTokUrl,
                        errorReason = productError,
                    ),
                )
                return@forEachIndexed
            }

            val normKey = validTikTokUrl.lowercase()
            val isDuplicate = !seenTikTokUrls.add(normKey)
            if (isDuplicate) duplicateCount++

            parsed.add(
                ParsedBatchLine(
                    lineNumber = lineNo,
                    rawLine = trimmed,
                    tiktokUrl = validTikTokUrl,
                    productUrls = validProducts,
                    errorReason = null,
                    isDuplicateTikTokUrl = isDuplicate,
                ),
            )
        }

        val validLines = parsed.filter { it.isValid }
        val invalidLines = parsed.filterNot { it.isValid }
        return BatchParseReport(
            lines = parsed,
            validLines = validLines,
            invalidLines = invalidLines,
            duplicateCount = duplicateCount,
            exceedsMaxLines = parsed.size > MAX_BATCH_LINES,
        )
    }

    val SAMPLE_BATCH_TEXT: String = listOf(
        "https://vt.tiktok.com/ZS2sample01/ | https://s.shopee.co.id/sampleProd1, https://s.shopee.co.id/sampleProd2",
        "https://vt.tiktok.com/ZS2sample02/ | https://s.shopee.co.id/sampleProd3",
        "https://www.tiktok.com/@racunshopee/video/7340111222333 | https://shopee.co.id/Kipas-Leher-Portable-i.123456.987654",
    ).joinToString("\n")
}
