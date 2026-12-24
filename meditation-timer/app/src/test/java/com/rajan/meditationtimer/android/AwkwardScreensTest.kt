package com.rajan.meditationtimer

import android.Manifest
import android.app.Application
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/**
 * Looks at every main screen the way a careful tester would, in conditions screenshots never cover:
 * tiny phones, landscape, 200% text, right-to-left Urdu, Hindi, tablets. Nothing may be cut off,
 * broken mid-word, drawn over other words, too small to hit, out of reach, or a mystery to a
 * screen reader.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AwkwardScreensTest(private val name: String, private val qualifiers: String, private val font: Float) {
    companion object {
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun params(): List<Array<Any>> = listOf(
            arrayOf("small phone", "w320dp-h568dp-xhdpi", 1f),
            arrayOf("small phone, 200% text", "w320dp-h568dp-xhdpi", 2f),
            arrayOf("usual phone, 130% text", "w360dp-h740dp-xhdpi", 1.3f),
            arrayOf("landscape", "w740dp-h360dp-land-xhdpi", 1f),
            arrayOf("Urdu, right to left", "ur-rPK-ldrtl-w360dp-h740dp-xhdpi", 1f),
            arrayOf("Hindi", "hi-rIN-w360dp-h740dp-xhdpi", 1f),
            arrayOf("tablet", "w800dp-h1280dp-xhdpi", 1f),
        )
    }

    @get:Rule(order = 0) val hang = HangDump()
    @get:Rule(order = 1) val compose = createEmptyComposeRule()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val found = LinkedHashSet<String>()

    private fun words(n: SemanticsNode) = n.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text } ?: ""

    private fun look(screen: String) {
        compose.waitForIdle()
        val root = compose.onAllNodes(SemanticsMatcher("any") { it.isRoot }, useUnmergedTree = true).fetchSemanticsNodes().last()
        val texts = ArrayList<Pair<SemanticsNode, Rect>>()
        fun walk(n: SemanticsNode) {
            n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.let { get ->
                val out = ArrayList<TextLayoutResult>(); get(out)
                val b = n.boundsInRoot
                if (words(n).isNotBlank() && b.width > 1 && b.height > 1) {
                    out.firstOrNull()?.let { l ->
                        val wide = (0 until l.lineCount).maxOf { l.getLineRight(it) - l.getLineLeft(it) }
                        val ell = (0 until l.lineCount).any { l.isLineEllipsized(it) }
                        if (wide > l.size.width + 2 || l.multiParagraph.height > l.size.height + 2 || (ell && l.layoutInput.maxLines == 1)) found += "$screen: cut off: '${words(n).take(50)}'"
                        // A single word broken across lines ("minut/es").
                        val t = l.layoutInput.text.text
                        for (i in 0 until l.lineCount - 1) { val e = l.getLineEnd(i); if (e in 1 until t.length && t[e - 1].isLetter() && t[e].isLetter()) { found += "$screen: word broken in two: '${t.take(40)}'"; break } }
                    }
                    texts += n to b
                }
            }
            n.children.forEach(::walk)
        }
        walk(root)
        for (i in texts.indices) for (j in i + 1 until texts.size) {
            val o = texts[i].second.intersect(texts[j].second)
            if (o.width > 6 && o.height > 6 && texts[i].first.parent?.id != texts[j].first.id && texts[j].first.parent?.id != texts[i].first.id)
                found += "$screen: '${words(texts[i].first).take(30)}' overlaps '${words(texts[j].first).take(30)}'"
        }
        val d = app.resources.displayMetrics.density
        for (n in compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()) {
            val s = n.touchBoundsInRoot
            val whole = n.boundsInRoot.height >= n.size.height - 2 && n.boundsInRoot.width >= n.size.width - 2
            if (n.boundsInRoot.width > 1 && whole && (s.width / d < 43.5 || s.height / d < 43.5)) found += "$screen: hard to hit (${(s.width / d).toInt()}x${(s.height / d).toInt()} dp): '${words(n).ifEmpty { n.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString() ?: "unnamed" }.take(30)}'"
            if (words(n).isEmpty() && n.config.getOrNull(SemanticsProperties.ContentDescription) == null && n.children.none { words(it).isNotEmpty() } && n.config.getOrNull(SemanticsProperties.EditableText) == null)
                found += "$screen: a control TalkBack can't name: ${n.config.map { it.key.name }}"
        }
    }

    private fun tap(t: String, last: Boolean = false) { val n = compose.onAllNodesWithText(t); val x = if (last) n.onLast() else n.onFirst(); runCatching { x.performScrollTo() }; x.performClick(); compose.waitForIdle() }
    private fun step(screen: String, f: () -> Unit) { runCatching { f(); look(screen) }.onFailure { found += "$screen: CRASH/unreachable: ${it.javaClass.simpleName} ${it.message?.lines()?.first()?.take(160)}" } }

    /** Every control must be reachable: on screen now, or after scrolling. */
    @Test fun `every control can be reached`() {
        RuntimeEnvironment.setQualifiers(qualifiers); RuntimeEnvironment.setFontScale(font)
        app.getSharedPreferences("settings", 0).edit().clear().commit(); SessionLog.resetForTests(); File(app.filesDir, "sessions.csv").delete(); SessionRepository.reset()
        Prefs(app).welcomeDone = true; Prefs(app).readingSeenOn = LocalDate.now().toString()
        ActivityScenario.launch(MainActivity::class.java).use {
            for ((tab, wants) in listOf("Sit" to listOf("Begin", "Bells & breaths", "Practice tools", "Guide"), "Breathe" to listOf("Start", "Attention check", "Nadi Shodhana"), "Mala" to listOf("Reset", "of 108", "Tap the circle"), "History" to listOf("Backup"))) {
                tap(tab, true)
                for (w in wants) {
                    val n = compose.onAllNodesWithText(w, substring = true).fetchSemanticsNodes()
                    if (n.isEmpty()) { found += "$tab: '$w' is missing"; continue }
                    runCatching { compose.onAllNodesWithText(w, substring = true).onFirst().performScrollTo() }; compose.waitForIdle()
                    val x = compose.onAllNodesWithText(w, substring = true).fetchSemanticsNodes().first()
                    val r = x.boundsInRoot
                    if (r.height < x.size.height - 2 || r.width < 2 || r.height < 8) found += "$tab: '$w' can't be reached or is cut (visible ${r.width.toInt()}x${r.height.toInt()} of ${x.size.width}x${x.size.height} px)"
                }
            }
        }
        RuntimeEnvironment.setFontScale(1f)
        assertTrue("on $name:\n" + found.joinToString("\n"), found.isEmpty())
    }

    @Test fun `every screen reads well`() {
        RuntimeEnvironment.setQualifiers(qualifiers); RuntimeEnvironment.setFontScale(font)
        for (p in listOf("settings", "sit_in_progress")) app.getSharedPreferences(p, 0).edit().clear().commit()
        SessionLog.resetForTests(); File(app.filesDir, "sessions.csv").delete(); SessionRepository.reset()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val z = ZoneId.systemDefault(); val today = LocalDate.now(z)
        SessionLog.get(app).merge((0L..75L).filter { it % 6 != 5L }.map { SessionRecord(today.minusDays(it).atTime(6, 50).atZone(z).toInstant().toEpochMilli(), 1200, 1200, 1 + (it % 5).toInt(), if (it % 7 == 0L) "Noticed planning thoughts; came back each time." else "", 2, 4, 6) })
        Prefs(app).welcomeDone = true; Prefs(app).readingSeenOn = null
        ActivityScenario.launch(MainActivity::class.java).use {
            step("reading") {}
            step("sit") { tap("Skip") }
            for (row in listOf("Bells & breaths", "Sound & stillness", "Practice tools")) { step("sheet $row") { tap(row) }; runCatching { tap("Done", true) } }
            step("check-in") { tap("Begin  ·  ${Prefs(app).timerConfig.durationSec / 60} min") }
            runCatching { tap("Not now") }
            step("breathe") { tap("Breathe", true) }
            step("mala") { tap("Mala", true) }
            step("history overview") { tap("History", true) }
            step("history trends") { tap("Trends") }
            step("history sessions") { tap("Sessions") }
            step("backup") { tap("Backup") }
            for ((n, s) in listOf<Pair<String, SessionState>>(
                "sit running, 3 hours" to SessionState.Running(SessionClock(android.os.SystemClock.elapsedRealtime() - 1000), SessionConfig(180 * 60, 5, 10, true)),
                "sit paused" to SessionState.Running(SessionClock(android.os.SystemClock.elapsedRealtime() - 60_000).pause(android.os.SystemClock.elapsedRealtime()), SessionConfig(1200, 5, 10, true)),
                "sit ending" to SessionState.Running(SessionClock(android.os.SystemClock.elapsedRealtime() - 60_000).pause(android.os.SystemClock.elapsedRealtime()), SessionConfig(1200, 5, 10, true), android.os.SystemClock.elapsedRealtime() + 4000),
            )) step(n) { SessionRepository.update(s as SessionState.Running) }
            step("finished") { SessionRepository.finished(SessionConfig(10_800, 5, 10, true), 1L, 10_740, 2, 7) }
        }
        SessionRepository.reset()
        RuntimeEnvironment.setFontScale(1f)
        assertTrue("on $name:\n" + found.joinToString("\n"), found.isEmpty())
    }
}
