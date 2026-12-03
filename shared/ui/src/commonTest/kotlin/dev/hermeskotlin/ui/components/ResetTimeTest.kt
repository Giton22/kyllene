package dev.hermeskotlin.ui.components

import kotlin.test.Test
import kotlin.test.assertEquals

class ResetTimeTest {
    // Monday, October 6, 2025, on the device's calendar.
    private val now = LocalMoment(20_367, 2025, 10, 6, 1, 14, 5)
    private fun at(days: Int, hour: Int = 9, minute: Int = 0) = now.copy(
        epochDay = now.epochDay + days, day = now.day + days,
        dayOfWeek = (now.dayOfWeek - 1 + days) % 7 + 1, hour = hour, minute = minute,
    )
    private fun label(at: LocalMoment, current: LocalMoment = now, use24Hour: Boolean = false, words: TimeWords = TimeWords()) =
        resetTime(at, current, use24Hour, words)

    @Test
    fun sameCalendarDayUsesOnlyTheClock() {
        assertEquals("Resets at 4:30 PM", label(at(0, 16, 30)))
        assertEquals("Resets at 12:00 AM", label(at(0, 0)))
        assertEquals("Resets at 12:00 PM", label(at(0, 12)))
        assertEquals("Resets at 16:30", label(at(0, 16, 30), use24Hour = true))
    }

    @Test
    fun nextCalendarDaySaysTomorrow() {
        assertEquals("Resets tomorrow at 9:00 AM", label(at(1)))
    }

    @Test
    fun twoThroughSixDaysUseFullWeekdayWithoutDate() {
        assertEquals("Resets Wednesday at 9:00 AM", label(at(2)))
        assertEquals("Resets Friday at 9:00 AM", label(at(4)))
        assertEquals("Resets Sunday at 9:00 AM", label(at(6)))
    }

    @Test
    fun sevenCalendarDaysIncludeWeekdayDateAndClock() {
        assertEquals("Resets Monday, Oct 13, 2025 at 9:00 AM", label(at(7)))
    }

    @Test
    fun nearMidnightUsesCalendarBoundariesNotElapsedHours() {
        val late = now.copy(hour = 23, minute = 59)
        assertEquals("Resets tomorrow at 12:01 AM", label(at(1, 0, 1), current = late))
        assertEquals("Resets Monday, Oct 13, 2025 at 12:01 AM", label(at(7, 0, 1), current = late))
        assertEquals("Resets Sunday at 11:59 PM", label(at(6, 23, 59), current = now.copy(hour = 0, minute = 1)))
    }

    @Test
    fun wordsDateOrderAndTwentyFourHourClockAreLocalized() {
        val words = TimeWords(
            monthDay = "%2\$s. %1\$s", withYear = "%1\$s %2\$s",
            monthsShort = List(12) { "Okt" }, weekdays = listOf("Montag", "Dienstag", "Mittwoch", "Donnerstag", "Freitag", "Samstag", "Sonntag"),
            resetToday = "Zurücksetzung um %1\$s", resetTomorrow = "Zurücksetzung morgen um %1\$s",
            resetWeekday = "Zurücksetzung %1\$s um %2\$s", resetDate = "Zurücksetzung %1\$s, %2\$s um %3\$s",
        )
        assertEquals("Zurücksetzung um 16:30", label(at(0, 16, 30), use24Hour = true, words = words))
        assertEquals("Zurücksetzung morgen um 09:00", label(at(1), use24Hour = true, words = words))
        assertEquals("Zurücksetzung Mittwoch um 09:00", label(at(2), use24Hour = true, words = words))
        assertEquals("Zurücksetzung Montag, 13. Okt 2025 um 09:00", label(at(7), use24Hour = true, words = words))
    }
}
