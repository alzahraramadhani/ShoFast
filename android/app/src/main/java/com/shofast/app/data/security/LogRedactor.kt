package com.shofast.app.data.security

/**
 * Redacts credentials, signed URL signatures, and common PII before writing logs or debug dumps.
 */
object LogRedactor {

    private val bearerRegex = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{8,}""")
    private val adminHeaderRegex = Regex("""(?i)(X-Admin-Bootstrap-Key\s*[:=]\s*)([^\s,;]+)""")
    private val sigQueryRegex = Regex("""(?i)([?&](?:sig|token|key)=)([^&\s]+)""")
    private val emailRegex = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")
    private val phoneRegex = Regex("""(?<!\w)(?:\+62|62|0)8[1-9][0-9\- ]{6,13}\b""")
    private val currencyRegex = Regex("""(?i)\bRp\.?\s?\d[\d.,]*""")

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
}
