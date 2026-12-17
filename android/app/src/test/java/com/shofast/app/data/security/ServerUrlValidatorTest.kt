package com.shofast.app.data.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerUrlValidatorTest {

    private val validator = ServerUrlValidator()

    @Test
    fun acceptsHttpsPublicDomainAndNormalizesTrailingSlash() {
        val result = validator.validate("https://api.shofast.id/")
        assertTrue(result is ServerUrlValidationResult.Valid)
        val valid = result as ServerUrlValidationResult.Valid
        assertEquals("https://api.shofast.id", valid.normalizedBaseUrl)
        assertEquals(ServerTransportMode.HTTPS_PUBLIC, valid.transportMode)
        assertNull(valid.warningMessage)
    }

    @Test
    fun rejectsCleartextHttpForPublicDomain() {
        val result = validator.validate("http://api.shofast.id:8000")
        assertTrue(result is ServerUrlValidationResult.Invalid)
        val invalid = result as ServerUrlValidationResult.Invalid
        assertTrue(invalid.reason.contains("HTTPS", ignoreCase = true))
    }

    @Test
    fun rejectsCleartextHttpForPublicIp() {
        val result = validator.validate("http://142.250.190.46:8000")
        assertTrue(result is ServerUrlValidationResult.Invalid)
    }

    @Test
    fun acceptsCleartextHttpForRfc1918LanAndTailscaleInLocalModeWithWarning() {
        val candidates = listOf(
            "http://192.168.1.10:8000/",
            "http://10.0.2.2:8000",
            "http://172.20.10.2:8000",
            "http://100.88.12.5:8000",
            "http://my-pc.tail1234.ts.net:8000",
            "http://localhost:8000",
            "http://127.0.0.1:8000",
        )
        for (url in candidates) {
            val result = validator.validate(url, strictHttpsOnly = false)
            assertTrue("Expected valid for $url", result is ServerUrlValidationResult.Valid)
            val valid = result as ServerUrlValidationResult.Valid
            assertEquals(ServerTransportMode.HTTP_LOCAL_OR_TAILSCALE, valid.transportMode)
            assertNotNull(valid.warningMessage)
        }
    }

    @Test
    fun rejectsCleartextHttpForLanWhenStrictHttpsOnlyEnabled() {
        val result = validator.validate("http://192.168.1.10:8000", strictHttpsOnly = true)
        assertTrue(result is ServerUrlValidationResult.Invalid)
    }

    @Test
    fun rejectsInvalidSchemesUserInfoAndQueryStrings() {
        val badUrls = listOf(
            "",
            "   ",
            "ftp://192.168.1.10:8000",
            "file:///etc/passwd",
            "https://user:pass@api.shofast.id",
            "https://api.shofast.id?token=abc",
            "https://api.shofast.id#frag",
            "http://100.63.0.1:8000", // outside Tailscale 100.64.0.0/10
            "http://172.32.0.1:8000", // outside RFC1918 172.16.0.0/12
        )
        for (url in badUrls) {
            val result = validator.validate(url)
            assertTrue("Expected invalid for $url", result is ServerUrlValidationResult.Invalid)
        }
    }

    @Test
    fun classifiesTailscaleAndPrivateHostsAccurately() {
        assertTrue(validator.isLocalLanOrTailscaleHost("192.168.0.55"))
        assertTrue(validator.isLocalLanOrTailscaleHost("100.64.0.1"))
        assertTrue(validator.isLocalLanOrTailscaleHost("100.127.255.254"))
        assertTrue(validator.isLocalLanOrTailscaleHost("shofast-pc.local"))
        assertFalse(validator.isLocalLanOrTailscaleHost("8.8.8.8"))
        assertFalse(validator.isLocalLanOrTailscaleHost("100.128.0.1"))
        assertFalse(validator.isLocalLanOrTailscaleHost("evil-ts.net.attacker.com"))
        // Octal-looking IPv4 octets must NOT be treated as RFC1918/LAN
        assertFalse(validator.isLocalLanOrTailscaleHost("010.0.0.1"))
        assertFalse(validator.isLocalLanOrTailscaleHost("192.168.001.10"))
    }

    @Test
    fun rejectsCleartextHttpWithOctalLeadingZeroIpv4Bypass() {
        assertTrue(validator.validate("http://010.0.0.1:8000") is ServerUrlValidationResult.Invalid)
        assertTrue(validator.validate("http://0172.16.0.1:8000") is ServerUrlValidationResult.Invalid)
        assertTrue(validator.validate("http://192.168.01.10:8000") is ServerUrlValidationResult.Invalid)
    }

    @Test
    fun releasePolicyRejectsCleartextRawLanIpsButAllowsTailscaleLocalAndHttps() {
        val rejectedInRelease = listOf(
            "http://192.168.1.10:8000",
            "http://10.0.0.15:8000",
            "http://172.20.10.2:8000",
            "http://100.88.12.5:8000",
        )
        for (url in rejectedInRelease) {
            val result = validator.validate(
                rawUrl = url,
                strictHttpsOnly = false,
                allowCleartextRawIp = false,
            )
            assertTrue("Expected release policy rejection for $url", result is ServerUrlValidationResult.Invalid)
            val invalid = result as ServerUrlValidationResult.Invalid
            assertTrue(invalid.reason.contains("ts.net", ignoreCase = true))
        }

        val allowedInRelease = listOf(
            "https://api.shofast.id",
            "https://my-pc.tail1234.ts.net",
            "http://my-pc.tail1234.ts.net:8000",
            "http://shofast-pc.local:8000",
            "http://localhost:8000",
            "http://127.0.0.1:8000",
            "http://10.0.2.2:8000",
        )
        for (url in allowedInRelease) {
            val result = validator.validate(
                rawUrl = url,
                strictHttpsOnly = false,
                allowCleartextRawIp = false,
            )
            assertTrue("Expected release policy acceptance for $url", result is ServerUrlValidationResult.Valid)
        }
    }
}
