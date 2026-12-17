package com.shofast.app.data.security

import com.shofast.app.BuildConfig
import java.net.URI
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

enum class ServerTransportMode {
    HTTPS_PUBLIC,
    HTTPS_LOCAL_OR_TAILSCALE,
    HTTP_LOCAL_OR_TAILSCALE,
}

sealed interface ServerUrlValidationResult {
    data class Valid(
        val normalizedBaseUrl: String,
        val transportMode: ServerTransportMode,
        val warningMessage: String? = null,
    ) : ServerUrlValidationResult

    data class Invalid(
        val reason: String,
    ) : ServerUrlValidationResult
}

/**
 * Validates FastAPI backend Base URLs before storage or network requests.
 *
 * Security rules (S5):
 * - Only http:// and https:// schemes are accepted.
 * - Embedded userinfo (user:pass@host) is rejected.
 * - Public non-LAN/non-Tailscale domains/IPs MUST use HTTPS.
 * - Cleartext HTTP is allowed ONLY for loopback, RFC1918 LAN, Tailscale CGNAT (100.64.0.0/10),
 *   *.local, and *.ts.net when strictHttpsOnly is false.
 */
@Singleton
class ServerUrlValidator @Inject constructor() {

    fun validate(
        rawUrl: String,
        strictHttpsOnly: Boolean = false,
        allowCleartextRawIp: Boolean = BuildConfig.DEBUG,
    ): ServerUrlValidationResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return ServerUrlValidationResult.Invalid("URL server tidak boleh kosong.")
        }
        if (trimmed.any { it.isWhitespace() }) {
            return ServerUrlValidationResult.Invalid("URL server tidak boleh mengandung spasi.")
        }

        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return ServerUrlValidationResult.Invalid("Format URL server tidak valid.")
        }

        val scheme = uri.scheme?.lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") {
            return ServerUrlValidationResult.Invalid("URL server harus diawali http:// atau https://.")
        }
        if (!uri.userInfo.isNullOrEmpty()) {
            return ServerUrlValidationResult.Invalid("URL server tidak boleh mengandung kredensial (userinfo).")
        }
        if (!uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()) {
            return ServerUrlValidationResult.Invalid("Base URL tidak boleh mengandung query string atau fragment.")
        }

        val host = uri.host?.lowercase(Locale.US)?.trimEnd('.')
        if (host.isNullOrEmpty()) {
            return ServerUrlValidationResult.Invalid("Host server tidak ditemukan pada URL.")
        }
        if (uri.port != -1 && (uri.port !in 1..65535)) {
            return ServerUrlValidationResult.Invalid("Port server harus berada di rentang 1–65535.")
        }

        val isLocalOrTailscale = isLocalLanOrTailscaleHost(host)

        if (scheme == "http") {
            if (strictHttpsOnly) {
                return ServerUrlValidationResult.Invalid(
                    "Mode Produksi Ketat aktif: seluruh koneksi wajib menggunakan HTTPS."
                )
            }
            if (!isLocalOrTailscale) {
                return ServerUrlValidationResult.Invalid(
                    "HTTP tanpa enkripsi ditolak untuk domain/IP publik. Gunakan HTTPS (mis. https://api.domainmu.com) atau Tailscale (*.ts.net)."
                )
            }
            if (!allowCleartextRawIp && !isReleaseCleartextAllowedHost(host)) {
                return ServerUrlValidationResult.Invalid(
                    "Release APK memblokir HTTP pada IP mentah ($host). Gunakan HTTPS (VPS / Tailscale Serve https://*.ts.net), Tailscale MagicDNS (*.ts.net), atau mDNS (*.local)."
                )
            }
        }

        val cleanPath = (uri.rawPath ?: "").trimEnd('/')
        val portSegment = if (uri.port != -1) ":${uri.port}" else ""
        val formattedHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val normalized = "$scheme://$formattedHost$portSegment$cleanPath"

        val mode = when {
            scheme == "https" && isLocalOrTailscale -> ServerTransportMode.HTTPS_LOCAL_OR_TAILSCALE
            scheme == "https" -> ServerTransportMode.HTTPS_PUBLIC
            else -> ServerTransportMode.HTTP_LOCAL_OR_TAILSCALE
        }

        val warning = if (mode == ServerTransportMode.HTTP_LOCAL_OR_TAILSCALE) {
            "Mode lokal HTTP (Wi-Fi LAN / Tailscale). Saat pindah ke VPS publik, wajib gunakan HTTPS."
        } else {
            null
        }

        return ServerUrlValidationResult.Valid(
            normalizedBaseUrl = normalized,
            transportMode = mode,
            warningMessage = warning,
        )
    }

    /**
     * Hosts permitted for cleartext HTTP by the Release `res/xml/network_security_config.xml`
     * (loopback, Android emulator host, mDNS `*.local`, and Tailscale MagicDNS `*.ts.net`).
     */
    fun isReleaseCleartextAllowedHost(rawHost: String): Boolean {
        val host = rawHost.lowercase(Locale.US).trim().removeSurrounding("[", "]").trimEnd('.')
        return host == "localhost" ||
            host == "127.0.0.1" ||
            host == "10.0.2.2" ||
            host == "host.docker.internal" ||
            host.endsWith(".local") ||
            host.endsWith(".ts.net")
    }

    fun isLocalLanOrTailscaleHost(rawHost: String): Boolean {
        val host = rawHost.lowercase(Locale.US).trim().removeSurrounding("[", "]").trimEnd('.')
        if (host == "localhost" || host == "host.docker.internal" || host == "::1") {
            return true
        }
        if (host.endsWith(".local") || host.endsWith(".ts.net")) {
            return true
        }

        val ipv4 = parseIpv4Octets(host) ?: return false
        val (a, b, _, _) = ipv4
        return when {
            a == 127 -> true // Loopback 127.0.0.0/8
            a == 10 -> true // RFC1918 10.0.0.0/8 (includes emulator 10.0.2.2)
            a == 192 && b == 168 -> true // RFC1918 192.168.0.0/16
            a == 172 && b in 16..31 -> true // RFC1918 172.16.0.0/12
            a == 100 && b in 64..127 -> true // Tailscale CGNAT 100.64.0.0/10
            else -> false
        }
    }

    private fun parseIpv4Octets(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0..3) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) {
                return null
            }
            // Reject octal-looking leading zeros (e.g., "010.0.0.1") to prevent resolver mismatch
            if (part.length > 1 && part.startsWith('0')) {
                return null
            }
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            octets[i] = value
        }
        return octets
    }
}
