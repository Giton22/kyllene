package dev.hermeskotlin.ui.components

import java.time.Instant
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals

class ResetTimeZoneTest {
    private fun inChicago(block: () -> Unit) {
        val previousZone = TimeZone.getDefault()
        val previousWords = TimeWords.current
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Chicago"))
            TimeWords.current = TimeWords()
            block()
        } finally {
            TimeZone.setDefault(previousZone)
            TimeWords.current = previousWords
        }
    }
    private fun label(now: String, reset: String) = resetTime(
        Instant.parse(reset).toEpochMilli(), use24Hour = false, nowMillis = Instant.parse(now).toEpochMilli(),
    )

    @Test
    fun localMidnightRatherThanUtcMidnightChangesTheLabel() = inChicago {
        assertEquals("Resets tomorrow at 12:01 AM", label("2026-12-03T05:59:00Z", "2026-12-03T06:01:00Z"))
        assertEquals("Resets at 6:01 PM", label("2026-12-02T23:59:00Z", "2026-12-03T00:01:00Z"))
    }

    @Test
    fun daylightSavingDoesNotTurnSevenCalendarDaysIntoSix() = inChicago {
        assertEquals("Resets Sunday, Mar 15, 2026 at 12:15 AM", label("2026-03-08T06:30:00Z", "2026-03-15T05:15:00Z"))
        assertEquals("Resets tomorrow at 12:15 AM", label("2026-11-01T05:30:00Z", "2026-11-02T06:15:00Z"))
    }

    @Test
    fun farFutureDateIncludesTheNewYear() = inChicago {
        assertEquals("Resets Monday, Jan 5, 2026 at 9:00 AM", label("2025-12-28T16:00:00Z", "2026-01-05T15:00:00Z"))
    }
}
