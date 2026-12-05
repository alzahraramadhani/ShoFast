package com.shofast.app.data.local

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.Locale

/**
 * Canonical fixed-width UTC ISO-8601 timestamp helper for Room SQLite TEXT columns.
 *
 * Produces `uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'` (fixed 27-char UTC format) so SQLite
 * lexicographical `ORDER BY` on `scheduled_at`, `created_at`, `updated_at`, `posted_at`,
 * and `occurred_at` is strictly chronological across mixed timezone offsets
 * (`+07:00` vs `+00:00` vs `Z`) and variable-length fractional seconds (`04:00:00Z` vs
 * `04:00:00.123Z`, where `'.'` < `'Z'` in ASCII).
 */
object CanonicalTimestamp {

    private val CANONICAL_UTC_FORMATTER: DateTimeFormatter = DateTimeFormatterBuilder()
        .appendPattern("uuuu-MM-dd'T'HH:mm:ss")
        .appendFraction(ChronoField.MICRO_OF_SECOND, 6, 6, true)
        .appendLiteral('Z')
        .toFormatter(Locale.US)
        .withZone(ZoneOffset.UTC)

    fun formatUtc(instant: Instant): String = CANONICAL_UTC_FORMATTER.format(instant)

    fun nowUtc(): String = formatUtc(Instant.now())

    fun parseInstantOrNull(raw: String?): Instant? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val normalizedSeparator = if (trimmed.length > 10 && trimmed[10] == ' ') {
            trimmed.substring(0, 10) + 'T' + trimmed.substring(11)
        } else {
            trimmed
        }
        return try {
            OffsetDateTime.parse(normalizedSeparator).toInstant()
        } catch (_: Exception) {
            try {
                ZonedDateTime.parse(normalizedSeparator).toInstant()
            } catch (_: Exception) {
                try {
                    Instant.parse(normalizedSeparator)
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    fun normalizeToUtc(raw: String): String =
        parseInstantOrNull(raw)?.let { formatUtc(it) } ?: raw.trim()

    fun normalizeNullableToUtc(raw: String?): String? =
        raw?.let { normalizeToUtc(it) }

    fun parseToZoneOrNull(raw: String?, zone: ZoneId): ZonedDateTime? =
        parseInstantOrNull(raw)?.atZone(zone)
}
