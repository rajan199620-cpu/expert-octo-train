package com.rajan.meditationtimer

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone

/**
 * What happens to a phone that no feature list mentions: it flies, its earbuds die, its battery
 * saver closes apps, someone presses Force stop. Each of these was a real bug, first seen on a real
 * Android system.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h740dp-xhdpi")
class RealLifeTest {
    @get:Rule(order = 0) val hang = HangDump()
    @get:Rule(order = 1) val compose = createEmptyComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val log get() = SessionLog.get(app)

    @Before
    fun clean() {
        for (name in listOf("settings", "sit_in_progress", "dnd", "reminder")) app.getSharedPreferences(name, 0).edit().clear().commit()
        SessionLog.resetForTests()
        File(app.filesDir, "sessions.csv").delete()
        SessionRepository.reset()
        SessionRepository.startCounting(false)
        SessionRepository.pendingBefore = 0
        Prefs(app).welcomeDone = true
        Prefs(app).readingSeenOn = LocalDate.now().toString()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, 7, 0)
    }

    @After
    fun tidy() = SessionRepository.reset()

    private fun idle(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))
    private fun earphonesOut() { app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)); idle(1) }

    private fun open(check: () -> Unit) = ActivityScenario.launch(MainActivity::class.java).use { compose.waitForIdle(); check() }

    private fun begin(config: SessionConfig, mode: AlertMode) {
        MeditationService.start(app, config, 0.5f, mode, false)
        Robolectric.buildService(MeditationService::class.java, shadowOf(app).nextStartedService).create().startCommand(0, 1)
    }

    @Test
    fun `a trip abroad with the backup connected leaves the history as it was`() {
        val home = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"))
            val india = ZoneId.of("Asia/Kolkata")
            log.merge((0L until 30L).map { SessionRecord(LocalDate.now(india).minusDays(it).atTime(6, 50).atZone(india).toInstant().toEpochMilli(), 1200, 1200) })
            val before = log.records.value
            var drive = History.toCsv(before, ZoneId.systemDefault(), deleted = log.deleted)
            for (zone in listOf("Asia/Dubai", "Europe/London", "Asia/Kolkata")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone))
                assertEquals("read in $zone", 0, log.merge(History.fromCsv(drive, ZoneId.systemDefault(), here = log.records.value), History.deletedFrom(drive)))
                drive = History.toCsv(log.records.value, ZoneId.systemDefault(), deleted = log.deleted)
            }
            assertEquals(before, log.records.value)
        } finally {
            TimeZone.setDefault(home)
        }
    }

    @Test
    fun `a sit is logged with the clock it was sat by`() {
        val home = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"))
            begin(SessionConfig(120, 5, 10, true), AlertMode.VIBRATE)
            idle(125)
            assertEquals(19_800, log.records.value.single().offsetSec)
            // On disk too, in the file the next launch reads.
            SessionLog.resetForTests()
            assertEquals(19_800, log.records.value.single().offsetSec)
        } finally {
            TimeZone.setDefault(home)
        }
    }

    @Test
    fun `after a force stop, opening the app brings the daily reminder back, and never pushes one that is on its way`() {
        Prefs(app).reminder = Reminder(true, 390, "After tea")
        ReminderScheduler.schedule(app)
        val manager = app.getSystemService(AlarmManager::class.java)
        val alarms = shadowOf(manager)
        val due = alarms.scheduledAlarms.single().triggerAtTime
        // Force stop, or a phone maker's battery cleaner, wipes the app's alarms without a word.
        manager.cancel(alarms.scheduledAlarms.single().operation!!)
        open { assertEquals(due, alarms.scheduledAlarms.single().triggerAtTime) }
        // Due ten minutes ago and a little late, as Android may be: opening the app leaves it to arrive.
        manager.cancel(alarms.scheduledAlarms.single().operation!!)
        val prefs = app.getSharedPreferences("reminder", 0)
        prefs.edit().putLong("armed_for", System.currentTimeMillis() - 10 * 60_000).commit()
        open { assertTrue(alarms.scheduledAlarms.isEmpty()) }
        // Hours late, it isn't coming: arm the next one.
        prefs.edit().putLong("armed_for", System.currentTimeMillis() - 3 * 3_600_000L).commit()
        open { assertEquals(1, alarms.scheduledAlarms.size) }
        // Switched off, opening the app arms nothing.
        Prefs(app).reminder = Reminder(false, 390, "")
        open { assertTrue(alarms.scheduledAlarms.isEmpty()) }
    }

    @Test
    fun `the finish screen waits for you when the phone closes the app after the bell`() {
        SessionRepository.pendingBefore = 2
        begin(SessionConfig(120, 5, 10, true), AlertMode.VIBRATE)
        idle(125)
        // The bell rang with the screen off; the battery saver closed the app before you picked it up.
        fun appClosed() { SessionRepository.reset(); SessionLog.resetForTests() }
        appClosed()
        open {
            compose.onNodeWithText("How do you feel now?").assertExists()
            compose.onNodeWithText("Deep").performScrollTo().performClick()
            compose.onNodeWithText("Save").performScrollTo().performClick()
        }
        assertEquals(5, log.records.value.single().rating)
        // Answered: not asked again.
        appClosed()
        open { compose.onNodeWithText("How do you feel now?").assertDoesNotExist() }
        // Days later the moment has passed; and a sit deleted meanwhile is not brought up.
        val sit = SitProgress(log.records.value.single().startedAtMs, 120, 120_000, before = 2)
        log.annotate(sit.startedAtMs, 0, "")
        SitCheckpoint(app).unreflected = Unreflected(sit, System.currentTimeMillis() - 7 * 3_600_000L)
        open { assertTrue(SessionRepository.state.value is SessionState.Idle) }
        SitCheckpoint(app).unreflected = Unreflected(sit, System.currentTimeMillis())
        log.delete(sit.startedAtMs)
        open { assertTrue(SessionRepository.state.value is SessionState.Idle) }
    }

    @Test
    fun `earphones coming out pause the rain instead of playing it to the room, and pausing the sit brings it back`() {
        val player = AmbientPlayer(app)
        player.start(Ambience.RAIN, 0.5f, fadeInMs = 50)
        earphonesOut()
        assertEquals(AmbientPlayer.State.PAUSED, player.state)
        player.pause()
        player.resume()
        assertEquals(AmbientPlayer.State.PLAYING, player.state)
        // Taken out during a phone call: the end of the call doesn't start the rain on the loudspeaker.
        val speaker = shadowOf(app.getSystemService(AudioManager::class.java)).lastAudioFocusRequest.listener
        speaker.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        earphonesOut()
        speaker.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(AmbientPlayer.State.PAUSED, player.state)
        player.stopNow()
        earphonesOut() // nothing playing, nothing to do
        assertEquals(AmbientPlayer.State.STOPPED, player.state)
    }

    /** Waits up to three real seconds: sound threads run on the real clock, not the test's. */
    private fun soon(check: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + 3_000
        while (!check()) { if (System.currentTimeMillis() > until) return false; Thread.sleep(10) }
        return true
    }

    @Test
    fun `pulled out or ended while the rain is still fading in, the sound really stops being made`() {
        // First seen on a real Android system: silent to the ear, still being generated to the end of
        // the sit, because the fade had stopped at 0.00000003 instead of 0 (about one time in seven).
        fun resting() = Thread.getAllStackTraces().any { (t, stack) ->
            t.name == "ambience" && stack.any { it.className == "java.lang.Object" && it.methodName.startsWith("wait") }
        }
        val already = AmbientPlayer.live.get()
        repeat(12) { i ->
            val player = AmbientPlayer(app)
            player.start(Ambience.RAIN, 0.5f, fadeInMs = 8_000)
            Thread.sleep(40L + 17 * i)
            if (i % 2 == 0) {
                earphonesOut()
                assertTrue("rests (try $i)", soon { resting() })
                player.stopNow()
            } else {
                player.stop(fadeOutMs = 90)
            }
            assertTrue("ends (try $i)", soon { AmbientPlayer.live.get() == already })
        }
    }

    @Test
    fun `earphones coming out mid-breath, the breath goes on by touch`() {
        // In the settle-in of a sit: six breaths a minute, an in and an out each.
        Chime.breathTicks.set(0)
        begin(SessionConfig(600, 5, 10, true, 0, settleSec = 60), AlertMode.BELL)
        idle(21)
        assertEquals("heard, not tapped", 0, Chime.breathTicks.get())
        earphonesOut()
        idle(40)
        assertEquals("the seven cues left, and one to say where you are", 8, Chime.breathTicks.get())
        idle(600)
        assertEquals(600, log.records.value.single().actualSec)

        // And in the Breathe tab: 16 cues in a minute of box breathing.
        val played = BreathBuzz.played.get()
        BreathService.start(app, BreathPattern.ALL.first { it.name == "Box" }, 1, SystemClock.elapsedRealtime(), BreathCue.SOUND)
        val breathe = Robolectric.buildService(BreathService::class.java, shadowOf(app).nextStartedService).create().startCommand(0, 1)
        idle(17)
        assertEquals(played, BreathBuzz.played.get())
        earphonesOut()
        idle(60)
        assertEquals("every cue after the first round", 11, BreathBuzz.played.get() - played)
        breathe.destroy()
    }

    @Test
    @Config(sdk = [35])
    fun `on Android 15 the app always switches its own Do Not Disturb rule off, whatever else is on`() {
        val manager = app.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationPolicyAccessGranted(true)
        val dnd = Dnd(app)
        dnd.engage()
        assertEquals(NotificationManager.INTERRUPTION_FILTER_PRIORITY, manager.currentInterruptionFilter)
        // A stricter bedtime mode begins mid-sit. (Android keeps that rule apart; only ours goes.)
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
        dnd.restore()
        assertEquals("our rule was told to stop", NotificationManager.INTERRUPTION_FILTER_ALL, manager.currentInterruptionFilter)
    }

    @Test
    fun `before Android 15 a Do Not Disturb you changed yourself mid-sit is left alone`() {
        val manager = app.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationPolicyAccessGranted(true)
        val dnd = Dnd(app)
        dnd.engage()
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
        dnd.restore()
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALARMS, manager.currentInterruptionFilter)
    }

    /** Every write to [name] ends in "No space left on device", as on a phone that is full. */
    private fun noRoomFor(name: String) {
        val file = File(app.filesDir, name).apply { delete() }
        Files.createSymbolicLink(file.toPath(), File("/dev/full").toPath())
    }

    @Test
    fun `on a phone with no storage left the sit ends as usual, is kept, and saves itself once there is room`() {
        assumeTrue(File("/dev/full").exists()) // Linux: here and on the build server
        val yesterday = SessionRecord(System.currentTimeMillis() - 86_400_000, 1200, 1200, 4, "yesterday")
        log.add(yesterday)
        noRoomFor("sessions.csv")
        noRoomFor("sessions.csv.tmp")
        // This used to crash at the final bell, and then each time the app was opened.
        begin(SessionConfig(120, 5, 10, true), AlertMode.VIBRATE)
        idle(125)
        assertTrue(SessionRepository.state.value is SessionState.Finished)
        assertEquals(2, log.records.value.size)
        assertTrue(log.unsaved.value)
        SessionRepository.reset()
        SitCheckpoint(app).unreflected = null
        open { compose.onNodeWithText("Your phone's storage is full").performScrollTo().assertIsDisplayed() }
        // Some room again: opening the app is enough.
        open { compose.onNodeWithText("Your phone's storage is full").assertDoesNotExist() }
        val kept = log.records.value
        SessionLog.resetForTests()
        assertEquals(kept, log.records.value)
        assertEquals(listOf(4, 0), log.records.value.map { it.rating })
    }

    @Test
    fun `no room to change the history leaves the saved one whole`() {
        assumeTrue(File("/dev/full").exists())
        val sits = (1L..3L).map { SessionRecord(System.currentTimeMillis() - it * 86_400_000, 1200, 1200) }
        log.merge(sits)
        val file = File(app.filesDir, "sessions.csv")
        val saved = file.readText()
        noRoomFor("sessions.csv.tmp")
        log.annotate(sits[0].startedAtMs, 5, "a note")
        assertEquals(saved, file.readText())
        assertEquals("a note", log.records.value.first { it.startedAtMs == sits[0].startedAtMs }.note)
        // The next sit brings everything that was waiting.
        log.add(SessionRecord(System.currentTimeMillis(), 600, 600))
        assertFalse(log.unsaved.value)
        SessionLog.resetForTests()
        assertEquals(4, log.records.value.size)
        assertTrue(log.records.value.any { it.note == "a note" })
    }

    @Test
    fun `wherever a dying battery cut the last line off, it never reads as another sit`() {
        val file = File(app.filesDir, "sessions.csv")
        fun sit(day: Int, minutes: Int, note: String = "") =
            SessionRecord(1_790_000_000_000 + day * 86_400_000L, minutes * 60, minutes * 60, 4, note, offsetSec = 19800)
        val whole = sit(0, 20, "first, \"quoted\"")
        val last = sit(1, 20, "a note \u2728")
        val start = (whole.encode() + "\n").toByteArray()
        val end = (last.encode() + "\n").toByteArray()
        for (cut in 0..end.size) {
            file.writeBytes(start + end.copyOf(cut))
            SessionLog.resetForTests()
            // "1200,12" used to load as a sit of 12 seconds, and the next sit to be glued to it.
            val kept = if (cut == end.size) listOf(whole, last) else listOf(whole)
            assertEquals("cut after $cut bytes", kept, log.records.value)
            log.add(sit(2, 10))
            SessionLog.resetForTests()
            assertEquals("the next sit, cut after $cut bytes", kept + sit(2, 10), log.records.value)
        }
    }

    @Test
    fun `a sit whose line was cut off comes back from what was written down during it`() {
        val sit = SitProgress(System.currentTimeMillis() - 1_300_000, 1200, 1_140_000)
        File(app.filesDir, "sessions.csv").writeText("${sit.startedAtMs},1200,1")
        SitCheckpoint(app).save(sit)
        SessionLog.resetForTests()
        open { compose.onNodeWithText("Your last sit was cut short").performScrollTo().assertIsDisplayed() }
        assertEquals(listOf(1140), log.records.value.map { it.actualSec })
    }

    @Test
    @Config(qualifiers = "w740dp-h360dp-land-xhdpi")
    fun `sideways, everything on the Mala tab can still be reached`() {
        open {
            compose.onNodeWithText("Mala").performClick()
            compose.onNodeWithText("Tap the circle", substring = true).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Reset").performScrollTo().assertIsDisplayed().performClick()
            compose.onNodeWithText("Tap again to reset").assertIsDisplayed()
        }
        assertNull(SitCheckpoint(app).unreflected)
    }
}
