package com.shofast.app.ui.common

import com.shofast.app.data.local.CanonicalTimestamp
import com.shofast.app.domain.scheduler.LocalRandomRescheduler
import java.net.URI
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max

/**
 * Pure WIB (Asia/Jakarta) date/time, countdown, duration, file size, currency, and media URL formatters.
 */
object ShoFastFormatters {

    private val indonesianLocale: Locale = Locale("id", "ID")
    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", indonesianLocale)
    private val dayMonthTimeFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd MMM, HH:mm", indonesianLocale)
    private val fullDateTimeFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd MMM yyyy, HH:mm", indonesianLocale)

    /**
     * Formats the HomeScreen next schedule red pill, e.g.:
     * - "20:00 WIB (Dalam 45 Menit)"
     * - "14:30 WIB (Dalam 2 Jam 15 Menit)"
     * - "Besok, 09:15 WIB"
     * - "20:00 WIB (Segera)"
     */
    fun formatNextScheduleCountdownWib(
        scheduledAtIso: String,
        nowInstant: Instant = Instant.now(),
    ): String {
        val scheduledWib = CanonicalTimestamp.parseToZoneOrNull(
            scheduledAtIso,
            LocalRandomRescheduler.WIB_ZONE,
        ) ?: return scheduledAtIso

        val nowWib = nowInstant.atZone(LocalRandomRescheduler.WIB_ZONE)
        val timePart = "${timeFormatter.format(scheduledWib)} WIB"
        val diff = Duration.between(nowWib.toInstant(), scheduledWib.toInstant())
        val totalMinutes = diff.toMinutes()

        return when {
            totalMinutes <= 0L -> "$timePart (Segera)"
            totalMinutes < 60L -> "$timePart (Dalam $totalMinutes Menit)"
            totalMinutes < 24L * 60L && scheduledWib.toLocalDate() == nowWib.toLocalDate() -> {
                val hours = totalMinutes / 60L
                val remMinutes = totalMinutes % 60L
                if (remMinutes == 0L) {
                    "$timePart (Dalam $hours Jam)"
                } else {
                    "$timePart (Dalam $hours Jam $remMinutes Menit)"
                }
            }

            scheduledWib.toLocalDate() == nowWib.toLocalDate().plusDays(1) -> {
                "Besok, $timePart"
            }

            else -> "${dayMonthTimeFormatter.format(scheduledWib)} WIB"
        }
    }

    /**
     * Formats queue card schedule timestamp in WIB, e.g. "Hari Ini, 20:00 WIB" / "Besok, 11:24 WIB".
     */
    fun formatQueueScheduleWib(
        scheduledAtIso: String,
        nowInstant: Instant = Instant.now(),
    ): String {
        val scheduledWib = CanonicalTimestamp.parseToZoneOrNull(
            scheduledAtIso,
            LocalRandomRescheduler.WIB_ZONE,
        ) ?: return scheduledAtIso

        val nowDate = nowInstant.atZone(LocalRandomRescheduler.WIB_ZONE).toLocalDate()
        val targetDate = scheduledWib.toLocalDate()
        val timePart = "${timeFormatter.format(scheduledWib)} WIB"

        return when (targetDate) {
            nowDate -> "Hari Ini, $timePart"
            nowDate.plusDays(1) -> "Besok, $timePart"
            nowDate.minusDays(1) -> "Kemarin, $timePart"
            else -> "${dayMonthTimeFormatter.format(scheduledWib)} WIB"
        }
    }

    fun formatLogTimestampWib(
        createdAtIso: String,
        nowInstant: Instant = Instant.now(),
    ): String {
        val logWib = CanonicalTimestamp.parseToZoneOrNull(
            createdAtIso,
            LocalRandomRescheduler.WIB_ZONE,
        ) ?: return createdAtIso

        val nowWib = nowInstant.atZone(LocalRandomRescheduler.WIB_ZONE)
        val diffMinutes = Duration.between(logWib.toInstant(), nowWib.toInstant()).toMinutes()
        return when {
            diffMinutes in 0L..1L -> "Baru saja"
            diffMinutes in 2L..59L -> "$diffMinutes menit lalu"
            logWib.toLocalDate() == nowWib.toLocalDate() -> "Hari Ini, ${timeFormatter.format(logWib)} WIB"
            logWib.toLocalDate() == nowWib.toLocalDate().minusDays(1) -> "Kemarin, ${timeFormatter.format(logWib)} WIB"
            else -> "${fullDateTimeFormatter.format(logWib)} WIB"
        }
    }

    fun formatVideoSequenceLabel(sequenceNumber: Long): String {
        val padded = sequenceNumber.toString().padStart(2, '0')
        return "Video #$padded"
    }

