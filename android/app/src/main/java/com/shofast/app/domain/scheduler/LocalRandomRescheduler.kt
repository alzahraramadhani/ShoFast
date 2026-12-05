package com.shofast.app.domain.scheduler

import java.security.SecureRandom
import java.time.Duration
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Random
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.min

/**
 * Offline Stratified Random Windowing rescheduler (WIB / Asia/Jakarta).
 *
 * Mirrors backend `app/services/scheduler.py` so Samsung A53/A54 can auto-reschedule
 * locally (e.g., when user presses [Batal] on the 10-second Overlay while the Windows PC
 * is powered off) without violating Anti-Bot Rule #3 (random minute+second + >=45m cooldown).
 */
@Singleton
class LocalRandomRescheduler @Inject constructor() {

    private val secureRng: Random = SecureRandom()

    fun validateWindowParameters(
        dailyQuota: Int,
        windowStart: LocalTime,
        windowEnd: LocalTime,
        minCooldownMinutes: Int = DEFAULT_MIN_COOLDOWN_MINUTES,
    ): Int {
        require(dailyQuota > 0) { "dailyQuota harus >= 1." }
        require(minCooldownMinutes >= MIN_ALLOWED_COOLDOWN_MINUTES) {
            "minCooldownMinutes minimal $MIN_ALLOWED_COOLDOWN_MINUTES menit " +
                "(disarankan >= $DEFAULT_MIN_COOLDOWN_MINUTES menit)."
        }

        val startSec = windowStart.toSecondOfDay()
        val endSec = windowEnd.toSecondOfDay()
        require(endSec > startSec) { "Jam selesai harus lebih besar dari jam mulai." }

        val totalWindowMinutes = (endSec - startSec) / 60
        val requiredMinutes = (dailyQuota - 1) * minCooldownMinutes
        require(totalWindowMinutes > 0 && requiredMinutes < totalWindowMinutes) {
            "Rentang waktu ($totalWindowMinutes menit) terlalu sempit untuk " +
                "$dailyQuota video/hari dengan cooldown $minCooldownMinutes menit."
        }
        return totalWindowMinutes
    }

    fun pickNextRandomSlot(
        dailyQuota: Int,
        windowStart: LocalTime,
        windowEnd: LocalTime,
        existingScheduledTimestamps: List<ZonedDateTime>,
        minCooldownMinutes: Int = DEFAULT_MIN_COOLDOWN_MINUTES,
        nowWib: ZonedDateTime = ZonedDateTime.now(WIB_ZONE),
        minLeadMinutes: Int = DEFAULT_MIN_LEAD_MINUTES,
        maxSearchDays: Int = MAX_SEARCH_DAYS,
        rng: Random = secureRng,
    ): ZonedDateTime {
        return generateRandomWindowSlots(
            itemCount = 1,
            dailyQuota = dailyQuota,
            windowStart = windowStart,
            windowEnd = windowEnd,
            existingScheduledTimestamps = existingScheduledTimestamps,
            minCooldownMinutes = minCooldownMinutes,
            nowWib = nowWib,
            minLeadMinutes = minLeadMinutes,
            maxSearchDays = maxSearchDays,
            rng = rng,
        ).first()
    }

