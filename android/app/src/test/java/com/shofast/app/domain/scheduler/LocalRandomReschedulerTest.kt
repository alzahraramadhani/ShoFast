package com.shofast.app.domain.scheduler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.Random
import kotlin.math.abs

class LocalRandomReschedulerTest {

    private val rescheduler = LocalRandomRescheduler()

    @Test
    fun generatesSlotsStrictlyInsideWibWindowWith45MinCooldownAndQuota() {
        val nowWib = ZonedDateTime.of(
            LocalDate.of(2026, 12, 5),
            LocalTime.of(8, 0, 0),
            LocalRandomRescheduler.WIB_ZONE,
        )
        val existing = listOf(
            ZonedDateTime.of(2026, 12, 5, 10, 15, 22, 0, LocalRandomRescheduler.WIB_ZONE),
            ZonedDateTime.of(2026, 12, 5, 14, 30, 11, 0, LocalRandomRescheduler.WIB_ZONE),
        )

        val slots = rescheduler.generateRandomWindowSlots(
            itemCount = 8,
            dailyQuota = 3,
            windowStart = LocalTime.of(9, 0),
            windowEnd = LocalTime.of(17, 0),
            existingScheduledTimestamps = existing,
            minCooldownMinutes = 45,
            nowWib = nowWib,
            rng = Random(42L),
        )

        assertEquals(8, slots.size)
        val allSlots = (existing + slots).sorted()

        // Every slot must be in WIB, after now + 10m, and within [09:00, 17:00]
        for (slot in slots) {
            assertEquals(LocalRandomRescheduler.WIB_ZONE, slot.zone)
            assertTrue(slot.isAfter(nowWib.plusMinutes(10)))
            val localTime = slot.toLocalTime()
            assertTrue(!localTime.isBefore(LocalTime.of(9, 0)))
            assertTrue(!localTime.isAfter(LocalTime.of(17, 0)))
        }

        // Daily quota (existing + new) <= 3 per calendar day
        val countByDay = allSlots.groupingBy { it.toLocalDate() }.eachCount()
        assertTrue(countByDay.values.all { it <= 3 })
        assertEquals(3, countByDay[LocalDate.of(2026, 12, 5)])

        // Pairwise distance >= 45 minutes
        for (i in 0 until allSlots.size - 1) {
            val diffSec = abs(Duration.between(allSlots[i], allSlots[i + 1]).seconds)
            assertTrue(
                "Expected >= 2700s cooldown, got ${diffSec}s between ${allSlots[i]} and ${allSlots[i + 1]}",
                diffSec >= 45L * 60L,
            )
        }
    }

    @Test
    fun spillsToNextDayWhenTodayWindowAlreadyPassed() {
        val lateEvening = ZonedDateTime.of(
            LocalDate.of(2026, 12, 5),
            LocalTime.of(17, 30, 0),
            LocalRandomRescheduler.WIB_ZONE,
        )

        val slot = rescheduler.pickNextRandomSlot(
            dailyQuota = 3,
            windowStart = LocalTime.of(9, 0),
            windowEnd = LocalTime.of(17, 0),
            existingScheduledTimestamps = emptyList(),
            minCooldownMinutes = 45,
            nowWib = lateEvening,
        )

        assertEquals(LocalDate.of(2026, 12, 6), slot.toLocalDate())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsCooldownBelow45Minutes() {
        rescheduler.validateWindowParameters(
            dailyQuota = 3,
            windowStart = LocalTime.of(9, 0),
            windowEnd = LocalTime.of(17, 0),
            minCooldownMinutes = 30,
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsWindowTooNarrowForQuotaAndCooldown() {
        rescheduler.validateWindowParameters(
            dailyQuota = 5,
            windowStart = LocalTime.of(9, 0),
            windowEnd = LocalTime.of(11, 0), // 120m < (5-1)*45m = 180m
            minCooldownMinutes = 45,
        )
    }

    @Test(expected = IllegalStateException::class)
    fun triggersCircuitBreakerWhenMaxSearchDaysExhausted() {
        val nowWib = ZonedDateTime.of(2026, 12, 5, 8, 0, 0, 0, LocalRandomRescheduler.WIB_ZONE)
        rescheduler.generateRandomWindowSlots(
            itemCount = 10,
            dailyQuota = 2,
            windowStart = LocalTime.of(9, 0),
            windowEnd = LocalTime.of(17, 0),
            existingScheduledTimestamps = emptyList(),
            minCooldownMinutes = 45,
            nowWib = nowWib,
            maxSearchDays = 2, // max 4 slots across 2 days, cannot fit 10
        )
    }

    @Test
    fun usesRandomizedMinutesAndSecondsAcrossRuns() {
        val nowWib = ZonedDateTime.of(2026, 12, 5, 7, 0, 0, 0, LocalRandomRescheduler.WIB_ZONE)
        val picks = (1..10).map {
            rescheduler.pickNextRandomSlot(
                dailyQuota = 5,
                windowStart = LocalTime.of(9, 0),
                windowEnd = LocalTime.of(17, 0),
                existingScheduledTimestamps = emptyList(),
                minCooldownMinutes = 45,
                nowWib = nowWib,
            )
        }.toSet()
        assertTrue("Expected randomized distinct slots across runs", picks.size > 1)
    }

    @Test
    fun enforcesExactCooldownWithSubSecondNanosecondPrecisionAndMidnightBoundary() {
        val existingWithNanos = ZonedDateTime.of(
            2026,
            12,
            5,
            10,
            0,
            0,
            800_000_000, // 10:00:00.800 WIB
            LocalRandomRescheduler.WIB_ZONE,
        )
        val nowWib = ZonedDateTime.of(2026, 12, 5, 8, 0, 0, 0, LocalRandomRescheduler.WIB_ZONE)
        val slots = rescheduler.generateRandomWindowSlots(
            itemCount = 4,
            dailyQuota = 5,
            windowStart = LocalTime.of(9, 0),
            windowEnd = LocalTime.of(17, 0),
            existingScheduledTimestamps = listOf(existingWithNanos),
            minCooldownMinutes = 45,
            nowWib = nowWib,
            rng = Random(99L),
        )
        for (slot in slots) {
            val exactGap = Duration.between(slot, existingWithNanos).abs()
            assertTrue(
                "Expected exact gap >= PT45M, got $exactGap",
                exactGap >= Duration.ofMinutes(45),
            )
        }

        // Midnight WIB rollover with dailyQuota = 1
        val nearMidnight = ZonedDateTime.of(2026, 12, 5, 23, 55, 0, 0, LocalRandomRescheduler.WIB_ZONE)
        val nextDaySlot = rescheduler.pickNextRandomSlot(
            dailyQuota = 1,
            windowStart = LocalTime.of(0, 0),
            windowEnd = LocalTime.of(1, 0),
            existingScheduledTimestamps = emptyList(),
            minCooldownMinutes = 45,
            nowWib = nearMidnight,
            rng = Random(7L),
        )
        assertEquals(LocalDate.of(2026, 12, 6), nextDaySlot.toLocalDate())
        assertTrue(nextDaySlot.isAfter(nearMidnight.plusMinutes(10)))
    }
}
