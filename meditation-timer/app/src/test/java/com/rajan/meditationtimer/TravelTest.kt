package com.rajan.meditationtimer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlin.random.Random

/**
 * The history on a phone that travels. The backup used to hold only the time on the wall: one trip
 * abroad with the Google backup connected read every sit as a new one a few hours off, so 30 sits
 * came home as 90.
 */
class TravelTest {
    private val india = ZoneId.of("Asia/Kolkata")
    private val zones = listOf("Asia/Kolkata", "Asia/Dubai", "Europe/London", "America/New_York", "Asia/Kathmandu", "Pacific/Kiritimati", "UTC").map(ZoneId::of)
    private val today = LocalDate.of(2026, 12, 24)

    private fun sit(day: LocalDate, zone: ZoneId = india, time: LocalTime = LocalTime.of(6, 50), clock: Boolean = true, note: String = ""): SessionRecord {
        val at = day.atTime(time).atZone(zone)
        return SessionRecord(at.toInstant().toEpochMilli(), 1200, 1200, 4, note, offsetSec = if (clock) at.offset.totalSeconds else null)
    }

    /** What every sync does (see GoogleBackup): bring in Drive's copy, then upload the result. */
    private fun sync(phone: List<SessionRecord>, drive: String, zone: ZoneId): List<SessionRecord> {
        val known = phone.map { it.startedAtMs / 60_000 }.toMutableSet()
        return (phone + History.fromCsv(drive, zone, here = phone).filter { known.add(it.startedAtMs / 60_000) }).sortedBy { it.startedAtMs }
    }

    /** The file as the app wrote it before "started_at": no way to tell which clock it means. */
    private fun oldFile(sits: List<SessionRecord>, zone: ZoneId) =
        History.toCsv(sits.map { it.copy(offsetSec = null) }, zone).lines().joinToString("\n") { it.substringBeforeLast(',') }

    @Test
    fun `any number of flights leaves the same sits`() {
        val rnd = Random(4)
        repeat(40) {
            // Some from before sits recorded their clock, some after.
            var phone = (0L until rnd.nextLong(1, 60)).filter { rnd.nextInt(5) > 0 }
                .map { sit(today.minusDays(it), time = LocalTime.of(rnd.nextInt(24), rnd.nextInt(60)), clock = rnd.nextBoolean()) }.sortedBy { it.startedAtMs }
            val real = phone
            var drive = History.toCsv(phone, india)
            repeat(6) {
                val zone = zones.random(rnd)
                phone = sync(phone, drive, zone)
                drive = History.toCsv(phone, zone)
            }
            assertEquals(real, phone)
            // And a new phone, set up anywhere, gets exactly those sits, clocks included.
            assertEquals(real, History.fromCsv(drive, zones.random(rnd)))
        }
    }

    @Test
    fun `a sit keeps the day and time you sat it, wherever you are now`() {
        val evening = sit(today, time = LocalTime.of(1, 10))
        for (zone in zones) {
            assertEquals(today, evening.day(zone))
            assertEquals(LocalDateTime.of(today, LocalTime.of(1, 10)), evening.local(zone))
        }
        // Without its own clock (an older sit) it is told by the phone's, as it always was.
        assertEquals(today.minusDays(1), evening.copy(offsetSec = null).day(ZoneId.of("Europe/London")))
        // A month of dawn sits, seen from Los Angeles: still a sit on every day, not a day off.
        val month = (0L until 30L).map { sit(today.minusDays(it), time = LocalTime.of(6, 50)) }
        val there = ZoneId.of("America/Los_Angeles")
        assertEquals((0L until 30L).map { today.minusDays(it) }.toSet(), month.map { it.day(there) }.toSet())
        assertEquals(30, History.summarize(month, there, today).currentStreak)
    }