    fun formatDuration(durationSec: Int): String {
        val safeSec = max(0, durationSec)
        val minutes = safeSec / 60
        val seconds = safeSec % 60
        return String.format(Locale.US, "%d:%02d", minutes, seconds)
    }

    fun formatFileSizeMb(sizeBytes: Long): String {
        if (sizeBytes <= 0L) return "0.0 MB"
        val mb = sizeBytes.toDouble() / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB", mb)
    }

    fun formatRupiah(amount: Long): String {
        if (amount <= 0L) return ""
        val nf = NumberFormat.getIntegerInstance(indonesianLocale)
        return "Rp ${nf.format(amount)}"
    }

    private val SHOFAST_MEDIA_PATH_REGEX =
        Regex("^/api/v1/(?:videos/download|thumbnails)/[a-zA-Z0-9_-]+$")

    /**
     * Resolves a backend-provided signed media URL (absolute or relative) safely.
     *
     * For ShoFast signed media paths (`/api/v1/videos/download/{task_id}` and
     * `/api/v1/thumbnails/{task_id}`), rewrites `scheme://host:port` (plus any configured
     * reverse-proxy subpath) to the phone's configured `serverBaseUrl` while preserving the clean
     * media path and host-agnostic `?exp=&sig=` query params (`media_signer.py`).
     *
     * External CDN URLs (e.g., Shopee product thumbnails), userinfo-spoofed URLs, and traversal
     * or multi-segment paths are never rewritten onto the authenticated server origin.
     */
    fun resolveMediaUrl(rawUrl: String?, serverBaseUrl: String?): String? {
        val cleaned = rawUrl?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        val base = serverBaseUrl?.trim()?.trimEnd('/').orEmpty()

        if (cleaned.startsWith("http://", ignoreCase = true) ||
            cleaned.startsWith("https://", ignoreCase = true)
        ) {
            if (base.isEmpty()) return cleaned
            val parsed = try {
                URI(cleaned)
            } catch (_: Exception) {
                return cleaned
            }
            if (!parsed.rawUserInfo.isNullOrEmpty()) {
                return cleaned
            }
            val baseUri = try {
                URI(base)
            } catch (_: Exception) {
                return cleaned
            }
            val baseScheme = baseUri.scheme?.lowercase(Locale.US)
            val baseHost = baseUri.host?.lowercase(Locale.US)
            if ((baseScheme != "http" && baseScheme != "https") ||
                baseHost.isNullOrBlank() ||
                !baseUri.rawUserInfo.isNullOrEmpty()
            ) {
                return cleaned
            }
            val basePath = baseUri.rawPath.orEmpty().trimEnd('/')
            val rawPath = parsed.rawPath.orEmpty()
            val mediaPath = when {
                SHOFAST_MEDIA_PATH_REGEX.matches(rawPath) -> rawPath
                basePath.isNotEmpty() &&
                    rawPath.startsWith(basePath) &&
                    SHOFAST_MEDIA_PATH_REGEX.matches(rawPath.removePrefix(basePath)) -> {
                    rawPath.removePrefix(basePath)
                }

                else -> return cleaned
            }
            val formattedHost = if (baseHost.contains(':') && !baseHost.startsWith("[")) {
                "[$baseHost]"
            } else {
                baseHost
            }
            val basePort = if (baseUri.port != -1) ":${baseUri.port}" else ""
            val normalizedBase = "$baseScheme://$formattedHost$basePort$basePath"
            val querySuffix = parsed.rawQuery?.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
            return "$normalizedBase$mediaPath$querySuffix"
        }

        if (base.isEmpty()) return null
        val path = if (cleaned.startsWith("/")) cleaned else "/$cleaned"
        return "$base$path"
    }

    private val THUMBNAIL_PATH_TASK_ID_REGEX = Regex("/api/v1/thumbnails/([a-zA-Z0-9_-]{16,64})(?:[/?#]|$)")

    /**
     * Produces a stable Coil disk/memory cache key independent of short-lived HMAC query params
     * (`?exp=...&sig=...`), so rotated signed thumbnail URLs reuse cached bytes and survive offline mode.
     */
    fun thumbnailCacheKey(taskId: String?, resolvedUrl: String? = null): String? {
        val directTaskId = taskId?.trim()?.takeIf { it.isNotEmpty() }
        if (directTaskId != null) {
            return "shofast_thumb_$directTaskId"
        }
        val extracted = resolvedUrl?.let { THUMBNAIL_PATH_TASK_ID_REGEX.find(it)?.groupValues?.getOrNull(1) }
        return extracted?.let { "shofast_thumb_$it" }
    }
}
