package com.shofast.app.ui.common

import java.net.URI

sealed interface ClientUrlValidationResult {
    data class Valid(val normalizedUrl: String) : ClientUrlValidationResult
    data class Invalid(val reason: String) : ClientUrlValidationResult
}

/**
 * Lightweight client-side domain allowlist validator mirroring backend `url_validator.py`.
 * Rejects invalid schemes, userinfo spoofing (`https://tiktok.com@evil.com`), and non-allowlisted
 * hosts before sending requests to FastAPI.
 */
object ClientUrlValidator {

    private const val MAX_URL_LENGTH = 500
    private val HEX64_REGEX = Regex("^[a-fA-F0-9]{64}$")
    private val SIGNED_VIDEO_PATH_REGEX = Regex("^/api/v1/videos/download/[a-zA-Z0-9_-]{16,64}$")

    private val TIKTOK_ALLOWED_HOSTS = setOf(
        "tiktok.com",
        "www.tiktok.com",
        "m.tiktok.com",
        "vt.tiktok.com",
        "vm.tiktok.com",
    )

    private val SHOPEE_ALLOWED_HOSTS = setOf(
        "shopee.co.id",
        "www.shopee.co.id",
        "s.shopee.co.id",
        "shp.ee",
        "id.shp.ee",
    )

    fun validateTikTokUrl(raw: String): ClientUrlValidationResult =
        validateExternalUrl(
            raw = raw,
            allowedHosts = TIKTOK_ALLOWED_HOSTS,
            platformLabel = "TikTok",
            exampleHint = "https://vt.tiktok.com/... atau https://www.tiktok.com/@user/video/...",
        )

    fun validateShopeeUrl(raw: String): ClientUrlValidationResult =
        validateExternalUrl(
            raw = raw,
            allowedHosts = SHOPEE_ALLOWED_HOSTS,
            platformLabel = "Shopee",
            exampleHint = "https://shopee.co.id/... atau https://s.shopee.co.id/...",
        )

    /**
     * Ensures Media3 ExoPlayer streams only authorized signed backend video URLs
     * (`/api/v1/videos/download/{task_id}?exp=...&sig=<64-hex>`).
     */
    fun isAuthorizedSignedVideoUrl(
        rawUrl: String?,
        configuredServerBaseUrl: String? = null,
    ): Boolean {
        val cleaned = rawUrl?.trim().orEmpty()
        if (cleaned.isEmpty()) return false
        val uri = try {
            URI(cleaned)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        if (!uri.rawUserInfo.isNullOrEmpty()) return false
        val path = uri.rawPath ?: return false
        val effectivePath = if (!configuredServerBaseUrl.isNullOrBlank()) {
            val baseUri = try {
                URI(configuredServerBaseUrl.trim())
            } catch (_: Exception) {
                return false
            }
            val sameScheme = baseUri.scheme.equals(uri.scheme, ignoreCase = true)
            val sameHost = baseUri.host.equals(uri.host, ignoreCase = true)
            val samePort = effectivePort(baseUri) == effectivePort(uri)
            if (!sameScheme || !sameHost || !samePort) return false

            val basePrefix = baseUri.rawPath.orEmpty().trimEnd('/')
            if (basePrefix.isNotEmpty()) {
                if (!path.startsWith("$basePrefix/")) return false
                path.removePrefix(basePrefix)
            } else {
                path
            }
        } else {
            path
        }
        if (!SIGNED_VIDEO_PATH_REGEX.matches(effectivePath)) return false

        val queryParams = parseQueryParams(uri.rawQuery)
        val exp = queryParams["exp"]?.toLongOrNull() ?: return false
        val sig = queryParams["sig"] ?: return false
        if (exp <= 0L || !HEX64_REGEX.matches(sig)) return false

        return true
    }

    private fun validateExternalUrl(
        raw: String,
        allowedHosts: Set<String>,
        platformLabel: String,
        exampleHint: String,
    ): ClientUrlValidationResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return ClientUrlValidationResult.Invalid("Masukkan tautan $platformLabel terlebih dahulu.")
        }
        if (trimmed.length < 10 || trimmed.length > MAX_URL_LENGTH) {
            return ClientUrlValidationResult.Invalid("Panjang URL $platformLabel tidak valid.")
        }
        if (trimmed.any { it.code < 32 || it.code == 127 } || trimmed.contains('\\') || trimmed.contains(' ')) {
            return ClientUrlValidationResult.Invalid("Format URL $platformLabel mengandung karakter tidak valid.")
        }

        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return ClientUrlValidationResult.Invalid("Format URL $platformLabel tidak valid.")
        }

        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            return ClientUrlValidationResult.Invalid("URL $platformLabel wajib diawali https://.")
        }
        if (!uri.rawUserInfo.isNullOrEmpty()) {
            return ClientUrlValidationResult.Invalid("URL tidak boleh mengandung kredensial userinfo (@).")
        }
        val port = uri.port
        if (port != -1 && port != 80 && port != 443) {
            return ClientUrlValidationResult.Invalid("Port URL eksternal tidak diizinkan.")
        }
        val host = uri.host?.lowercase()?.trimEnd('.')
            ?: return ClientUrlValidationResult.Invalid("Host URL $platformLabel tidak valid.")

        if (host !in allowedHosts) {
            return ClientUrlValidationResult.Invalid(
                "Domain '$host' bukan tautan resmi $platformLabel. Contoh: $exampleHint",
            )
        }
        return ClientUrlValidationResult.Valid(trimmed)
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        return rawQuery.split('&')
            .mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) null else pair.substring(0, idx) to pair.substring(idx + 1)
            }
            .toMap()
    }

    private fun effectivePort(uri: URI): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        else -> 80
    }
}
