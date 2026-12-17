package com.shofast.app.data.security

/**
 * Redacts credentials, signed URL signatures, and common PII before writing logs or debug dumps.
 */
object LogRedactor {

    private val bearerRegex = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{8,}""")
    private val adminHeaderRegex = Regex("""(?i)(X-Admin-Bootstrap-Key\s*[:=]\s*)([^\s,;]+)""")
    private val sigQueryRegex = Regex("""(?i)([?&](?:sig|token|key)=)([^&\s]+)""")
    private val emailRegex = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")
    private val phoneRegex = Regex("""(?<!\w)(?:\+62|62|0)[\s\-]?8[1-9][0-9\- ]{6,14}\b""")
    private val currencyRegex = Regex("""(?i)\bRp\.?\s*\d[\d.,]*""")
    private val longDigitsRegex = Regex("""\b\d{6,}\b""")

    private const val TRUNCATION_SUFFIX = "\n...[TRUNCATED]"

    fun redact(input: String): String {
        if (input.isEmpty()) return input
        return input
            .replace(bearerRegex, "Bearer [REDACTED]")
            .replace(adminHeaderRegex, "$1[REDACTED]")
            .replace(sigQueryRegex, "$1[REDACTED]")
            .replace(emailRegex, "[REDACTED_EMAIL]")
            .replace(phoneRegex, "[REDACTED_PHONE]")
            .replace(currencyRegex, "[REDACTED_AMOUNT]")
    }

    /**
     * Redacts Accessibility node dumps per Docs/05 Section 7 & Security Audit S6:
     * strips tokens/emails/phones/Rp currency AND any long digit runs (`>= 6 digits`),
     * and enforces a hard UTF-8 byte cap (`<= 4096 bytes`).
     */
    fun redactNodeDump(input: String, maxUtf8Bytes: Int = 4096): String {
        if (input.isEmpty()) return input
        val redacted = redact(input).replace(longDigitsRegex, "[REDACTED_DIGITS]")
        return truncateUtf8Bytes(redacted, maxUtf8Bytes)
    }

    fun truncateUtf8Bytes(text: String, maxUtf8Bytes: Int): String {
        val cap = maxUtf8Bytes.coerceAtLeast(0)
        if (cap == 0) return ""
        val rawBytes = text.toByteArray(Charsets.UTF_8)
        if (rawBytes.size <= cap) return text

        val suffixBytes = TRUNCATION_SUFFIX.toByteArray(Charsets.UTF_8)
        val appendSuffix = cap > suffixBytes.size
        val targetBodyBytes = if (appendSuffix) cap - suffixBytes.size else cap
        val sb = StringBuilder(text.length.coerceAtMost(cap))
        var usedBytes = 0
        var i = 0
        while (i < text.length) {
            val codePoint = text.codePointAt(i)
            val charCount = Character.charCount(codePoint)
            val cpBytes = when {
                codePoint <= 0x7F -> 1
                codePoint <= 0x7FF -> 2
                codePoint <= 0xFFFF -> 3
                else -> 4
            }
            if (usedBytes + cpBytes > targetBodyBytes) break
            sb.appendCodePoint(codePoint)
            usedBytes += cpBytes
            i += charCount
        }
        if (appendSuffix) {
            sb.append(TRUNCATION_SUFFIX)
        }
        return sb.toString()
    }
}
