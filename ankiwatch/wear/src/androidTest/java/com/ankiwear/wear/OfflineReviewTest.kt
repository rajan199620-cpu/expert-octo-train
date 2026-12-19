package com.ankiwear.wear

import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ankiwatch.core.DeckPath
import com.ankiwatch.core.DeckSteps
import com.ankiwatch.core.OfflinePack
import com.ankiwatch.core.OfflineQueue
import com.ankiwatch.core.PackCard
import com.ankiwatch.core.Wire
import com.ankiwear.wear.model.CardData
import com.ankiwear.wear.offline.Download
import com.ankiwear.wear.offline.OfflineStore
import com.ankiwear.wear.review.Press
import com.ankiwear.wear.review.SideButtons
import com.ankiwear.wear.screens.OfflineReviewScreen
import com.ankiwear.wear.screens.OfflineScreen
import com.ankiwear.wear.screens.OfflineTags
import com.ankiwear.wear.screens.ReviewTags
import com.ankiwear.wear.theme.AnkiWearTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

/**
 * Reviewing a downloaded deck on the Wear OS emulator with no phone at all: the order cards
 * come in, learning cards coming back after their delay (on a fake clock), waiting, the side
 * button, Bury, picking up after a restart, and a long random session.
 */
@RunWith(AndroidJUnit4::class)
class OfflineReviewTest {

    @get:Rule
    val rule = createComposeRule()

    /** (note, ord, ease) of every answer the screen hands on, in order. */
    private val answers = mutableListOf<Triple<Long, Int, Int>>()
    private var exits = 0

    /** Fake wall clock (epoch millis), read by the screen. */
    @Volatile
    private var clock = 1_700_000_000_000L
    private lateinit var queueState: MutableState<OfflineQueue>

    private fun CardData.toPackCard() = PackCard(
        noteId, cardOrd, buttonCount, nextReviewTimes, question, answer,
        cloze?.content.orEmpty(), cloze?.clozeNumber ?: 0, cloze?.extras.orEmpty(), cloze?.modelName.orEmpty()
    )

    /** The demo law note's three cards (c3, c5, c1); labels: Again <1m, Hard 6m, Good 1d, Easy 4d. */
    private val lawCards = DemoContent.cards(1L).map { it.toPackCard() }
    private fun lawPack() = OfflinePack(1, 1, "law::example act", 0, lawCards)

    /** The deck under review, as its header names it. */
    private var shownDeck = ""

    /** The review's header: how many are left, then which deck ("3 left · law › example act"). */
    private fun left(n: Int) = "$n left · ${DeckPath.short(shownDeck)}"

    private fun show(pack: OfflinePack, state: OfflineQueue.State = OfflineQueue.State()) {
        shownDeck = pack.deckName
        rule.setContent {
            val q = remember { mutableStateOf(OfflineQueue(pack, state)) }
            queueState = q
            AnkiWearTheme {
                OfflineReviewScreen(
                    queue = q.value,
                    clock = { clock },
                    tickMs = 50,
                    onAnswered = { card, ease, _ -> answers += Triple(card.noteId, card.cardOrd, ease) },
                    onExit = { exits++ }
                )
            }
        }
        rule.waitForIdle()
    }

    private fun header() = rule.onNodeWithTag(ReviewTags.HEADER)

    private fun reveal() {
        rule.onNodeWithTag(ReviewTags.SHOW_ANSWER).performClick()
        rule.waitForIdle()
    }

    /** Again and Good are buttons; Hard and Easy are holds on them, as on the watch. */
    private fun grade(ease: Int) {
        when (ease) {
            2 -> rule.onNodeWithTag(ReviewTags.ease(1)).performTouchInput { longClick() }
            4 -> rule.onNodeWithTag(ReviewTags.ease(3)).performTouchInput { longClick() }
            else -> rule.onNodeWithTag(ReviewTags.ease(ease)).performClick()
        }
        rule.waitForIdle()
    }

    private fun key(card: PackCard) = Triple(card.noteId, card.cardOrd, 0)