    @Test
    fun `an old backup written in another time zone is recognised by the sits already here`() {
        val phone = (0L until 40L).map { sit(today.minusDays(it), clock = it % 2 == 0L) }.sortedBy { it.startedAtMs }
        for (zone in zones) assertEquals("written in India, read in $zone", phone, sync(phone, oldFile(phone, india), zone))
        // Sits only the other phone had come in at their true time, not at this zone's reading of it.
        val extra = sit(today.minusDays(3), time = LocalTime.of(21, 5), clock = false)
        assertEquals((phone + extra).sortedBy { it.startedAtMs }, sync(phone, oldFile(phone + extra, india), ZoneId.of("Europe/London")))
        // Through a change of the clocks too: summer and winter sits are an hour apart in the file.
        val newYork = ZoneId.of("America/New_York")
        val year = (0L until 300L step 3).map { sit(today.minusDays(it), newYork, clock = false) }.sortedBy { it.startedAtMs }
        assertEquals(year, sync(year, oldFile(year, newYork), india))
        // And mostly winter sits, with the summer ones an hour off.
        val winter = (0L until 150L step 2).map { sit(LocalDate.of(2026, 3, 20).minusDays(it), newYork, clock = false) }.sortedBy { it.startedAtMs }
        assertEquals(winter, sync(winter, oldFile(winter, newYork), india))
        // A new phone with only the last ten sits, and a file with all forty.
        assertEquals(phone.map { it.startedAtMs }, sync(phone.takeLast(10), oldFile(phone, india), newYork).map { it.startedAtMs })
    }

    @Test
    fun `an old backup is read by this phone's clock when nothing says otherwise`() {
        val sits = (0L until 10L).map { sit(today.minusDays(it), clock = false) }.sortedBy { it.startedAtMs }
        assertEquals(sits, History.fromCsv(oldFile(sits, india), india)) // a new phone
        assertEquals(sits, History.fromCsv(oldFile(sits, india), india, here = sits.take(4))) // some already here
        val others = (0L until 10L).map { sit(today.minusDays(200 + it), time = LocalTime.of(20, 3), clock = false) }
        assertEquals(sits, History.fromCsv(oldFile(sits, india), india, here = others)) // different sits altogether
        // Two of them happen to be exactly three hours apart from sits here: chance, not a flight.
        val alike = (0L until 10L).map { sit(today.minusDays(it), time = if (it < 2) LocalTime.of(9, 50) else LocalTime.of(9, 50 + it.toInt()), clock = false) }.sortedBy { it.startedAtMs }
        assertEquals(alike, History.fromCsv(oldFile(alike, india), india, here = sits))
    }

    @Test
    fun `log lines carry the clock, and lines from before it still read`() {
        val r = sit(today, ZoneId.of("America/St_Johns"), note = "a, b")
        assertEquals(-12_600, r.offsetSec)
        assertEquals(r, SessionRecord.decode(r.encode()))
        val old = r.copy(offsetSec = null)
        assertEquals(8, old.encode().split(',').size) // exactly the line older versions wrote
        assertEquals(old, SessionRecord.decode(old.encode()))
        assertNull(SessionRecord.decode(old.encode() + ",999999")) // no clock is that far from UTC
        assertNull(SessionRecord.decode(old.encode() + ",19800,1"))
    }

    @Test
    fun `an edited backup can't restore an impossible sit, and a spreadsheet's times still read`() {
        fun rows(vararg row: String) = History.fromCsv("date,start,planned_min,actual_min,rating,note\n" + row.joinToString("\n") + "\n", india)
        for (bad in listOf("-20", "0", "NaN", "Infinity", "1e9", "1441", "")) {
            assertTrue("sat $bad min", rows("2026-12-01,06:50,20.0,$bad,,").isEmpty())
            assertTrue("planned $bad min", rows("2026-12-01,06:50,$bad,20.0,,").isEmpty())
        }
        assertEquals(24 * 3600, rows("2026-12-01,06:50,1440,1440,,").single().actualSec)
        val sixFifty = rows("2026-12-01,06:50,20,20,,")
        assertEquals(1, sixFifty.size)
        for (time in listOf("6:50", "06:50:00", "6:50:00")) assertEquals(time, sixFifty, rows("2026-12-01,$time,20,20,,"))
        // A spreadsheet that rewrites the date leaves "started_at" alone, and that is enough.
        val mangled = History.fromCsv("date,start,planned_min,actual_min,rating,note,before,after,noticed,started_at\n24-12-2026,6:50,20,20,4,,,,,2026-12-24T06:50:00+05:30\n", ZoneId.of("UTC"))
        assertEquals(listOf(sit(today)), mangled)
    }

    @Test
    fun `clocks at exactly UTC are told apart from unknown ones`() {
        val london = sit(today, ZoneId.of("Europe/London"))
        assertEquals(0, london.offsetSec)
        assertEquals(listOf(london, london.copy(startedAtMs = london.startedAtMs + 3_600_000, offsetSec = null)),
            History.fromCsv(History.toCsv(listOf(london, london.copy(startedAtMs = london.startedAtMs + 3_600_000, offsetSec = null)), india), india))
        assertEquals(19_800, clockOffsetSec(london.startedAtMs, india))
    }
}