    fun generateRandomWindowSlots(
        itemCount: Int,
        dailyQuota: Int,
        windowStart: LocalTime,
        windowEnd: LocalTime,
        existingScheduledTimestamps: List<ZonedDateTime>,
        minCooldownMinutes: Int = DEFAULT_MIN_COOLDOWN_MINUTES,
        nowWib: ZonedDateTime = ZonedDateTime.now(WIB_ZONE),
        minLeadMinutes: Int = DEFAULT_MIN_LEAD_MINUTES,
        maxSearchDays: Int = MAX_SEARCH_DAYS,
        rng: Random = secureRng,
    ): List<ZonedDateTime> {
        require(itemCount >= 0) { "itemCount tidak boleh negatif." }
        if (itemCount == 0) return emptyList()
        require(minLeadMinutes >= 0) { "minLeadMinutes tidak boleh negatif." }
        require(maxSearchDays >= 1) { "maxSearchDays harus >= 1." }

        val totalWindowMinutes = validateWindowParameters(
            dailyQuota = dailyQuota,
            windowStart = windowStart,
            windowEnd = windowEnd,
            minCooldownMinutes = minCooldownMinutes,
        )

        val normalizedNow = nowWib.withZoneSameInstant(WIB_ZONE)
        val earliestAllowed = normalizedNow.plusMinutes(minLeadMinutes.toLong())
        val minCooldownSeconds = minCooldownMinutes.toLong() * 60L

        val occupied = existingScheduledTimestamps
            .map { it.withZoneSameInstant(WIB_ZONE) }
            .sorted()
            .toMutableList()

        val bucketMinutes = totalWindowMinutes.toDouble() / dailyQuota.toDouble()
        val safeMargin = min(10, (bucketMinutes * 0.15).toInt())

        val results = mutableListOf<ZonedDateTime>()
        var currentDate = normalizedNow.toLocalDate()

        for (dayIndex in 0 until maxSearchDays) {
            if (results.size >= itemCount) break

            val dayStart = ZonedDateTime.of(currentDate, windowStart, WIB_ZONE)
            val dayEnd = ZonedDateTime.of(currentDate, windowEnd, WIB_ZONE)

            if (dayEnd.isAfter(earliestAllowed)) {
                val dayExisting = occupied.count { it.toLocalDate() == currentDate }
                val remainingQuotaToday = max(0, dailyQuota - dayExisting)

                if (remainingQuotaToday > 0) {
                    var pickedToday = 0

                    // Pass 1: Stratified bucket sampling across the daily active window
                    for (bucketIdx in 0 until dailyQuota) {
                        if (results.size >= itemCount || pickedToday >= remainingQuotaToday) break

                        val rawBStart = (bucketIdx * bucketMinutes).toInt()
                        val rawBEnd = max(rawBStart, ((bucketIdx + 1) * bucketMinutes).toInt() - 1)

                        var bStart = rawBStart + safeMargin
                        var bEnd = ((bucketIdx + 1) * bucketMinutes).toInt() - safeMargin
                        if (bEnd <= bStart) {
                            bStart = rawBStart
                            bEnd = rawBEnd
                        }

                        var chosen = sampleCandidate(
                            dayStart = dayStart,
                            dayEnd = dayEnd,
                            startMin = bStart,
                            endMin = bEnd,
                            earliestAllowed = earliestAllowed,
                            occupied = occupied,
                            minCooldownSeconds = minCooldownSeconds,
                            rng = rng,
                            attempts = 20,
                        )
                        if (chosen == null && (bStart != rawBStart || bEnd != rawBEnd)) {
                            chosen = sampleCandidate(
                                dayStart = dayStart,
                                dayEnd = dayEnd,
                                startMin = rawBStart,
                                endMin = rawBEnd,
                                earliestAllowed = earliestAllowed,
                                occupied = occupied,
                                minCooldownSeconds = minCooldownSeconds,
                                rng = rng,
                                attempts = 20,
                            )
                        }

                        if (chosen != null) {
                            results.add(chosen)
                            occupied.add(chosen)
                            pickedToday++
                        }
                    }

                    // Pass 2: Full-window fallback if existing slots blocked individual buckets
                    while (results.size < itemCount && pickedToday < remainingQuotaToday) {
                        val fallback = sampleCandidate(
                            dayStart = dayStart,
                            dayEnd = dayEnd,
                            startMin = 0,
                            endMin = max(0, totalWindowMinutes - 1),
                            earliestAllowed = earliestAllowed,
                            occupied = occupied,
                            minCooldownSeconds = minCooldownSeconds,
                            rng = rng,
                            attempts = 40,
                        ) ?: break
                        results.add(fallback)
                        occupied.add(fallback)
                        pickedToday++
                    }
                }
            }

            currentDate = currentDate.plusDays(1)
        }

        if (results.size < itemCount) {
            throw IllegalStateException(
                "Gagal menjadwalkan semua item (${results.size}/$itemCount) " +
                    "dalam batas $maxSearchDays hari."
            )
        }

        return results.sorted()
    }

    private fun sampleCandidate(
        dayStart: ZonedDateTime,
        dayEnd: ZonedDateTime,
        startMin: Int,
        endMin: Int,
        earliestAllowed: ZonedDateTime,
        occupied: List<ZonedDateTime>,
        minCooldownSeconds: Long,
        rng: Random,
        attempts: Int,
    ): ZonedDateTime? {
        if (endMin < startMin) return null
        val minuteSpan = endMin - startMin + 1
        repeat(attempts) {
            val randMin = startMin + rng.nextInt(minuteSpan)
            val randSec = 5 + rng.nextInt(50) // [5..54]
            val candidate = dayStart.plusMinutes(randMin.toLong()).plusSeconds(randSec.toLong())
            if (isCandidateValid(candidate, dayStart, dayEnd, earliestAllowed, occupied, minCooldownSeconds)) {
                return candidate
            }
        }
        return null
    }

    private fun isCandidateValid(
        candidate: ZonedDateTime,
        dayStart: ZonedDateTime,
        dayEnd: ZonedDateTime,
        earliestAllowed: ZonedDateTime,
        occupied: List<ZonedDateTime>,
        minCooldownSeconds: Long,
    ): Boolean {
        if (candidate.isBefore(dayStart) || candidate.isAfter(dayEnd)) return false
        if (!candidate.isAfter(earliestAllowed)) return false
        val minCooldownDuration = Duration.ofSeconds(minCooldownSeconds)
        return occupied.all { occ ->
            Duration.between(candidate, occ).abs() >= minCooldownDuration
        }
    }

    companion object {
        val WIB_ZONE: ZoneId = ZoneId.of("Asia/Jakarta")
        const val DEFAULT_MIN_COOLDOWN_MINUTES = 45
        const val MIN_ALLOWED_COOLDOWN_MINUTES = 45
        const val DEFAULT_MIN_LEAD_MINUTES = 10
        const val MAX_SEARCH_DAYS = 365
    }
}
