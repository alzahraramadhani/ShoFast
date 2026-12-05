package com.shofast.app.data.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRedactorTest {

    @Test
    fun redactsTokensSignedUrlsEmailsAndPhones() {
        val raw = "Authorization: Bearer super_secret_token_987654321 " +
            "url=https://api.shofast.id/api/v1/thumbnails/abc?exp=123&sig=deadbeef1234 " +
            "X-Admin-Bootstrap-Key: bootstrap_key_value " +
            "user=owner@example.com phone=+6281234567890"

        val redacted = LogRedactor.redact(raw)

        assertFalse(redacted.contains("super_secret_token_987654321"))
        assertFalse(redacted.contains("deadbeef1234"))
        assertFalse(redacted.contains("bootstrap_key_value"))
        assertFalse(redacted.contains("owner@example.com"))
        assertFalse(redacted.contains("081234567890"))
        assertTrue(redacted.contains("Bearer [REDACTED]"))
        assertTrue(redacted.contains("[REDACTED_EMAIL]"))
        assertTrue(redacted.contains("[REDACTED_PHONE]"))
    }
}
