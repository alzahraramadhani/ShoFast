package com.shofast.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SamsungStyleTimePickerLogicTest {

    @Test
    fun initialLoopIndexMapsBackToExactHourAndMinute() {
        for (hour in 0 until TimeWheelLogic.HOURS_COUNT) {
            val idx = TimeWheelLogic.initialLoopIndex(hour, TimeWheelLogic.HOURS_COUNT)
            assertEquals(hour, TimeWheelLogic.valueForIndex(idx, TimeWheelLogic.HOURS_COUNT))
        }
        for (minute in 0 until TimeWheelLogic.MINUTES_COUNT) {
            val idx = TimeWheelLogic.initialLoopIndex(minute, TimeWheelLogic.MINUTES_COUNT)
            assertEquals(minute, TimeWheelLogic.valueForIndex(idx, TimeWheelLogic.MINUTES_COUNT))
        }
    }

    @Test
    fun valueForIndexWrapsAroundPositiveAndNegativeIndices() {
        assertEquals(0, TimeWheelLogic.valueForIndex(24, TimeWheelLogic.HOURS_COUNT))
        assertEquals(23, TimeWheelLogic.valueForIndex(-1, TimeWheelLogic.HOURS_COUNT))
        assertEquals(15, TimeWheelLogic.valueForIndex(75, TimeWheelLogic.MINUTES_COUNT))
        assertEquals(59, TimeWheelLogic.valueForIndex(-1, TimeWheelLogic.MINUTES_COUNT))
    }

    @Test
    fun resolveCenteredIndexSnapsAtHalfItemHeight() {
        assertEquals(120, TimeWheelLogic.resolveCenteredIndex(120, 0, 112))
        assertEquals(120, TimeWheelLogic.resolveCenteredIndex(120, 55, 112))
        assertEquals(121, TimeWheelLogic.resolveCenteredIndex(120, 56, 112))
        assertEquals(121, TimeWheelLogic.resolveCenteredIndex(120, 111, 112))
        assertEquals(120, TimeWheelLogic.resolveCenteredIndex(120, 40, 0))
    }

    @Test
    fun sanitizeTimeDigitsStripsNonDigitsAndCapsLength() {
        assertEquals("08", TimeWheelLogic.sanitizeTimeDigits("08:15"))
        assertEquals("19", TimeWheelLogic.sanitizeTimeDigits("a1b9c5"))
        assertEquals("", TimeWheelLogic.sanitizeTimeDigits("abc"))
    }

    @Test
    fun validateManualTimeAcceptsValid24HourInputs() {
        val morning = TimeWheelLogic.validateManualTime("08", "15")
        assertEquals(8, morning.hour)
        assertEquals(15, morning.minute)
        assertNull(morning.errorMessage)

        val singleDigits = TimeWheelLogic.validateManualTime("8", "5")
        assertEquals(8, singleDigits.hour)
        assertEquals(5, singleDigits.minute)
        assertNull(singleDigits.errorMessage)

        val midnight = TimeWheelLogic.validateManualTime("00", "00")
        assertEquals(0, midnight.hour)
        assertEquals(0, midnight.minute)
        assertNull(midnight.errorMessage)

        val endOfDay = TimeWheelLogic.validateManualTime("23", "59")
        assertEquals(23, endOfDay.hour)
        assertEquals(59, endOfDay.minute)
        assertNull(endOfDay.errorMessage)
    }

    @Test
    fun validateManualTimeRejectsOutOfRangeAndBlankInputs() {
        val badHour = TimeWheelLogic.validateManualTime("24", "00")
        assertNull(badHour.hour)
        assertNotNull(badHour.errorMessage)

        val badMinute = TimeWheelLogic.validateManualTime("12", "60")
        assertNull(badMinute.minute)
        assertNotNull(badMinute.errorMessage)

        val blankHour = TimeWheelLogic.validateManualTime("", "30")
        assertNull(blankHour.hour)
        assertNotNull(blankHour.errorMessage)

        val highValues = TimeWheelLogic.validateManualTime("99", "99")
        assertNull(highValues.hour)
        assertNotNull(highValues.errorMessage)
    }
}
