package com.shofast.app.ui.common

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientUrlValidatorTest {

    @Test
    fun tiktokValidatorAllowsOfficialHostsAndBlocksSpoofingOrSsrf() {
        assertTrue(ClientUrlValidator.validateTikTokUrl("https://vt.tiktok.com/ZS2abc123/") is ClientUrlValidationResult.Valid)
        assertTrue(ClientUrlValidator.validateTikTokUrl("https://www.tiktok.com/@creator/video/7340111222333") is ClientUrlValidationResult.Valid)
        assertTrue(ClientUrlValidator.validateTikTokUrl("https://vm.tiktok.com/ZM9xyz/") is ClientUrlValidationResult.Valid)

        assertTrue(ClientUrlValidator.validateTikTokUrl("") is ClientUrlValidationResult.Invalid)
        assertTrue(ClientUrlValidator.validateTikTokUrl("https://tiktok.com@evil.com/video/1") is ClientUrlValidationResult.Invalid)
        assertTrue(ClientUrlValidator.validateTikTokUrl("http://127.0.0.1/video") is ClientUrlValidationResult.Invalid)
        assertTrue(ClientUrlValidator.validateTikTokUrl("file:///etc/passwd") is ClientUrlValidationResult.Invalid)
        assertTrue(ClientUrlValidator.validateTikTokUrl("https://youtube.com/watch?v=123") is ClientUrlValidationResult.Invalid)
    }

    @Test
    fun shopeeValidatorAllowsOfficialIndonesianHostsAndBlocksOthers() {
        assertTrue(ClientUrlValidator.validateShopeeUrl("https://s.shopee.co.id/7zX12345") is ClientUrlValidationResult.Valid)
        assertTrue(ClientUrlValidator.validateShopeeUrl("https://shopee.co.id/Produk-Keren-i.123.456") is ClientUrlValidationResult.Valid)
        assertTrue(ClientUrlValidator.validateShopeeUrl("https://shp.ee/abcd123") is ClientUrlValidationResult.Valid)

        assertTrue(ClientUrlValidator.validateShopeeUrl("https://shopee.co.id@evil.com/p") is ClientUrlValidationResult.Invalid)
        assertTrue(ClientUrlValidator.validateShopeeUrl("http://169.254.169.254/latest") is ClientUrlValidationResult.Invalid)
        assertTrue(ClientUrlValidator.validateShopeeUrl("https://tokopedia.com/item") is ClientUrlValidationResult.Invalid)
    }

    @Test
    fun signedVideoUrlGuardRejectsUnsignedOrForeignOriginUrls() {
        val sig64 = "a".repeat(64)
        val validUrl = "http://192.168.1.10:8000/api/v1/videos/download/sf_1234567890abcdef?exp=1893456000&sig=$sig64"
        assertTrue(ClientUrlValidator.isAuthorizedSignedVideoUrl(validUrl, "http://192.168.1.10:8000"))

        // Foreign host rejected
        assertFalse(ClientUrlValidator.isAuthorizedSignedVideoUrl(validUrl, "https://api.shofast.id"))
        // Missing signature rejected
        assertFalse(
            ClientUrlValidator.isAuthorizedSignedVideoUrl(
                "http://192.168.1.10:8000/api/v1/videos/download/sf_1234567890abcdef",
                "http://192.168.1.10:8000",
            ),
        )
        // Wrong path rejected
        assertFalse(
            ClientUrlValidator.isAuthorizedSignedVideoUrl(
                "http://192.168.1.10:8000/api/v1/other?exp=1893456000&sig=$sig64",
                "http://192.168.1.10:8000",
            ),
        )
        // Short invalid sig rejected
        assertFalse(
            ClientUrlValidator.isAuthorizedSignedVideoUrl(
                "http://192.168.1.10:8000/api/v1/videos/download/sf_1234567890abcdef?exp=1893456000&sig=deadbeef",
                "http://192.168.1.10:8000",
            ),
        )
        // Prefix-injected path & traversal segments rejected
        assertFalse(
            ClientUrlValidator.isAuthorizedSignedVideoUrl(
                "http://192.168.1.10:8000/evil/api/v1/videos/download/sf_1234567890abcdef?exp=1893456000&sig=$sig64",
                "http://192.168.1.10:8000",
            ),
        )
        assertFalse(
            ClientUrlValidator.isAuthorizedSignedVideoUrl(
                "http://192.168.1.10:8000/api/v1/videos/download/../../etc/passwd?exp=1893456000&sig=$sig64",
                "http://192.168.1.10:8000",
            ),
        )
        // Too-short task_id (<16 chars) rejected
        assertFalse(
            ClientUrlValidator.isAuthorizedSignedVideoUrl(
                "http://192.168.1.10:8000/api/v1/videos/download/short?exp=1893456000&sig=$sig64",
                "http://192.168.1.10:8000",
            ),
        )
        // Configured reverse-proxy subpath is accepted while foreign prefix remains rejected
        assertTrue(
            ClientUrlValidator.isAuthorizedSignedVideoUrl(
                "https://vps.shofast.id/shofast/api/v1/videos/download/sf_1234567890abcdef?exp=1893456000&sig=$sig64",
                "https://vps.shofast.id/shofast",
            ),
        )
        assertFalse(
            ClientUrlValidator.isAuthorizedSignedVideoUrl(
                "https://vps.shofast.id/evil/api/v1/videos/download/sf_1234567890abcdef?exp=1893456000&sig=$sig64",
                "https://vps.shofast.id/shofast",
            ),
        )
    }
}