    @Test
    fun aDeckIsReviewedWithoutThePhone() {
        show(lawPack())
        val (c3, c5, c1) = lawCards
        header().assertTextEquals(left(3))
        // The count is never the part cut off.
        rule.assertOnScreen("3 left")
        reveal()
        rule.onNodeWithText("1d").assertExists() // AnkiDroid's label on Good
        grade(3) // Good: a day, done for now
        header().assertTextEquals(left(2))
        reveal()
        grade(1) // Again: back in under a minute
        header().assertTextEquals(left(2)) // c1 fresh, c5 learning
        reveal()
        grade(3)
        // Only c5 is left, due within the learn-ahead limit: it comes back straight away,
        // with the times its single 1-minute step gives (no graduating time: this pack
        // has no deck settings to say it).
        header().assertTextEquals(left(1))
        reveal()
        rule.onNodeWithText("<1m").assertExists()
        rule.scrollContentTo(hasText("hold: Hard 2m · Easy"))
        rule.assertOnScreen("hold: Hard 2m · Easy")
        grade(3)
        rule.onNodeWithTag(OfflineTags.DONE).assertExists()
        // Done with which deck.
        rule.onNodeWithTag(OfflineTags.DECK, useUnmergedTree = true).assertTextEquals("law › example act")
        rule.screenshot("offline-done")
        assertEquals(
            listOf(Triple(c3.noteId, c3.cardOrd, 3), Triple(c5.noteId, c5.cardOrd, 1), Triple(c1.noteId, c1.cardOrd, 3), Triple(c5.noteId, c5.cardOrd, 3)),
            answers
        )
    }

    /** A new card on AnkiDroid's default steps (1m 10m, graduating 1d, easy 4d) shows its times each time it comes back. */
    @Test
    fun aCardComingBackShowsItsTimes() {
        val steps = DeckSteps(listOf(60_000L, 600_000L), 1, 4, listOf(600_000L), 1, 0.0)
        val card = lawCards[0].copy(nextReviewTimes = listOf("1m", "6m", "10m", "4d"), steps = steps)
        show(OfflinePack(4, 1, "law", 0, listOf(card)))
        reveal()
        rule.onNodeWithText("10m").assertExists()
        grade(1) // Again: back in a minute, shown now (learn-ahead)
        header().assertTextEquals(left(1))
        reveal()
        rule.onNodeWithText("1m").assertExists()
        rule.onNodeWithText("10m").assertExists()
        rule.scrollContentTo(hasText("hold: Hard 6m · Easy 4d"))
        rule.assertOnScreen("hold: Hard 6m · Easy 4d")
        rule.screenshot("offline-repeat-labels")
        grade(3) // Good: the second step, 10 minutes
        reveal()
        rule.onNodeWithText("1d").assertExists() // Good now graduates
        rule.scrollContentTo(hasText("hold: Hard 10m · Easy 4d"))
        rule.assertOnScreen("hold: Hard 10m · Easy 4d")
        grade(3) // Good: graduated
        rule.onNodeWithTag(OfflineTags.DONE).assertExists()
        assertEquals(listOf(1, 3, 3), answers.map { it.third })
    }

