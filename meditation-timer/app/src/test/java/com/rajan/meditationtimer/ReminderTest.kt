package com.rajan.meditationtimer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class ReminderTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private fun at(h: Int, m: Int) = ZonedDateTime.of(2026, 10, 1, h, m, 0, 0, zone)

    @Test
    fun firesLaterTodayOrTomorrow() {
        val r = Reminder(true, 7 * 60 + 30, "")
        assertEquals(at(7, 30), r.nextAt(at(6, 0)))
        assertEquals(at(7, 30).plusDays(1), r.nextAt(at(7, 30)))
        assertEquals(at(7, 30).plusDays(1), r.nextAt(at(21, 0)))
    }

    @Test
    fun timeLabelIsTwelveHour() {
        assertEquals("7:05 am", Reminder(true, 7 * 60 + 5, "").timeLabel)
        assertEquals("12:00 pm", Reminder(true, 12 * 60, "").timeLabel)
        assertEquals("12:15 am", Reminder(true, 15, "").timeLabel)
        assertEquals("9:30 pm", Reminder(true, 21 * 60 + 30, "").timeLabel)
    }

    @Test
    fun messageUsesTheHabitAsTheCue() {
        assertEquals("After morning tea" to "That's your cue: sit for 10 minutes.", Reminder(true, 0, " after morning tea. ").message(10))
        assertEquals("Time to sit" to "Your usual 20 minutes, whenever you're ready.", Reminder(true, 0, "  ").message(20))
    }

    @Test
    fun skipsDaysYouHaveAlreadySat() {
        val today = LocalDate.of(2026, 10, 1)
        assertFalse(Reminder.shouldNotify(setOf(today), at(7, 0)))
        assertTrue(Reminder.shouldNotify(setOf(today.minusDays(1)), at(7, 0)))
    }

    @Test
    fun theReminderKeepsToTheClockOnTheWallWhenClocksChange() {
        // 7:00 is 7:00 the morning the clocks go forward or back; it used to come at 8:00 or 6:00.
        val zone = ZoneId.of("America/New_York")
        val seven = Reminder(true, 7 * 60, "")
        for (day in listOf(LocalDate.of(2026, 3, 8), LocalDate.of(2026, 11, 1))) {
            assertEquals(day.atTime(7, 0).atZone(zone), seven.nextAt(day.atTime(0, 5).atZone(zone)))
        }
        // Any time, in zones with odd clocks: always later than now, at the time set, once a day, none skipped.
        for (name in listOf("Asia/Kolkata", "Asia/Kathmandu", "America/New_York", "Australia/Lord_Howe", "America/St_Johns")) {
            for (minute in listOf(0, 1, 150, 390, 1439)) {
                val reminder = Reminder(true, minute, "")
                var now = LocalDate.of(2026, 1, 1).atStartOfDay(ZoneId.of(name)).minusMinutes(1)
                repeat(370) { n ->
                    val next = reminder.nextAt(now)
                    assertEquals("$name $minute", LocalDate.of(2026, 1, 1).plusDays(n.toLong()), next.toLocalDate())
                    assertTrue(next.isAfter(now))
                    // A time that doesn't exist (2:30 as clocks go forward) comes as soon after as it can.
                    if (next.toLocalDate().atTime(minute / 60, minute % 60).let { next.zone.rules.getValidOffsets(it).isNotEmpty() }) assertEquals(minute, next.hour * 60 + next.minute)
                    now = next
                }
            }
        }
    }
}
