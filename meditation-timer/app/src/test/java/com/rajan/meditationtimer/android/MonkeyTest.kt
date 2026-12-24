package com.rajan.meditationtimer

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.time.LocalDate
import java.util.TimeZone
import kotlin.random.Random

/**
 * A monkey using the whole app: the real screens wired to the real services, which Robolectric
 * leaves apart. It taps, types, turns the phone, locks it, presses the notification's buttons,
 * pulls the earphones out, flies abroad, fills the storage up, lets time run, and has Android kill
 * the app. After every step the app must still make sense (see [invariants]).
 *
 * Seeded, so a failure repeats, and says the last steps that led to it. For a longer look:
 * MONKEY_SEED=7 MONKEY_STEPS=1000 ./gradlew testDebugUnitTest --tests '*MonkeyTest'
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h740dp-xhdpi")
class MonkeyTest {
    @get:Rule(order = 0) val hang = HangDump()
    @get:Rule(order = 1) val compose = createEmptyComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var scenario: ActivityScenario<MainActivity>? = null
    private var sit: ServiceController<MeditationService>? = null
    private var breathe: ServiceController<BreathService>? = null
    private var startId = 0
    private var simulated = 0L
    private var begins = 0
    private val trail = ArrayDeque<String>()

    @Before fun clean() {
        for (p in listOf("settings", "sit_in_progress", "dnd", "google_backup", "autobackup", "reminder")) app.getSharedPreferences(p, 0).edit().clear().commit()
        SessionLog.resetForTests(); File(app.filesDir, "sessions.csv").delete()
        SessionRepository.reset(); SessionRepository.startCounting(false)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationPolicyAccessGranted(true)
    }

    @After fun close() { runCatching { scenario?.close() }; TimeZone.setDefault(TimeZone.getTimeZone("UTC")) }

    /** Lets the screen move on without waiting for animations that never end (a breathing exercise). */
    private fun settle() { compose.mainClock.autoAdvance = false; repeat(4) { compose.mainClock.advanceTimeBy(250); shadowOf(Looper.getMainLooper()).idle() } }
    private fun dark(ms: Long) { simulated += ms; shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)) }
    private fun idle(ms: Long) { simulated += ms; shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)); settle() }

    private fun launch(intent: Intent? = null) {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        scenario = if (intent == null) ActivityScenario.launch(MainActivity::class.java) else ActivityScenario.launch(intent)
        settle()
    }

    /** Hands service starts and stops to real services, as Android does. */
    private fun pump() {
        repeat(20) {
            val i = shadowOf(app).nextStartedService ?: return@repeat
            when (i.component?.className) {
                MeditationService::class.java.name -> {
                    if (i.action?.endsWith("START") == true) begins++
                    val c = sit ?: Robolectric.buildService(MeditationService::class.java, i).create().also { sit = it }
                    c.withIntent(i).startCommand(0, ++startId)
                }
                BreathService::class.java.name -> {
                    val c = breathe ?: Robolectric.buildService(BreathService::class.java, i).create().also { breathe = it }
                    c.withIntent(i).startCommand(0, ++startId)
                }
            }
        }
        repeat(5) {
            val i = shadowOf(app).nextStoppedService ?: return@repeat
            if (i.component?.className == BreathService::class.java.name) { breathe?.destroy(); breathe = null }
        }
        sit?.let { if (shadowOf(it.get()).isStoppedBySelf) { it.destroy(); sit = null } }
        breathe?.let { if (shadowOf(it.get()).isStoppedBySelf) { it.destroy(); breathe = null } }
    }

    private val logFiles = listOf("sessions.csv", "sessions.csv.tmp").map { File(app.filesDir, it) }
    private var fullWith: ByteArray? = null

    /** The phone's storage is full: what's on the disk stays, and nothing more fits (Linux's /dev/full). */
    private fun fillStorage() {
        fullWith = logFiles[0].let { if (it.exists()) it.readBytes() else ByteArray(0) }
        for (f in logFiles) { f.delete(); Files.createSymbolicLink(f.toPath(), File("/dev/full").toPath()) }
    }

    private fun freeStorage() {
        val before = fullWith ?: return
        // A file of its own again means the app has found room for everything by itself.
        val waiting = Files.isSymbolicLink(logFiles[0].toPath())
        for (f in logFiles) if (Files.isSymbolicLink(f.toPath())) f.delete()
        if (waiting) logFiles[0].writeBytes(before)
        fullWith = null
    }

    private fun field(o: Any, name: String): Any? = o.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(o)

    /** Android kills the process: nothing gets a goodbye, only what is on disk is left. */
    private fun killProcess() {
        for (s in listOfNotNull(sit?.get(), breathe?.get())) {
            (field(s, "handler") as Handler).removeCallbacksAndMessages(null)
            if (s is MeditationService) { (field(s, "ambient") as AmbientPlayer).stopNow(); (field(s, "breathSound") as BreathSoundPlayer).stopNow() } else (field(s, "sound") as BreathSoundPlayer).stopNow()
            (field(s, "wakeLock") as? android.os.PowerManager.WakeLock)?.let { if (it.isHeld) it.release() }
        }
        sit = null; breathe = null
        BreathService::class.java.getDeclaredField("pacing").apply { isAccessible = true }.setLong(null, 0L)
        app.getSystemService(NotificationManager::class.java).cancelAll()
        scenario?.close(); scenario = null
        while (shadowOf(app).nextStartedService != null) { /* died with the process */ }
        while (shadowOf(app).nextStoppedService != null) { /* same */ }
        SessionRepository.reset(); SessionRepository.startCounting(false); SessionRepository.pendingBefore = 0
        SessionLog.resetForTests(); VolumeKeys.handler = null; VolumeKeys.onHoldDown = null
    }

    private fun label(n: SemanticsNode) = (n.config.getOrNull(SemanticsProperties.Text)?.joinToString("|") { it.text }
        ?: n.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString("|") ?: "?").take(40)

    private fun invariants(step: Int) {
        val state = SessionRepository.state.value
        fun must(ok: Boolean, what: () -> String) { if (!ok) throw AssertionError("step $step: ${what()}\nstate=$state\ntrail:\n  " + trail.joinToString("\n  ")) }
        val clickable = compose.onAllNodes(hasClickAction() and isEnabled()).fetchSemanticsNodes().size
        must(clickable > 0) { "dead end: nothing on screen can be tapped" }
        val records = SessionLog.get(app).records.value
        must(records.all { it.actualSec in MIN_LOGGED_SEC..it.plannedSec }) { "impossible sit logged: ${records.filter { it.actualSec !in MIN_LOGGED_SEC..it.plannedSec }}" }
        must(records.sumOf { it.actualSec.toLong() } * 1000 <= simulated + 2000) { "logged ${records.sumOf { it.actualSec }} s of sitting in ${simulated / 1000} s of time" }
        must(records.size <= begins) { "${records.size} sits logged from $begins begun" }
        val f = logFiles[0]
        val whole = !SessionLog.get(app).unsaved.value && !Files.isSymbolicLink(f.toPath())
        val onDisk = if (whole && f.exists()) f.readLines().mapNotNull(SessionRecord::decode).filter { (it.startedAtMs / 60_000) !in SessionLog.get(app).deleted } else emptyList()
        must(!whole || onDisk.sortedBy { it.startedAtMs } == records.sortedBy { it.startedAtMs }) { "file and memory differ: disk $onDisk memory $records" }
        val nm = app.getSystemService(NotificationManager::class.java)
        val shown = nm.activeNotifications.map { it.id }
        val lock = ShadowPowerManager.getLatestWakeLock()
        if (state is SessionState.Running) {
            must(sit != null) { "screen says a sit is running but no service is timing it" }
            must(1 in shown) { "a sit is running without its notification" }
            if (!state.clock.isPaused) must(lock?.isHeld == true) { "a sit is running without keeping the phone awake for its bells" }
        } else {
            must(1 !in shown) { "the sit's notification outlived the sit" }
            must(SitCheckpoint(app).read() == null) { "a finished sit is still marked in progress" }
            must(nm.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL) { "Do Not Disturb left on (${nm.currentInterruptionFilter}) with no sit" }
        }
        if (breathe == null && state !is SessionState.Running && sit == null) must(lock?.isHeld != true) { "phone kept awake with nothing running" }
    }

    private fun run(seed: Int, steps: Int) {
        val r = Random(seed)
        val zones = listOf("Asia/Kolkata", "Asia/Karachi", "Europe/London", "America/Los_Angeles", "Pacific/Kiritimati")
        Prefs(app).welcomeDone = r.nextInt(4) != 0
        Prefs(app).readingSeenOn = if (r.nextBoolean()) LocalDate.now().toString() else null
        launch()
        for (step in 1..steps) {
            var what: String
            when (val dice = r.nextInt(102)) {
                in 0..57 -> {
                    val m = hasClickAction() and isEnabled()
                    val nodes = compose.onAllNodes(m); val list = nodes.fetchSemanticsNodes()
                    if (list.isEmpty()) { what = "nothing to tap" } else {
                        // Lean towards starting a sit now and then, or the monkey lives in settings.
                        val begin = list.indexOfFirst { label(it).startsWith("Begin") }
                        val i = if (begin >= 0 && r.nextInt(3) == 0) begin else r.nextInt(list.size)
                        what = "tap '${label(list[i])}'"
                        nodes[i].performSemanticsAction(SemanticsActions.OnClick)
                    }
                }
                in 58..69 -> { val ms = when (r.nextInt(4)) { 0 -> r.nextLong(100, 3_000); 1 -> r.nextLong(3_000, 70_000); 2 -> r.nextLong(60_000, 600_000); else -> r.nextLong(600_000, 3_700_000) }; what = "wait ${ms / 1000}s"; if (ms < 8_000) idle(ms) else { what += " with the screen off"; scenario!!.moveToState(Lifecycle.State.CREATED); pump(); var left = ms; while (left > 0) { val n = minOf(left, 240_000L); dark(n); pump(); left -= n }; scenario!!.moveToState(Lifecycle.State.RESUMED) } }
                in 70..74 -> { what = "back"; var gone = false; scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed(); gone = it.isFinishing }; if (gone) { what = "back, out of the app; reopened"; scenario!!.close(); launch() } }
                in 75..77 -> { what = "turn the phone"; scenario!!.recreate() }
                in 78..80 -> { what = "leave the app and come back"; scenario!!.moveToState(Lifecycle.State.CREATED); pump(); dark(r.nextLong(0, 120_000)); pump(); scenario!!.moveToState(Lifecycle.State.RESUMED) }
                in 81..83 -> { what = "ANDROID KILLS THE APP; reopened"; killProcess(); freeStorage(); launch() }
                in 84..88 -> {
                    val actions = app.getSystemService(NotificationManager::class.java).activeNotifications.flatMap { it.notification.actions?.toList().orEmpty() }
                    if (actions.isEmpty()) what = "no notification button" else { val a = actions.random(r); what = "notification button '${a.title}'"; a.actionIntent.send(); while (shadowOf(app).peekNextStartedActivity() != null) shadowOf(app).nextStartedActivity }
                }
                in 89..92 -> {
                    val text = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.SetText)); val n = text.fetchSemanticsNodes().size
                    if (n == 0) what = "nowhere to type" else { val s = listOf("", "calm", "a,b\"c\"\nd", "नमस्ते 🙏🏽 शांति", "😀".repeat(300), " ".repeat(20), "=1+1;x=y").random(r); what = "type ${s.length} characters"; text[r.nextInt(n)].performTextReplacement(s) }
                }
                in 93..95 -> { val k = if (r.nextBoolean()) KeyEvent.KEYCODE_VOLUME_DOWN else KeyEvent.KEYCODE_VOLUME_UP; val times = r.nextInt(1, 40); what = "volume key x$times"; scenario!!.onActivity { a -> repeat(times) { n -> a.onKeyDown(k, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, k, if (times > 20) n else 0)) } } }
                96 -> { what = "widget/shortcut: start my usual sit"; scenario!!.onActivity { a -> InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(a, Intent(app, MainActivity::class.java).setAction(MainActivity.ACTION_QUICK_SIT)) }; scenario!!.moveToState(Lifecycle.State.STARTED); scenario!!.moveToState(Lifecycle.State.RESUMED) }
                97 -> { what = "earphones out"; app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)) }
                98 -> { val z = zones.random(r); what = "fly to $z"; TimeZone.setDefault(TimeZone.getTimeZone(z)) }
                99 -> { val c = listOf(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_GAIN, AudioManager.AUDIOFOCUS_LOSS).random(r); what = "audio focus $c"; shadowOf(app.getSystemService(AudioManager::class.java)).lastAudioFocusRequest?.listener?.onAudioFocusChange(c) }
                else -> if (!File("/dev/full").exists()) what = "nothing" else if (fullWith == null) { what = "the storage fills up"; fillStorage() } else { what = "room again"; freeStorage() }
            }
            trail += "$step $what"; if (trail.size > 14) trail.removeFirst()
            try {
                settle(); pump(); settle(); idle(300); pump(); settle()
            } catch (t: Throwable) { throw AssertionError("step $step crashed: $t\ntrail:\n  " + trail.joinToString("\n  "), t) }
            invariants(step)
        }
        // With room again, opening the app saves whatever was waiting.
        freeStorage(); scenario!!.moveToState(Lifecycle.State.CREATED); scenario!!.moveToState(Lifecycle.State.RESUMED); settle()
        if (SessionLog.get(app).unsaved.value) throw AssertionError("still not saved, with room\ntrail:\n  " + trail.joinToString("\n  "))
        invariants(steps + 1)
        println("seed $seed: $steps steps, $begins sits begun, ${SessionLog.get(app).records.value.size} logged, ${simulated / 3_600_000} h of pretend time")
    }

    private val base = (System.getenv("MONKEY_SEED") ?: "1").toInt()
    private val steps = (System.getenv("MONKEY_STEPS") ?: "150").toInt()
    @Test fun `a monkey can't break it`() = run(base * 10 + 0, steps)
    @Test fun `a second monkey can't either`() = run(base * 10 + 1, steps)
    @Test fun `nor a third`() = run(base * 10 + 2, steps)
    @Test fun `nor a fourth`() = run(base * 10 + 3, steps)
}