    @Test
    fun learningCardsWaitAndCanBeShownEarly() {
        val learning = lawCards[0].copy(nextReviewTimes = listOf("1m", "30m", "1h", "4d"))
        show(OfflinePack(2, 1, "law", 0, listOf(learning)))
        reveal()
        grade(3) // Good: an hour
        rule.onNodeWithTag(OfflineTags.WAIT).assertExists()
        rule.onNodeWithTag(OfflineTags.DECK, useUnmergedTree = true).assertTextEquals("law")
        rule.onNodeWithText("Next card in 1 h").assertExists()
        rule.screenshot("offline-wait")
        rule.onNodeWithTag(OfflineTags.SHOW_NOW).performClick()
        rule.waitForIdle()
        header().assertTextEquals(left(1))
        reveal()
        grade(3) // Good from the second step: graduated
        rule.onNodeWithTag(OfflineTags.DONE).assertExists()

        // Waiting ends on its own once the card is within the learn-ahead limit.
        rule.runOnIdle { queueState.value = OfflineQueue(OfflinePack(3, 1, "law", 0, listOf(learning))) }
        rule.waitForIdle()
        reveal()
        grade(3)
        rule.onNodeWithTag(OfflineTags.WAIT).assertExists()
        clock += 39 * 60_000L
        SystemClock.sleep(300)
        rule.onNodeWithTag(OfflineTags.WAIT).assertExists() // 60 min away, 39 gone: still 21
        clock += 2 * 60_000L
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(ReviewTags.HEADER).fetchSemanticsNodes().isNotEmpty() }
        header().assertTextEquals(left(1))
    }

    @Test
    fun theSideButtonWorksOffline() {
        show(lawPack())
        rule.runOnIdle { SideButtons.handler!!.invoke(Press.SHORT) } // reveal
        rule.waitForIdle()
        rule.runOnIdle { SideButtons.handler!!.invoke(Press.SHORT) } // Good
        rule.waitForIdle()
        rule.runOnIdle { SideButtons.handler!!.invoke(Press.SHORT) }
        rule.waitForIdle()
        rule.runOnIdle { SideButtons.handler!!.invoke(Press.LONG) } // Again
        rule.waitForIdle()
        assertEquals(listOf(3, 1), answers.map { it.third })
        assertEquals(listOf(lawCards[0].cardOrd, lawCards[1].cardOrd), answers.map { it.second })
    }

    @Test
    fun buryWorksOffline() {
        show(lawPack())
        rule.scrollContentTo(hasTestTag(ReviewTags.BURY))
        rule.onNodeWithTag(ReviewTags.BURY).performClick()
        rule.waitForIdle()
        assertEquals(listOf(Triple(lawCards[0].noteId, lawCards[0].cardOrd, Wire.EASE_BURY)), answers)
        header().assertTextEquals(left(2))
    }

    @Test
    fun aDoubleTapBuriesOffline() {
        show(lawPack())
        rule.onRoot().performTouchInput { doubleClick(center) }
        rule.waitForIdle()
        assertEquals(listOf(Triple(lawCards[0].noteId, lawCards[0].cardOrd, Wire.EASE_BURY)), answers)
        header().assertTextEquals(left(2))
    }

    @Test
    fun aRestartPicksUpWhereTheReviewStopped() {
        val pack = lawPack()
        show(pack)
        reveal(); grade(3)
        reveal(); grade(1)
        val stored = OfflineQueue.encodeState(pack.id, queueState.value.state)
        // The app restarts: a new queue from what was stored.
        rule.runOnIdle { queueState.value = OfflineQueue(pack, OfflineQueue.decodeState(pack.id, stored)!!) }
        rule.waitForIdle()
        header().assertTextEquals(left(2))
        reveal(); grade(3)
        reveal(); grade(3) // c5, back from learning
        rule.onNodeWithTag(OfflineTags.DONE).assertExists()
        assertEquals(4, answers.size)
    }

    /**
     * 100 random cloze cards with AnkiDroid-style labels, answered at random (buttons, holds,
     * the side button, Bury) while the clock jumps ahead; waiting screens are skipped with
     * "Show it now" or by waiting. Every card must get answered and the session must end.
     */
    @Test
    fun stressALongRandomOfflineSession() {
        val rnd = Random(77)
        val labels = listOf(listOf("1m", "6m", "10m", "4d"), listOf("10m", "2d", "5d", "9d"), listOf("1m", "10m", "1d", "4d"), listOf("<1m", "<10m", "1h", "2h"))
        val cards = (0 until 100).map { i ->
            val note = 10_000L + i / 3
            val ord = i % 3
            val content = "Note $note: " + (1..3).joinToString(" ") { c -> "part {{c$c::secret$note-$c}}" }
            PackCard(note, ord, 4, labels[rnd.nextInt(labels.size)], "", "", content, ord + 1, listOf("Note" to "n$note"), "Cloze")
        }
        val pack = OfflinePack(9, 1, "stress", 0, cards)
        show(pack)
        var slowest = 0L
        var steps = 0
        while (true) {
            assertTrue("session didn't end after $steps steps", steps++ < 1_500)
            when {
                rule.onAllNodesWithTag(OfflineTags.DONE).fetchSemanticsNodes().isNotEmpty() -> break
                rule.onAllNodesWithTag(OfflineTags.WAIT).fetchSemanticsNodes().isNotEmpty() -> {
                    if (rnd.nextBoolean()) {
                        rule.onNodeWithTag(OfflineTags.SHOW_NOW).performClick()
                    } else {
                        clock += 3 * 3_600_000L // past the longest learning step (2 h)
                        rule.waitUntil(5_000) { rule.onAllNodesWithTag(OfflineTags.WAIT).fetchSemanticsNodes().isEmpty() }
                    }
                    rule.waitForIdle()
                }
                else -> {
                    val before = answers.size
                    val start = SystemClock.uptimeMillis()
                    when (rnd.nextInt(10)) {
                        0 -> {
                            rule.scrollContentTo(hasTestTag(ReviewTags.BURY))
                            rule.onNodeWithTag(ReviewTags.BURY).performClick()
                        }
                        1 -> {
                            rule.runOnIdle { SideButtons.handler!!.invoke(Press.SHORT) }
                            rule.waitForIdle()
                            rule.runOnIdle { SideButtons.handler!!.invoke(if (rnd.nextBoolean()) Press.SHORT else Press.LONG) }
                        }
                        2 -> {
                            reveal()
                            rule.onNodeWithTag(ReviewTags.ease(if (rnd.nextBoolean()) 1 else 3)).performTouchInput { longClick() }
                        }
                        else -> {
                            reveal()
                            // Mostly Good, so learning cards graduate and the session ends.
                            rule.onNodeWithTag(ReviewTags.ease(if (rnd.nextInt(4) == 0) 1 else 3)).performClick()
                        }
                    }
                    rule.waitForIdle()
                    slowest = maxOf(slowest, SystemClock.uptimeMillis() - start)
                    assertEquals("step $steps: one answer per card shown", before + 1, answers.size)
                    if (rnd.nextInt(5) == 0) clock += rnd.nextLong(0, 15 * 60_000L)
                }
            }
        }
        val answered = answers.map { Triple(it.first, it.second, 0) }.toSet()
        assertEquals("every card answered", cards.map { key(it) }.toSet(), answered)
        assertTrue(answers.all { Wire.isAnswerEase(it.third) })
        Log.i("AnkiWatchTest", "offline stress: ${cards.size} cards, ${answers.size} answers, slowest step ${slowest}ms")
        assertTrue("slowest step took ${slowest}ms", slowest < 5_000)
    }

    /**
     * The header names the deck after the count; however long the name, on every round screen
     * size and at a large font, the count stays whole inside the circle and the name is cut.
     */
    @Test
    fun theCountStaysOnScreenWhateverTheDeckName() {
        val pack = OfflinePack(5, 1, "UPSC::GS1::Indian Geography and the Physical Features of the World::00 Covered", 0, lawCards)
        shownDeck = pack.deckName
        val size = mutableStateOf<Int?>(null)
        val font = mutableStateOf(1f)
        rule.setContent {
            WatchSize(size.value, font.value) {
                AnkiWearTheme {
                    OfflineReviewScreen(
                        queue = remember { OfflineQueue(pack) },
                        clock = { clock },
                        tickMs = 50,
                        onAnswered = { _, _, _ -> },
                        onExit = {}
                    )
                }
            }
        }
        for (dp in listOf(null, 192, 204, 227)) for (scale in listOf(1f, 1.3f)) {
            rule.runOnIdle { size.value = dp; font.value = scale }
            rule.waitForIdle()
            header().assertTextEquals(left(3))
            rule.assertOnScreen("3 left")
        }
    }

    // ── Undo ─────────────────────────────────────────────────────────────────────────────

    /**
     * The screen with a stand-in for the watch's held answer: each answer is held until the
     * next one, and Undo takes the held one back. [committed] is what reached the phone.
     */
    private class Holder {
        val committed = mutableListOf<Triple<Long, Int, Int>>()
        val held = mutableStateOf<Triple<Long, Int, Int>?>(null)
        var undone = 0
    }

    private fun showWithUndo(pack: OfflinePack, holder: Holder) {
        shownDeck = pack.deckName
        rule.setContent {
            val q = remember { mutableStateOf(OfflineQueue(pack)) }
            queueState = q
            AnkiWearTheme {
                OfflineReviewScreen(
                    queue = q.value,
                    clock = { clock },
                    tickMs = 50,
                    canUndo = holder.held.value != null,
                    onUndo = {
                        val back = holder.held.value != null
                        holder.held.value = null
                        back
                    },
                    onUndone = { holder.undone++ },
                    onAnswered = { card, ease, _ ->
                        holder.held.value?.let { holder.committed += it }
                        holder.held.value = Triple(card.noteId, card.cardOrd, ease)
                    },
                    onExit = { exits++ }
                )
            }
        }
        rule.waitForIdle()
    }

    private fun undoButton() = rule.onAllNodesWithTag(ReviewTags.UNDO).fetchSemanticsNodes()

    private fun tapUndo() {
        if (rule.onAllNodesWithTag(OfflineTags.DONE).fetchSemanticsNodes().isEmpty()) {
            rule.scrollContentTo(hasTestTag(ReviewTags.UNDO))
        }
        rule.onNodeWithTag(ReviewTags.UNDO).performClick()
        rule.waitForIdle()
    }

    @Test
    fun undoBringsTheSameCardBackAndForgetsTheGrade() {
        val holder = Holder()
        showWithUndo(lawPack(), holder)
        val (c3, _, _) = lawCards
        assertTrue(undoButton().isEmpty()) // nothing to undo yet
        header().assertTextEquals(left(3))
        reveal(); grade(3)
        header().assertTextEquals(left(2))
        tapUndo()
        // Back on the same card, question side, with the count as before.
        header().assertTextEquals(left(3))
        rule.onNodeWithTag(ReviewTags.SHOW_ANSWER).assertExists()
        assertEquals(0, queueState.value.state.answers)
        assertEquals(1, holder.undone)
        assertTrue(holder.committed.isEmpty())
        assertTrue(undoButton().isEmpty()) // one step only
        // Answer it differently this time: Again, then finish the deck.
        reveal(); grade(1)
        assertEquals(Triple(c3.noteId, c3.cardOrd, 1), holder.held.value)
        reveal(); grade(3)
        reveal(); grade(3)
        clock += 3_600_000L
        rule.waitUntil(5_000) { rule.onAllNodesWithTag(OfflineTags.WAIT).fetchSemanticsNodes().isEmpty() }
        rule.waitForIdle()
        reveal(); grade(3) // c3 back from Again
        rule.onNodeWithTag(OfflineTags.DONE).assertExists()
        // Undo works from the Done screen too, and brings the last card back.
        tapUndo()
        rule.onNodeWithTag(ReviewTags.SHOW_ANSWER).assertExists()
        header().assertTextEquals(left(1))
        reveal(); grade(4)
        rule.onNodeWithTag(OfflineTags.DONE).assertExists()
    }

    @Test
    fun undoBringsBackTheGradedCardEvenWhenAnotherHasComeDue() {
        val holder = Holder()
        showWithUndo(lawPack(), holder)
        val (c3, c5, _) = lawCards
        reveal(); grade(1) // c3, Again: back in under a minute
        reveal(); grade(3) // c5
        assertEquals(Triple(c5.noteId, c5.cardOrd, 3), holder.held.value)
        clock += 5 * 60_000L // c3 is due again by now
        tapUndo()
        // Still c5 that comes back, not c3, which was due first.
        reveal(); grade(4)
        assertEquals(Triple(c5.noteId, c5.cardOrd, 4), holder.held.value)
        reveal(); grade(3)
        assertEquals(Triple(c3.noteId, c3.cardOrd, 3), holder.held.value)
    }

    @Test
    fun undoIsGoneOnceTheGradeHasGoneOut() {
        val holder = Holder()
        showWithUndo(lawPack(), holder)
        reveal(); grade(3)
        // The hold ran out (or the review was left): the watch no longer offers Undo.
        rule.runOnIdle { holder.held.value?.let { holder.committed += it }; holder.held.value = null }
        rule.waitForIdle()
        assertTrue(undoButton().isEmpty())
        header().assertTextEquals(left(2))
    }

    /**
     * A long random offline session with Undo mixed in, on the question side, the answer side
     * and the Done screen. Every undo must bring back the card just graded with the review as
     * it was, and at the end exactly the grades not undone reach the phone, every card graded.
     */
    @Test
    fun stressRandomSessionWithUndo() {
        val rnd = Random(4242)
        val cards = (0 until 60).map { i ->
            val note = 20_000L + i / 2
            val ord = i % 2
            PackCard(note, ord, 4, listOf("1m", "6m", "10m", "4d"), "", "", "Note $note: {{c1::a$note}} {{c2::b$note}}", ord + 1, emptyList(), "Cloze")
        }
        val pack = OfflinePack(11, 1, "undo stress", 0, cards)
        val holder = Holder()
        showWithUndo(pack, holder)
        var steps = 0
        var undos = 0
        while (true) {
            assertTrue("session didn't end after $steps steps", steps++ < 1_500)
            val done = rule.onAllNodesWithTag(OfflineTags.DONE).fetchSemanticsNodes().isNotEmpty()
            val canUndo = holder.held.value != null
            val waiting = rule.onAllNodesWithTag(OfflineTags.WAIT).fetchSemanticsNodes().isNotEmpty()
            if (canUndo && !waiting && rnd.nextInt(if (done) 2 else 6) == 0) {
                val last = holder.held.value!!
                val answersBefore = queueState.value.state.answers
                if (!done && rnd.nextBoolean()) reveal() // undo from the answer side too
                tapUndo()
                undos++
                assertEquals("step $steps", answersBefore - 1, queueState.value.state.answers)
                // The undone card is the one on screen again.
                rule.onNodeWithTag(ReviewTags.SHOW_ANSWER).assertExists()
                assertTrue("step $steps", rule.allText().contains("Note ${last.first}:"))
                continue
            }
            when {
                done -> break
                waiting -> {
                    rule.onNodeWithTag(OfflineTags.SHOW_NOW).performClick()
                    rule.waitForIdle()
                }
                else -> {
                    reveal()
                    grade(if (rnd.nextInt(5) == 0) 1 else listOf(3, 4)[rnd.nextInt(2)])
                    if (rnd.nextInt(4) == 0) clock += rnd.nextLong(0, 20 * 60_000L)
                }
            }
        }
        holder.held.value?.let { holder.committed += it }
        val graded = holder.committed.map { it.first to it.second }.toSet()
        assertEquals("every card graded", cards.map { it.noteId to it.cardOrd }.toSet(), graded)
        assertEquals("the phone gets the grades not undone", queueState.value.state.answers, holder.committed.size)
        assertEquals(undos, holder.undone)
        assertTrue("undo was exercised", undos >= 10)
        Log.i("AnkiWatchTest", "offline undo stress: ${cards.size} cards, ${holder.committed.size} grades, $undos undos")
    }

    // ── The Offline screen ───────────────────────────────────────────────────────────────

    private class ScreenState(
        packs: List<OfflineStore.Summary>,
        pending: Int,
        download: Download,
        phone: Boolean
    ) {
        val packs = mutableStateOf(packs)
        val pending = mutableStateOf(pending)
        val download = mutableStateOf(download)
        val phone = mutableStateOf(phone)
    }

    /** Scrolls the Offline screen's list until the node tagged [tag] is laid out. */
    private fun scrollOfflineTo(tag: String) {
        rule.onNode(hasScrollToIndexAction() and hasAnyAncestor(hasTestTag(OfflineTags.LIST)), useUnmergedTree = true)
            .performScrollToNode(hasTestTag(tag))
        rule.waitForIdle()
    }

    /**
     * Refresh downloads a deck again (or all of them, in list order) once the grades given are
     * in AnkiDroid; a deck being refreshed can't be opened meanwhile, as grades given there
     * would miss the fresh download.
     */
    @Test
    fun refreshDownloadsDecksAgainAndLocksThemMeanwhile() {
        val now = 1_700_000_000_000L
        val geo = OfflineStore.Summary(1, "UPSC::GS1::Geography::00 Covered", 11, now - 86_400_000, 30, 12, 18)
        val polity = OfflineStore.Summary(2, "UPSC::GS2::Polity::00 Covered", 12, now, 20, 20, 0)
        val law = OfflineStore.Summary(3, "Law::BNS", 13, now - 3_600_000, 9, 9, 0)
        // Newest first, as the store lists them; shown in deck order.
        val state = ScreenState(listOf(polity, law, geo), pending = 0, download = Download.Idle, phone = true)
        val busy = mutableStateOf(emptySet<Long>())
        val font = mutableStateOf(1f)
        val refreshed = mutableListOf<List<Long>>()
        val reviewed = mutableListOf<Long>()
        rule.setContent {
            WatchSize(null, font.value) {
                AnkiWearTheme {
                    OfflineScreen(
                        packs = state.packs.value, pendingGrades = state.pending.value, download = state.download.value,
                        phoneReachable = state.phone.value, now = now,
                        onReview = { reviewed += it.deckId }, onDownload = {}, onRemove = {}, onDismissDownload = {},
                        onRefresh = { list -> refreshed += list.map { it.deckId } }, busy = busy.value,
                        picturesNotOnPhone = 3
                    )
                }
            }
        }
        // Pictures neither the watch nor the phone has: said, with what to do.
        scrollOfflineTo(OfflineTags.PICTURES)
        rule.onNodeWithTag(OfflineTags.PICTURES, useUnmergedTree = true)
            .assertTextEquals("3 pictures aren't on the phone. Import a new export in the phone app, then open this screen again.")
        scrollOfflineTo(OfflineTags.refresh(1))
        rule.onNodeWithTag(OfflineTags.refresh(1)).assertIsEnabled().performClick()
        assertEquals(listOf(listOf(1L)), refreshed)
        scrollOfflineTo(OfflineTags.REFRESH_ALL)
        rule.onNodeWithText("Refresh all 3", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag(OfflineTags.REFRESH_ALL).performClick()
        // In the order shown: Law, then UPSC's GS1 before GS2.
        assertEquals(listOf(3L, 1L, 2L), refreshed[1])

        // Grades still waiting, or no phone: nothing to refresh from.
        for ((pending, phone) in listOf(2 to true, 0 to false)) {
            rule.runOnIdle { state.pending.value = pending; state.phone.value = phone }
            scrollOfflineTo(OfflineTags.refresh(2))
            rule.onNodeWithTag(OfflineTags.refresh(2)).assertIsNotEnabled()
            scrollOfflineTo(OfflineTags.REFRESH_ALL)
            rule.onNodeWithTag(OfflineTags.REFRESH_ALL).assertIsNotEnabled()
        }
        rule.runOnIdle { state.pending.value = 0; state.phone.value = true }

        // Being refreshed: locked, and says so; the others open as usual.
        rule.runOnIdle { busy.value = setOf(1L, 2L) }
        scrollOfflineTo(OfflineTags.pack(1))
        // Both locked decks say so: one line each.
        rule.onNode(hasText("Refreshing…") and hasAnyAncestor(hasTestTag(OfflineTags.pack(1))), useUnmergedTree = true).assertExists()
        rule.onNodeWithTag(OfflineTags.pack(1)).assertIsNotEnabled().performClick()
        scrollOfflineTo(OfflineTags.pack(3))
        rule.onNodeWithTag(OfflineTags.pack(3)).assertIsEnabled().performClick()
        assertEquals(listOf(3L), reviewed)
        rule.runOnIdle { busy.value = emptySet() }
        scrollOfflineTo(OfflineTags.pack(1))
        rule.onNodeWithTag(OfflineTags.pack(1)).assertIsEnabled()
        rule.onNodeWithText("12 left · 24 h ago", useUnmergedTree = true).assertExists()

        // Refresh and Remove side by side, or one under the other at a large font: never overlapping.
        for (scale in listOf(1f, 1.3f)) {
            rule.runOnIdle { font.value = scale }
            scrollOfflineTo(OfflineTags.remove(2))
            val refresh = rule.onNodeWithTag(OfflineTags.refresh(2)).fetchSemanticsNode().boundsInRoot
            val remove = rule.onNodeWithTag(OfflineTags.remove(2)).fetchSemanticsNode().boundsInRoot
            assertTrue("at ${scale}x: $refresh overlaps $remove", !refresh.overlaps(remove))
        }
        rule.screenshot("offline-refresh")
    }

    /**
     * Subdecks that share a name ("00 Covered" under each topic) are told apart by the decks
     * they sit in, on a line of their own that fits inside the chip, at every font size.
     */
    @Test
    fun downloadedSubdecksOfTheSameNameAreToldApart() {
        val now = 1_700_000_000_000L
        val packs = listOf(
            OfflineStore.Summary(1, "UPSC::GS1::Geography::00 Covered", 30, now, 30, 30, 0),
            OfflineStore.Summary(2, "UPSC::GS2::Polity::00 Covered", 20, now, 20, 20, 0),
            OfflineStore.Summary(3, "Law::BNS::Chapter VI — Of offences affecting the human body::00 Covered", 9, now, 9, 9, 0),
            OfflineStore.Summary(4, "00 Covered", 5, now, 5, 5, 0)
        )
        val font = mutableStateOf(1f)
        rule.setContent {
            WatchSize(null, font.value) {
                AnkiWearTheme {
                    OfflineScreen(
                        packs = packs, pendingGrades = 0, download = Download.Idle, phoneReachable = true, now = now,
                        onReview = {}, onDownload = {}, onRemove = {}, onDismissDownload = {}
                    )
                }
            }
        }
        val expected = mapOf(1L to "… › GS1 › Geography", 2L to "… › GS2 › Polity", 3L to "… › BNS › Chapter VI — Of offences affecting the human body")
        for (scale in listOf(1f, 1.3f)) {
            rule.runOnIdle { font.value = scale }
            rule.waitForIdle()
            for ((id, above) in expected) {
                scrollOfflineTo(OfflineTags.pack(id))
                rule.onNodeWithTag(OfflineTags.parents(id), useUnmergedTree = true).assertTextEquals(above)
                // The parent line and the count under it both sit inside the chip, neither cut off.
                val chip = rule.onNodeWithTag(OfflineTags.pack(id)).fetchSemanticsNode().boundsInRoot
                val line = rule.onNodeWithTag(OfflineTags.parents(id), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                val count = rule.onNode(hasText("left · ", substring = true) and hasAnyAncestor(hasTestTag(OfflineTags.pack(id))), useUnmergedTree = true)
                    .fetchSemanticsNode().boundsInRoot
                for (r in listOf(line, count)) {
                    assertTrue("pack $id at ${scale}x: $r outside $chip", r.top >= chip.top - 1 && r.bottom <= chip.bottom + 1 && r.height > 0)
                }
                assertTrue("pack $id at ${scale}x: count overlaps the parent line", count.top >= line.bottom - 1)
            }
            // A top-level deck has no such line.
            scrollOfflineTo(OfflineTags.pack(4))
            rule.onNodeWithTag(OfflineTags.parents(4), useUnmergedTree = true).assertDoesNotExist()
        }
        rule.screenshot("offline-subdecks")
    }

    @Test
    fun theOfflineScreenShowsDownloadsAndWhatTheyWaitFor() {
        val now = 1_700_000_000_000L
        val law = OfflineStore.Summary(1, "law::example act", 10, now - 2 * 3_600_000, 12, 7, 5)
        val state = ScreenState(listOf(law), pending = 3, download = Download.Idle, phone = true)
        val reviewed = mutableListOf<Long>()
        val removed = mutableListOf<Long>()
        var downloads = 0
        var dismissed = 0
        rule.setContent {
            AnkiWearTheme {
                OfflineScreen(
                    packs = state.packs.value,
                    pendingGrades = state.pending.value,
                    download = state.download.value,
                    phoneReachable = state.phone.value,
                    now = now,
                    onReview = { reviewed += it.deckId },
                    onDownload = { downloads++ },
                    onRemove = { removed += it.deckId },
                    onDismissDownload = { dismissed++ }
                )
            }
        }
        rule.onNodeWithTag(OfflineTags.SYNC).assertTextEquals("3 grades waiting for your phone")
        scrollOfflineTo(OfflineTags.pack(1))
        rule.onNodeWithText("example act", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag(OfflineTags.parents(1), useUnmergedTree = true).assertTextEquals("law")
        rule.onNodeWithText("7 left · 2 h ago", useUnmergedTree = true).assertExists()
        rule.screenshot("offline-screen")
        // A new download waits until the phone has the grades already given.
        scrollOfflineTo(OfflineTags.DOWNLOAD)
        rule.onNodeWithTag(OfflineTags.DOWNLOAD).assertIsNotEnabled()
        rule.onNodeWithText("Once your grades reach the phone").assertExists()

        rule.runOnIdle { state.pending.value = 0; state.phone.value = false }
        scrollOfflineTo(OfflineTags.SYNC)
        rule.onNodeWithTag(OfflineTags.SYNC).assertTextEquals("All grades are in AnkiDroid")
        scrollOfflineTo(OfflineTags.DOWNLOAD)
        rule.onNodeWithTag(OfflineTags.DOWNLOAD).assertIsNotEnabled()
        rule.onNodeWithText("Needs your phone nearby").assertExists()

        rule.runOnIdle { state.phone.value = true }
        rule.onNodeWithTag(OfflineTags.DOWNLOAD).assertIsEnabled().performClick()
        assertEquals(1, downloads)

        rule.runOnIdle { state.download.value = Download.Waiting("law::example act", now) }
        scrollOfflineTo(OfflineTags.DOWNLOAD_STATUS)
        rule.onNodeWithText("Getting law › example act…").assertExists()
        scrollOfflineTo(OfflineTags.DOWNLOAD)
        rule.onNodeWithTag(OfflineTags.DOWNLOAD).assertIsNotEnabled()
        rule.runOnIdle { state.download.value = Download.Waiting("law::example act", now - 61_000) }
        scrollOfflineTo(OfflineTags.DOWNLOAD_STATUS)
        rule.onNodeWithText("Stop waiting").performClick()
        assertEquals(1, dismissed)
        rule.runOnIdle { state.download.value = Download.Failed("The phone couldn't prepare the offline download: boom") }
        scrollOfflineTo(OfflineTags.DOWNLOAD_STATUS)
        rule.onNodeWithText("The phone couldn't prepare the offline download: boom").assertExists()
        rule.onNodeWithText("OK").performClick()
        assertEquals(2, dismissed)

        // Removing takes two taps.
        scrollOfflineTo(OfflineTags.remove(1))
        rule.onNodeWithTag(OfflineTags.remove(1)).performClick()
        assertTrue(removed.isEmpty())
        rule.onNodeWithText("Tap again to remove").assertExists()
        rule.onNodeWithTag(OfflineTags.remove(1)).performClick()
        assertEquals(listOf(1L), removed)

        rule.runOnIdle { state.packs.value = listOf(law) }
        scrollOfflineTo(OfflineTags.pack(1))
        rule.onNodeWithTag(OfflineTags.pack(1)).performClick()
        assertEquals(listOf(1L), reviewed)
    }
}
