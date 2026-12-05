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

    /**
     * Parses RFC 3339 / ISO-8601 / PostgreSQL TIMESTAMPTZ strings with an explicit timezone offset:
     * - `Z` / `z`
     * - `+HH:MM:ss`, `+HHMMss`, `+HH:MM`, `+HHMM`, `+HH` (PostgreSQL `TIMESTAMPTZ::text` default)
     * - Optional trailing `[Region/Zone]` suffix (e.g., `+07:00[Asia/Jakarta]`)
     * - Optional fractional seconds (1–9 digits)
     *
     * Intentionally rejects naive timestamps without any timezone offset.
     */
    private val FLEXIBLE_OFFSET_FORMATTER: DateTimeFormatter = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .append(DateTimeFormatter.ISO_LOCAL_DATE)
        .appendLiteral('T')
        .append(DateTimeFormatter.ISO_LOCAL_TIME)
        .optionalStart().appendOffset("+HH:MM:ss", "Z").optionalEnd()
        .optionalStart().appendOffset("+HHMMss", "Z").optionalEnd()
        .optionalStart().appendOffset("+HH:MM", "Z").optionalEnd()
        .optionalStart().appendOffset("+HHMM", "Z").optionalEnd()
        .optionalStart().appendOffset("+HH", "Z").optionalEnd()
        .optionalStart()
        .appendLiteral('[')
        .parseCaseSensitive()
        .appendZoneRegionId()
        .appendLiteral(']')
        .optionalEnd()
        .toFormatter(Locale.US)

    fun formatUtc(instant: Instant): String = CANONICAL_UTC_FORMATTER.format(instant)

    fun nowUtc(): String = formatUtc(Instant.now())

    fun parseInstantOrNull(raw: String?): Instant? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val normalizedSeparator = if (trimmed.length > 10 && (trimmed[10] == ' ' || trimmed[10] == 't')) {
            trimmed.substring(0, 10) + 'T' + trimmed.substring(11)
        } else {
            trimmed
        }
        return try {
            OffsetDateTime.parse(normalizedSeparator, FLEXIBLE_OFFSET_FORMATTER).toInstant()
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

    fun normalizeNullableToUtc(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return normalizeToUtc(raw)
    }

    fun parseToZoneOrNull(raw: String?, zone: ZoneId): ZonedDateTime? =
        parseInstantOrNull(raw)?.atZone(zone)
}
