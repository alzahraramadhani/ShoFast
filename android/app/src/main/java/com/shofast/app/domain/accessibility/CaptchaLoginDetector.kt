package com.shofast.app.domain.accessibility

data class CaptchaLoginDetection(
    val matchedKeyword: String,
    val matchedText: String,
    val nodePath: String,
)

/**
 * Global Captcha & Login Instant-Abort Detector (`AGENTS.md` Rule #4 & `Docs/05` Section 7):
 *
 * Scans visible non-ShoFast, non-EditText nodes for `"Verifikasi"`, `"Captcha"`, `"Puzzle"`,
 * `"Geser"`, `"Login"`, `"Masuk"` using word-boundary regexes + contextual filtering so:
 * - User-typed captions / product search inputs (`EditText`) NEVER false-trigger.
 * - Normal Shopee Video feed swipe hints (`"Geser ke atas untuk video berikutnya"`) and
 *   shopping cart strings (`"Masuk keranjang"`, `"Masukkan keranjang"`) NEVER false-trigger.
 * - Real Captcha puzzles, OTP/security verification dialogs, and Shopee Login screens trigger
 *   an instant zero-touch abort with NO auto-retry.
 */
object CaptchaLoginDetector {

    private val highConfidencePatterns: List<Pair<String, Regex>> = listOf(
        "Captcha" to Regex("""(?i)\bcaptcha\b"""),
        "Puzzle" to Regex("""(?i)\bpuzzle\b"""),
        "Verifikasi" to Regex("""(?i)\bverifikasi\b"""),
        "Login" to Regex("""(?i)\blog\s*in\b"""),
        "Slide to verify" to Regex("""(?i)\bslide\s+to\s+verify\b"""),
        "Security verification" to Regex("""(?i)\bsecurity\s+verification\b"""),
    )

    private val geserWordRegex = Regex("""(?i)\bgeser\b""")
    private val masukWordRegex = Regex("""(?i)\bmasuk\b""")

    private val safeFeedSwipePhrases: List<Regex> = listOf(
        Regex("""(?i)\bgeser\s+ke\s+atas\b"""),
        Regex("""(?i)\bgeser\s+ke\s+bawah\b"""),
        Regex("""(?i)\bgeser\s+untuk\s+(?:menonton|melihat\s+video|video\s+berikutnya|scroll)\b"""),
        Regex("""(?i)\bgeser\s+video\b"""),
    )

    private val geserCaptchaContextPatterns: List<Regex> = listOf(
        Regex("""(?i)\bgeser\s+(?:untuk\s+(?:verifikasi|melanjutkan|menyelesaikan|membuktikan|melengkapi)|puzzle|potongan|tombol|slider|ke\s+kanan)\b"""),
        Regex("""(?i)\b(?:me)?lengkapi\s+(?:gambar|puzzle)\b"""),
        Regex("""(?i)\bdrag\s+(?:the\s+)?slider\b"""),
    )

    private val safeCartMasukPhrases: List<Regex> = listOf(
        Regex("""(?i)\bmasuk(?:kan)?\s+(?:ke\s+)?keranjang\b"""),
        Regex("""(?i)\bmasuk\s+daftar\s+favorit\b"""),
    )

    private val explicitMasukAuthPatterns: List<Regex> = listOf(
        Regex("""(?i)^\s*masuk\s*/\s*daftar\s*$"""),
        Regex("""(?i)\bsilakan\s+masuk\b"""),
        Regex("""(?i)\bmasuk\s+ke\s+akun\b"""),
        Regex("""(?i)\bmasuk\s+dengan\b"""),
        Regex("""(?i)\bmasuk\s+shopee\b"""),
    )

    private val loginScreenContextRegex = Regex(
        """(?i)\b(?:kata\s+sandi|password|lupa\s+password|lupa\s+kata\s+sandi|daftar|nomor\s+handphone|no\.?\s*handphone|no\.?\s*telepon|no\.?\s*hp|nama\s+pengguna|email\s*/\s*username|kode\s+otp|otp|akun\s+shopee|login\s+dengan)\b""",
    )

    fun detect(root: UiNodeSnapshot?): CaptchaLoginDetection? {
        if (root == null) return null

        val visibleShopeeNodes = root.flattenPreOrder().filter { node ->
            !NodeFinder.isOwnOverlayNode(node) && node.isVisibleToUser
        }
        if (visibleShopeeNodes.isEmpty()) return null

        val screenHasPasswordField = visibleShopeeNodes.any { it.isPassword }
        val screenHasAuthContext = screenHasPasswordField || visibleShopeeNodes.any { node ->
            if (node.isEditTextLike) return@any false
            extractReadableTexts(node).any { loginScreenContextRegex.containsMatchIn(it) }
        }
        val screenHasCaptchaContext = visibleShopeeNodes.any { node ->
            if (node.isEditTextLike) return@any false
            extractReadableTexts(node).any { text ->
                text.contains("captcha", ignoreCase = true) ||
                    text.contains("puzzle", ignoreCase = true) ||
                    text.contains("verifikasi", ignoreCase = true) ||
                    text.contains("keamanan", ignoreCase = true) ||
                    text.contains("slider", ignoreCase = true)
            }
        }

        // Pass 1: High-confidence standalone word-boundary signals take priority across the whole screen
        for (node in visibleShopeeNodes) {
            // Strictly ignore EditText fields (caption input, search bar, hints) to prevent false positives
            if (node.isEditTextLike) continue
            for (rawText in extractReadableTexts(node)) {
                for ((keyword, regex) in highConfidencePatterns) {
                    if (regex.containsMatchIn(rawText)) {
                        return CaptchaLoginDetection(
                            matchedKeyword = keyword,
                            matchedText = rawText.take(120),
                            nodePath = node.nodePath,
                        )
                    }
                }
            }
        }

        // Pass 2: Context-filtered ambiguous keywords ("Geser", "Masuk")
        for (node in visibleShopeeNodes) {
            if (node.isEditTextLike) continue
            for (rawText in extractReadableTexts(node)) {
                // Context-filtered "Geser" (ignore normal Shopee Video feed swipe hints)
                if (geserWordRegex.containsMatchIn(rawText)) {
                    val isSafeSwipe = safeFeedSwipePhrases.any { it.containsMatchIn(rawText) }
                    val isCaptchaSlide = geserCaptchaContextPatterns.any { it.containsMatchIn(rawText) } ||
                        screenHasCaptchaContext
                    if (!isSafeSwipe && isCaptchaSlide) {
                        return CaptchaLoginDetection(
                            matchedKeyword = "Geser",
                            matchedText = rawText.take(120),
                            nodePath = node.nodePath,
                        )
                    }
                }

                // Context-filtered "Masuk" (ignore shopping cart strings; confirm auth context)
                if (masukWordRegex.containsMatchIn(rawText)) {
                    val isSafeCart = safeCartMasukPhrases.any { it.containsMatchIn(rawText) }
                    if (!isSafeCart) {
                        val isExplicitAuth = explicitMasukAuthPatterns.any { it.containsMatchIn(rawText) }
                        val isStandaloneMasukButton = rawText.trim().equals("Masuk", ignoreCase = true) &&
                            screenHasAuthContext
                        if (isExplicitAuth || isStandaloneMasukButton) {
                            return CaptchaLoginDetection(
                                matchedKeyword = "Masuk",
                                matchedText = rawText.take(120),
                                nodePath = node.nodePath,
                            )
                        }
                    }
                }
            }
        }

        return null
    }

    private fun extractReadableTexts(node: UiNodeSnapshot): List<String> = buildList {
        node.text?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
        node.contentDescription?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
    }
}
