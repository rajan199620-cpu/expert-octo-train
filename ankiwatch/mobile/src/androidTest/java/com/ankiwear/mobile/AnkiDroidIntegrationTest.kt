package com.ankiwear.mobile

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.google.android.gms.wearable.DataMap
import kotlinx.coroutines.runBlocking
import com.ankiwatch.core.CardRenderer
import com.ankiwatch.core.ImageSources
import com.ankiwatch.core.IntervalLabel
import com.ankiwatch.core.LearningPlan
import com.ankiwatch.core.OfflinePackCodec
import com.ankiwatch.core.OfflineQueue
import com.ankiwatch.core.PayloadBudget
import com.ankiwatch.core.RenderOptions
import com.ankiwatch.core.Wire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.regex.Pattern
import kotlin.random.Random

/**
 * Runs the phone companion's AnkiDroid code against the real AnkiDroid app (installed on the
 * emulator by CI): creates decks and cloze notes through AnkiDroid's public API, then checks
 * what the watch would be sent and that answers really land in AnkiDroid's scheduler.
 */
@RunWith(AndroidJUnit4::class)
class AnkiDroidIntegrationTest {

    @get:Rule
    val permission: GrantPermissionRule = GrantPermissionRule.grant(AnkiDroidHelper.READ_WRITE_PERMISSION)

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = context.contentResolver
    private val helper = AnkiDroidHelper(context)

    private companion object {
        const val TAG = "AnkiWatchIT"
        const val AUTHORITY = "content://com.ichi2.anki.flashcards"
        val DECKS: Uri = Uri.parse("$AUTHORITY/decks")
        val MODELS: Uri = Uri.parse("$AUTHORITY/models")
        val NOTES: Uri = Uri.parse("$AUTHORITY/notes")
        const val SEP = "\u001f"
        var initialized = false
    }

    // ── Setup: AnkiDroid must have a collection before its provider answers ──────────────

    @Before
    fun ensureAnkiDroidReady() {
        assertTrue("AnkiDroid not visible to the app (package <queries>?)", helper.isAnkiDroidInstalled())
        if (initialized) return
        if (!providerWorks()) {
            Log.i(TAG, "Provider not ready; launching AnkiDroid once to create its collection")
            launchAnkiDroidOnce()
        }
        assertTrue("AnkiDroid's provider never became usable", providerWorks())
        initialized = true
    }

    private fun providerWorks(): Boolean = try {
        resolver.query(MODELS, arrayOf("_id", "name"), null, null, null)?.use { it.count > 0 } ?: false
    } catch (e: Exception) {
        Log.w(TAG, "provider check failed: $e")
        false
    }

    private fun launchAnkiDroidOnce() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        assertNotNull(
            "No launcher intent for AnkiDroid",
            context.packageManager.getLaunchIntentForPackage(AnkiDroidHelper.ANKIDROID_PACKAGE)
        )
        // Started from the shell: a background app can't start another app's activity.
        device.executeShellCommand("monkey -p ${AnkiDroidHelper.ANKIDROID_PACKAGE} -c android.intent.category.LAUNCHER 1")
        device.wait(Until.hasObject(By.pkg(AnkiDroidHelper.ANKIDROID_PACKAGE).depth(0)), 15_000)
        // Click through first-run screens: intro, permission prompts, "get started". CI has
        // already granted "All files access", which is what enables AnkiDroid's Continue.
        val buttons = Pattern.compile("(?i)(get started|continue|ok|allow|accept|skip|next|done)")
        repeat(12) { step ->
            if (providerWorks()) return
            val onScreen = device.findObjects(By.text(Pattern.compile(".+"))).joinToString(" | ") { it.text }
            Log.i(TAG, "first-run step $step, screen: $onScreen")
            val button = device.findObject(By.text(buttons).enabled(true))
            if (button != null) {
                Log.i(TAG, "tapping '${button.text}'")
                button.click()
            }
            SystemClock.sleep(2_500)
        }
    }

    // ── AnkiDroid API helpers (same calls AnkiDroid's own AddContentApi makes) ───────────

    private fun createDeck(name: String): Long {
        val uri = resolver.insert(DECKS, ContentValues().apply { put("deck_name", name) })
        return uri!!.lastPathSegment!!.toLong()
    }

    private data class Model(val id: Long, val name: String, val fields: List<String>, val type: Int?)

    private fun models(): List<Model> {
        val out = ArrayList<Model>()
        val withType = try {
            resolver.query(MODELS, arrayOf("_id", "name", "field_names", "type"), null, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "model 'type' column unavailable: $e")
            null
        }
        val cursor = withType ?: resolver.query(MODELS, arrayOf("_id", "name", "field_names"), null, null, null)
        cursor!!.use {
            val typeIdx = it.getColumnIndex("type")
            while (it.moveToNext()) {
                out.add(
                    Model(
                        id = it.getLong(0),
                        name = it.getString(1),
                        fields = it.getString(2).split(SEP),
                        type = if (typeIdx >= 0) it.getInt(typeIdx) else null
                    )
                )
            }
        }
        return out
    }

    private fun stockCloze(): Model {
        val all = models()
        Log.i(TAG, "models: ${all.map { "${it.name}(type=${it.type}, fields=${it.fields})" }}")
        return all.firstOrNull { it.type == 1 && "Text" in it.fields }
            ?: all.first { it.name.contains("Cloze", ignoreCase = true) && "Text" in it.fields }
    }

    private fun stockBasic(): Model = models().first { it.fields == listOf("Front", "Back") }

    /** Adds a note and moves all its cards into [deckId]. */
    private fun addNote(model: Model, deckId: Long, fields: List<String>): Long {
        val noteUri = resolver.insert(NOTES, ContentValues().apply {
            put("mid", model.id)
            put("flds", fields.joinToString(SEP))
            put("tags", "ankiwatch-ci")
        })
        assertNotNull("note insert failed for model ${model.name}", noteUri)
        val cardsUri = Uri.withAppendedPath(noteUri, "cards")
        val ords = ArrayList<String>()
        resolver.query(cardsUri, null, null, null, null)!!.use {
            val ordIdx = it.getColumnIndexOrThrow("ord")
            while (it.moveToNext()) ords.add(it.getString(ordIdx))
        }
        for (ord in ords) {
            resolver.update(Uri.withAppendedPath(cardsUri, ord), ContentValues().apply { put("deck_id", deckId) }, null, null)
        }
        return noteUri!!.lastPathSegment!!.toLong()
    }

    // ── Tests ────────────────────────────────────────────────────────────────────────────

    private val lawText = """<div class="header header-blue">Act §999 — Example offence</div>
        |<p>{{c1::#A person commits the example offence::which act?}} when:</p>
        |<ol><li><b>First limb:</b> {{c2::by persuading another person::first mode}}</li>
        |<li><b>Second limb:</b> {{c3::by agreeing with others::second mode}}</li></ol>""".trimMargin()

    @Test
    fun clozeCardsReachTheWatchAsRawFieldsWithTheRightClozeNumber() {
        val model = stockCloze()
        val deckId = createDeck("AnkiWatch CI::cloze ${System.nanoTime()}")
        val noteId = addNote(model, deckId, listOf(lawText, "Back extra text") + List(model.fields.size - 2) { "" })

        val counts = helper.getDeckDueBreakdown(deckId)
        Log.i(TAG, "fresh deck counts: $counts")
        assertNotNull(counts)
        // Three new cloze cards, nothing in learning or review: proves the [learn, review, new]
        // column order the phone app assumes for deck_count.
        assertEquals(3, counts!!.newCount)
        assertEquals(0, counts.learnCount)
        assertEquals(0, counts.reviewCount)

        assertTrue(helper.setSelectedDeck(deckId))
        val cards = helper.getScheduledCards(deckId, limit = 10)
        Log.i(TAG, "scheduled: ${cards.map { "${it.noteId}/${it.cardOrd} cloze=${it.cloze?.clozeNumber}" }}")
        assertTrue("no cards scheduled", cards.isNotEmpty())
        for (card in cards) {
            assertEquals(noteId, card.noteId)
            val cloze = card.cloze
            assertNotNull("card ord ${card.cardOrd} was not sent as a cloze card", cloze)
            assertEquals(card.cardOrd + 1, cloze!!.clozeNumber)
            assertTrue(cloze.content.contains("{{c2::by persuading another person::first mode}}"))
            assertEquals(listOf("Back Extra" to "Back extra text"), cloze.extras)
            assertEquals("", card.question) // no template HTML travels for cloze cards
            assertEquals(4, card.buttonCount)
            assertEquals(4, card.nextReviewTimes.size)

            // What the watch shows on the question side never contains the tested answer.
            val front = CardRenderer.render(cloze.content, RenderOptions(activeOrd = cloze.clozeNumber)).plainText()
            when (cloze.clozeNumber) {
                1 -> assertFalse(front, front.contains("A person commits"))
                2 -> assertFalse(front, front.contains("persuading"))
                3 -> assertFalse(front, front.contains("agreeing"))
            }
            // And the DataItem stays far below the 100 KiB limit.
            val bytes = cardToDataMap(card).toByteArray().size
            assertTrue("DataMap $bytes bytes", bytes < 20_000)
        }
    }

    @Test
    fun answersReallyLandInAnkiDroid() {
        val model = stockCloze()
        val deckId = createDeck("AnkiWatch CI::answers ${System.nanoTime()}")
        addNote(model, deckId, listOf("{{c1::one}} {{c2::two}} {{c3::three}}", "") + List(model.fields.size - 2) { "" })
        helper.setSelectedDeck(deckId)
        val first = helper.getScheduledCards(deckId).first()

        // Good on a new card: it leaves the new queue.
        assertTrue(helper.answerCard(first.noteId, first.cardOrd, ease = 3, timeTakenMs = 4_000))
        val afterGood = helper.getDeckDueBreakdown(deckId)!!
        Log.i(TAG, "after Good: $afterGood")
        assertEquals(2, afterGood.newCount)
        val next = helper.getScheduledCards(deckId)
        assertTrue("the answered card came straight back: $next",
            next.firstOrNull()?.let { it.noteId == first.noteId && it.cardOrd == first.cardOrd } != true)

        // Again on the next card: it goes to learning and is due again shortly.
        val second = next.first()
        assertTrue(helper.answerCard(second.noteId, second.cardOrd, ease = 1, timeTakenMs = 2_000))
        val afterAgain = helper.getDeckDueBreakdown(deckId)!!
        Log.i(TAG, "after Again: $afterAgain")
        assertEquals(1, afterAgain.newCount)
        assertTrue(afterAgain.learnCount >= 1)

        // The retry path used after "Again" on the last card can rebuild a card on demand.
        val retried = helper.synthesizeCardForRetry(second.noteId, second.cardOrd)
        assertNotNull(retried)
        assertEquals(second.cardOrd + 1, retried!!.cloze!!.clozeNumber)
    }

    @Test
    fun buryHidesTheCardUntilTomorrowAndLeavesItsSiblings() {
        val model = stockCloze()
        val deckId = createDeck("AnkiWatch CI::bury ${System.nanoTime()}")
        addNote(model, deckId, listOf("{{c1::one}} {{c2::two}} {{c3::three}}", "") + List(model.fields.size - 2) { "" })
        helper.setSelectedDeck(deckId)
        val first = helper.getScheduledCards(deckId).first()

        assertTrue(helper.buryCard(first.noteId, first.cardOrd))
        val after = helper.getDeckDueBreakdown(deckId)!!
        Log.i(TAG, "after bury: $after")
        assertEquals(2, after.newCount)
        val next = helper.getScheduledCards(deckId, limit = 10)
        assertFalse("the buried card is still scheduled: $next",
            next.any { it.noteId == first.noteId && it.cardOrd == first.cardOrd })
        assertTrue("its siblings went with it: $next", next.isNotEmpty())
    }

    @Test
    fun buryingEveryCardEmptiesTodaysQueue() {
        val model = stockCloze()
        // Top level, so the shared "AnkiWatch CI" parent's daily new-card limit can't interfere.
        val deckId = createDeck("AnkiWatch bury-all ${System.nanoTime()}")
        var total = 0
        for (n in 0 until 6) {
            val k = 1 + n % 3
            addNote(model, deckId, listOf((1..k).joinToString(" ") { "w$n {{c$it::s$n-$it}}" }, "") + List(model.fields.size - 2) { "" })
            total += k
        }
        helper.setSelectedDeck(deckId)
        assertEquals(total, helper.getDeckDueBreakdown(deckId)!!.newCount)
        val buried = HashSet<Pair<Long, Int>>()
        while (true) {
            val next = helper.getScheduledCards(deckId, limit = 10)
            assertFalse("a buried card came back: $next", next.any { (it.noteId to it.cardOrd) in buried })
            val card = next.firstOrNull() ?: break
            assertTrue("bury failed for ${card.noteId}/${card.cardOrd}", helper.buryCard(card.noteId, card.cardOrd))
            buried += card.noteId to card.cardOrd
            assertTrue("more buries (${buried.size}) than cards ($total)", buried.size <= total)
        }
        Log.i(TAG, "buried all $total cards")
        assertEquals(total, buried.size)
        val counts = helper.getDeckDueBreakdown(deckId)!!
        assertEquals("$counts", 0, counts.totalDue)
    }

    @Test
    fun staleOrBogusBuriesFailWithoutHarm() {
        val model = stockCloze()
        val deckId = createDeck("AnkiWatch bury-stale ${System.nanoTime()}")
        val noteId = addNote(model, deckId, listOf("{{c1::one}} {{c2::two}}", "") + List(model.fields.size - 2) { "" })
        helper.setSelectedDeck(deckId)
        // A card the note doesn't have, and a note that no longer exists (deleted on the phone
        // while the watch still showed it): no crash, just false.
        assertFalse(helper.buryCard(noteId, 7))
        assertFalse(helper.buryCard(Long.MAX_VALUE - 1, 0))
        assertEquals(2, helper.getDeckDueBreakdown(deckId)!!.newCount)

        // AnkiDroid still answers, and the same bury delivered twice is harmless.
        val card = helper.getScheduledCards(deckId).first()
        assertTrue(helper.buryCard(card.noteId, card.cardOrd))
        helper.buryCard(card.noteId, card.cardOrd)
        assertEquals(1, helper.getDeckDueBreakdown(deckId)!!.newCount)
        val left = helper.getScheduledCards(deckId, limit = 10)
        assertEquals(listOf(noteId to 1 - card.cardOrd), left.map { it.noteId to it.cardOrd })
    }

    @Test
    fun hugeNotesAreTrimmedToFitTheDataLayer() {
        val model = stockCloze()
        val deckId = createDeck("AnkiWatch CI::huge ${System.nanoTime()}")
        val image = "<img src=\"data:image/png;base64,${"A".repeat(150_000)}\" alt=\"diagram\">"
        val bigText = image + "<p>" + "statute words {{c1::answer}} ".repeat(4_000) + "</p>"
        addNote(model, deckId, listOf(bigText, "x".repeat(30_000)) + List(model.fields.size - 2) { "" })
        val cards = helper.getScheduledCards(deckId)
        val card = cards.first()
        assertFalse("base64 image data reached the payload", card.cloze!!.content.contains("base64"))
        val fitted = fitToDataItem(cards)
        val bytes = cardToDataMap(fitted.first()).toByteArray().size
        Log.i(TAG, "huge note: raw=${bigText.length} chars, sent=$bytes bytes")
        assertTrue("DataMap is $bytes bytes", bytes < 100 * 1024)
        val front = CardRenderer.render(fitted.first().cloze!!.content, RenderOptions(activeOrd = 1)).plainText()
        assertFalse(front.contains("answer"))
    }

    @Test
    fun basicCardsUseSanitizedTemplateHtml() {
        val model = stockBasic()
        val deckId = createDeck("AnkiWatch CI::basic ${System.nanoTime()}")
        addNote(model, deckId, listOf("Front <b>bold</b> <img src=\"data:image/png;base64,AAAA\">", "Back text"))
        val card = helper.getScheduledCards(deckId).first()
        Log.i(TAG, "basic question: ${card.question.take(300)}")
        assertEquals(null, card.cloze)
        assertTrue(card.question.contains("Front"))
        assertFalse(card.question.contains("base64"))
        assertFalse(card.question.contains("<script", ignoreCase = true))
        val answer = CardRenderer.render(card.answer, RenderOptions()).plainText()
        assertTrue(answer, answer.contains("Back text"))
    }

    @Test
    fun stressManyNotesAndAnswers() {
        val model = stockCloze()
        val rnd = Random(7)
        val decks = (1..3).map { createDeck("AnkiWatch CI::stress $it ${System.nanoTime()}") }
        var notes = 0
        val addStart = SystemClock.uptimeMillis()
        for (deckId in decks) repeat(12) {
            val clozes = (1..(1 + rnd.nextInt(4))).joinToString(" ") { n -> "w{{c$n::s${rnd.nextInt(1000)}::h$n}}" }
            addNote(model, deckId, listOf("<p>$clozes</p>", "") + List(model.fields.size - 2) { "" })
            notes++
        }
        Log.i(TAG, "added $notes notes in ${SystemClock.uptimeMillis() - addStart}ms")

        var answered = 0
        val buried = HashSet<Pair<Long, Int>>()
        val answerStart = SystemClock.uptimeMillis()
        for (deckId in decks) {
            helper.setSelectedDeck(deckId)
            repeat(30) {
                val card = helper.getScheduledCards(deckId).firstOrNull() ?: return@repeat
                assertNotNull(card.cloze)
                val key = card.noteId to card.cardOrd
                assertFalse("buried card $key came back", key in buried)
                val ease = listOf(Wire.EASE_BURY, 1, 3, 3, 3, 4)[rnd.nextInt(6)]
                if (ease == Wire.EASE_BURY) {
                    assertTrue("bury failed for $key", helper.buryCard(card.noteId, card.cardOrd))
                    buried += key
                } else {
                    assertTrue("answer failed for $key", helper.answerCard(card.noteId, card.cardOrd, ease, 3_000))
                }
                answered++
            }
        }
        val perAnswer = (SystemClock.uptimeMillis() - answerStart) / maxOf(answered, 1)
        Log.i(TAG, "stress: answered $answered cards (${buried.size} buried), ${perAnswer}ms per fetch+answer")
        assertTrue(answered >= 30)
        assertTrue("no buries in the mix", buried.isNotEmpty())
        assertTrue("fetch+answer took ${perAnswer}ms", perAnswer < 2_000)
        assertTrue(PayloadBudget.MAX_BYTES < 100 * 1024)
    }

    // ── Offline review: download, then grades applied later in a batch ──────────────────

    /** A deck of cloze notes; [textOf] maps each note to its text, the same in a twin deck. */
    private class Deck(val id: Long, val textOf: Map<Long, String>)

    private fun deckWith(name: String, texts: List<String>): Deck {
        val model = stockCloze()
        val id = createDeck(name)
        // Top-level decks: the shared "AnkiWatch CI" parent's daily limits can't interfere.
        return Deck(id, texts.associateBy { addNote(model, id, listOf(it, "") + List(model.fields.size - 2) { "" }) })
    }

    /** What the watch writes for an answer, as the phone will read it from the Data Layer. */
    private fun queued(noteId: Long, ord: Int, ease: Int?, deckId: Long, seq: Long, offline: Boolean = true): QueuedAnswer {
        val uuid = UUID.randomUUID().toString()
        val map = DataMap().apply {
            putString(Wire.KEY_ANSWER_UUID, uuid)
            putLong(Wire.KEY_NOTE_ID, noteId)
            putInt(Wire.KEY_CARD_ORD, ord)
            ease?.let { putInt(Wire.KEY_EASE, it) }
            putLong(Wire.KEY_TIME_TAKEN, 4_000)
            putLong(Wire.KEY_DECK_ID, deckId)
            putLong(Wire.KEY_TIMESTAMP, 1_700_000_000_000 + seq * 1_000)
            putBoolean(Wire.KEY_OFFLINE, offline)
            putLong(Wire.KEY_SEQ, seq)
        }
        return Uri.parse("wear://watch${Wire.PATH_ANSWER_PREFIX}$uuid") to map
    }

    /** The Data Layer's queue of answers, in memory: what the phone sees once the watch is back. */
    private class FakeQueue(items: List<QueuedAnswer>) : AnswerQueue {
        val items = items.toMutableList()
        /** Each ack sent to the watch: the names of the answers it covers. */
        val acks = ArrayList<List<String>>()
        /** The watch can't be told: acknowledge throws, as the Data Layer would. */
        var failAcks = false
        override suspend fun pendingAnswers(): List<QueuedAnswer> = items.toList()
        override suspend fun deleteAnswerItem(uri: Uri) {
            // The watch may never hear of a deletion: it must have been told first.
            val name = Wire.answerName(uri.path)!!
            check(acks.any { name in it }) { "deleted $name before acknowledging it" }
            items.removeAll { it.first == uri }
        }
        override suspend fun acknowledge(names: List<String>) {
            if (failAcks) throw IllegalStateException("Wearable API unavailable")
            acks += names.toList()
        }
    }

    private fun names(items: List<QueuedAnswer>): Set<String> = items.map { Wire.answerName(it.first.path)!! }.toSet()

    private fun sync(queue: FakeQueue): AnswerSync.Report =
        runBlocking { AnswerSync(helper, queue, AnswerDedupeStore(context), ExchangeLog(context)).run() }!!

    /** Each due card's labels for Again, Hard and Good (Easy may carry AnkiDroid's random fuzz). */
    private fun dueLabels(deck: Deck): Map<Pair<String, Int>, List<String>> =
        helper.getScheduledCards(deck.id, limit = 100).associate { (deck.textOf.getValue(it.noteId) to it.cardOrd) to it.nextReviewTimes.take(3) }

    private fun counts(deck: Deck) = helper.getDeckDueBreakdown(deck.id)!!.let { Triple(it.newCount, it.learnCount, it.reviewCount) }

    /**
     * Brand-new cards graded offline really change in AnkiDroid (their count of answers goes
     * up, which the phone checks for every grade); a grade AnkiDroid doesn't take stays
     * queued with the card's later grades, others go on, and after a few runs it is given up.
     */
    @Test
    fun newCardsGradedOfflineReallyGoInAndRefusedGradesWait() {
        val deck = deckWith("AnkiWatch new cards ${System.nanoTime()}", (1..4).map { "n$it {{c1::x$it}}" })
        helper.setSelectedDeck(deck.id)
        val cards = helper.getScheduledCards(deck.id, limit = 10)
        assertEquals(4, cards.size)
        val repsBefore = cards.map { helper.cardReps(it.noteId, it.cardOrd) }
        Log.i(TAG, "reps before: $repsBefore, state: ${helper.cardState(cards[0].noteId, cards[0].cardOrd)}")
        // The check that a grade went in needs AnkiDroid's card state: this AnkiDroid must give
        // it in full, or the check would quietly never run.
        assertEquals(8, helper.cardState(cards[0].noteId, cards[0].cardOrd)?.size)

        // Good, Easy, Again, Hard on four new cards, and two grades for a card that isn't there
        // (a note deleted on the phone, say), between them.
        val ghost = Long.MAX_VALUE - 7
        val items = listOf(
            queued(cards[0].noteId, cards[0].cardOrd, 3, deck.id, seq = 1),
            queued(ghost, 0, 3, deck.id, seq = 2),
            queued(cards[1].noteId, cards[1].cardOrd, 4, deck.id, seq = 3),
            queued(ghost, 0, 3, deck.id, seq = 4),
            queued(cards[2].noteId, cards[2].cardOrd, 1, deck.id, seq = 5),
            queued(cards[3].noteId, cards[3].cardOrd, 2, deck.id, seq = 6)
        )
        val queue = FakeQueue(items)
        val first = sync(queue)
        assertEquals(4, first.applied)
        assertEquals(2, first.waiting) // the ghost's grade, and its next one behind it
        assertEquals(null, first.stopped)
        assertEquals(names(listOf(items[1], items[3])), names(queue.items))
        assertEquals(0, counts(deck).first) // no card left new
        cards.forEachIndexed { i, c ->
            val before = repsBefore[i] ?: return@forEachIndexed
            val after = helper.cardReps(c.noteId, c.cardOrd)!!
            assertTrue("card $i: answers $before → $after", after > before)
        }
        assertTrue(ExchangeLog(context).gradeLines().first().contains("not taken by AnkiDroid yet"))

        // Tried again each run; given up on after the last try, the card's later grade with
        // it, and gone from the queue.
        val second = sync(queue)
        assertEquals(2, second.waiting)
        val third = sync(queue)
        assertEquals(2, third.refused)
        assertEquals(0, third.waiting)
        assertTrue("left behind: ${queue.items.size}", queue.items.isEmpty())
        assertTrue(ExchangeLog(context).gradeLines().first().contains("refused by AnkiDroid"))
    }

    /**
     * Random queues of grades (any card, any grade, in any order of arrival), with grades for
     * cards that aren't there and the watch now and then not reachable to be told: run after
     * run, every grade goes into AnkiDroid exactly once (each card's count of answers goes up
     * by exactly the grades it was given), and the queue empties.
     */
    /**
     * Diagnosis, logged: does a grade of each kind go into a brand-new card right away, after
     * a pause, after the deck is selected? (Hard on new cards was seen not to, at times.)
     */
    private fun probeNewCardGrades(label: String) {
        val deck = deckWith("AnkiWatch probe $label ${System.nanoTime()}", (1..8).map { "p$it {{c1::x$it}}" })
        val cards = helper.getScheduledCards(deck.id, limit = 20)
        Log.i(TAG, "probe $label: steps ${helper.getDeckSteps()[deck.id]}, ${cards.size} cards")
        cards.forEachIndexed { i, c ->
            when (i) {
                2 -> SystemClock.sleep(3_000)
                4 -> {
                    helper.setSelectedDeck(deck.id)
                    helper.getScheduledCards(deck.id, limit = 1)
                }
            }
            val ease = listOf(2, 3, 2, 1, 2, 4, 2, 2)[i % 8]
            val before = helper.cardState(c.noteId, c.cardOrd)
            val rows = helper.answerCard(c.noteId, c.cardOrd, ease, 4_000)
            val after = helper.cardState(c.noteId, c.cardOrd)
            Log.i(TAG, "probe $label #$i ease=$ease rows=$rows went in=${before != after}: $before -> $after")
        }
    }

    @Test
    fun randomGradeQueuesGoInExactlyOnce() {
        probeNewCardGrades("before")
        val rnd = Random(77)
        val deck = deckWith("AnkiWatch grade stress ${System.nanoTime()}", (1..8).map { "g$it {{c1::x$it}} {{c2::y$it}}" })
        helper.setSelectedDeck(deck.id)
        val cards = helper.getScheduledCards(deck.id, limit = 50).map { it.noteId to it.cardOrd }
        assertEquals(16, cards.size)
        val before = cards.associateWith { helper.cardReps(it.first, it.second)!! }
        val given = HashMap<Pair<Long, Int>, Int>()
        val items = ArrayList<QueuedAnswer>()
        var seq = 0L
        repeat(60) {
            if (rnd.nextInt(8) == 0) {
                items += queued(Long.MAX_VALUE - rnd.nextInt(3), 0, 3, deck.id, ++seq) // a deleted note's card
            } else {
                val card = cards[rnd.nextInt(cards.size)]
                items += queued(card.first, card.second, 1 + rnd.nextInt(4), deck.id, ++seq)
                given.merge(card, 1, Int::plus)
            }
        }
        val queue = FakeQueue(items.shuffled(rnd))
        var runs = 0
        while (queue.items.isNotEmpty()) {
            queue.failAcks = rnd.nextInt(4) == 0
            runBlocking { AnswerSync(helper, queue, AnswerDedupeStore(context), ExchangeLog(context)).run() }
            assertTrue("the queue never empties: ${queue.items.size} left", ++runs < 30)
        }
        Log.i(TAG, "grade stress: ${items.size} grades, ${given.values.sum()} real, emptied in $runs runs")
        probeNewCardGrades("after")
        // Out of AnkiDroid's order: from the back of the queue, each kind of grade.
        val back = deckWith("AnkiWatch probe back ${System.nanoTime()}", (1..12).map { "q$it {{c1::x$it}}" })
        val queueOrder = helper.getScheduledCards(back.id, limit = 20)
        helper.setSelectedDeck(back.id)
        queueOrder.reversed().forEachIndexed { i, c ->
            val ease = listOf(2, 3, 1, 4)[i % 4]
            val top = helper.getScheduledCards(back.id, limit = 1).firstOrNull()
            val before = helper.cardState(c.noteId, c.cardOrd)
            helper.answerCard(c.noteId, c.cardOrd, ease, 4_000)
            val after = helper.cardState(c.noteId, c.cardOrd)
            Log.i(TAG, "probe back #$i ease=$ease top=${top?.noteId == c.noteId} went in=${before != after}")
        }
        for ((card, n) in given) {
            assertEquals("card $card: answers", before.getValue(card) + n, helper.cardReps(card.first, card.second))
        }
    }

    @Test
    fun anOfflineDownloadIsTheDeckAsAnkiDroidWouldServeIt() {
        val deck = deckWith("AnkiWatch offline pack ${System.nanoTime()}", (1..8).map { n ->
            (1..(1 + n % 3)).joinToString(" ") { "w$n {{c$it::s$n-$it}}" }
        })
        val start = SystemClock.uptimeMillis()
        val pack = buildOfflinePack(helper, deck.id, "Offline")
        val ms = SystemClock.uptimeMillis() - start
        assertEquals(17, pack.cards.size)
        assertEquals(helper.getDeckDueBreakdown(deck.id)!!.totalDue, pack.cards.size)
        val live = helper.getScheduledCards(deck.id, limit = 100)
        assertEquals("not AnkiDroid's order", live.map { it.noteId to it.cardOrd }, pack.cards.map { it.noteId to it.cardOrd })
        for (card in pack.cards) {
            assertEquals(card.cardOrd + 1, card.clozeNumber)
            assertEquals(4, card.nextReviewTimes.size)
            // The watch times learning cards from these: every one must be readable.
            for (label in card.nextReviewTimes) assertNotNull("unreadable label '$label'", IntervalLabel.millis(label))
            // The deck's learning steps came along, and they are the ones its labels show.
            val steps = card.steps
            assertNotNull("no deck settings", steps)
            assertTrue("steps $steps vs labels ${card.nextReviewTimes}", LearningPlan.close(steps!!.learnMs[0], IntervalLabel.millis(card.nextReviewTimes[0])!!))
        }
        Log.i(TAG, "offline pack deck settings: ${pack.cards.first().steps}")
        val bytes = OfflinePackCodec.encode(pack)
        assertEquals(pack, OfflinePackCodec.decode(bytes))
        Log.i(TAG, "offline pack: ${pack.cards.size} cards in ${ms}ms, ${bytes.size} bytes, labels ${pack.cards.first().nextReviewTimes}")
    }

    /**
     * The same first answers, given live on one deck and offline on its twin (recorded by the
     * watch's queue, applied later in a shuffled batch): AnkiDroid must end up with the very
     * same schedule on both.
     */
    @Test
    fun offlineGradesScheduleExactlyLikeLiveOnes() {
        val texts = (1..10).map { n -> "w$n {{c1::a$n}} {{c2::b$n}}" }
        val nano = System.nanoTime()
        val live = deckWith("AnkiWatch live $nano", texts)
        val offline = deckWith("AnkiWatch offline $nano", texts)
        val grades = listOf(1, 2, 3, 4, Wire.EASE_BURY)

        val applier = AnswerApplier(helper, AnswerDedupeStore(context))
        helper.setSelectedDeck(live.id)
        val liveOrder = helper.getScheduledCards(live.id, limit = 100)
        assertEquals(20, liveOrder.size)
        runBlocking {
            liveOrder.forEachIndexed { i, card ->
                val answer = WatchAnswer(UUID.randomUUID().toString(), card.noteId, card.cardOrd, grades[i % grades.size], 4_000, live.id)
                assertEquals(AnswerApplier.Result.APPLIED, applier.apply(answer))
            }
        }

        val pack = buildOfflinePack(helper, offline.id, "Offline")
        val queue = OfflineQueue(pack)
        val recorded = ArrayList<QueuedAnswer>()
        pack.cards.forEachIndexed { i, card ->
            queue.answer(card.key, grades[i % grades.size], i * 5_000L)
            recorded += queued(card.noteId, card.cardOrd, grades[i % grades.size], offline.id, seq = i + 1L)
        }
        SystemClock.sleep(1_500) // grades reach the phone a while later
        val fake = FakeQueue(recorded.shuffled(Random(1)))
        val report = sync(fake)
        assertEquals(20, report.applied)
        assertEquals(null, report.stopped)
        assertEquals(null, report.replyTo)
        assertTrue("items left behind", fake.items.isEmpty())

        assertEquals(counts(live), counts(offline))
        val liveDue = dueLabels(live)
        Log.i(TAG, "after first answers: ${counts(live)}, due: $liveDue")
        assertEquals(12, liveDue.size) // Again, Hard and Good leave cards in learning
        assertEquals(liveDue, dueLabels(offline))
    }

    /**
     * A whole session: Again/Hard/Good/Easy/Bury on first sight, then Good until each card is
     * done. Offline, the watch decides when a learning card comes back; it must ask for exactly
     * as many answers per card as AnkiDroid does live, and leave the deck in the same state.
     */
    @Test
    fun aWholeOfflineSessionAsksForWhatAnkiDroidWould() {
        val texts = (1..6).map { n -> "v$n {{c1::a$n}} {{c2::b$n}}" }
        val nano = System.nanoTime()
        val live = deckWith("AnkiWatch live session $nano", texts)
        val offline = deckWith("AnkiWatch offline session $nano", texts)
        val grades = listOf(1, 2, 3, 4, Wire.EASE_BURY)

        val applier = AnswerApplier(helper, AnswerDedupeStore(context))
        helper.setSelectedDeck(live.id)
        val position = helper.getScheduledCards(live.id, limit = 100)
            .mapIndexed { i, c -> (live.textOf.getValue(c.noteId) to c.cardOrd) to i }.toMap()
        val liveCounts = HashMap<Pair<String, Int>, Int>()
        // AnkiDroid's labels each time a card came back: what the watch must show offline.
        val liveLabels = HashMap<Pair<Pair<String, Int>, Int>, List<String>>()
        runBlocking {
            var guard = 0
            while (true) {
                val top = helper.getScheduledCards(live.id, limit = 1).firstOrNull() ?: break
                val key = live.textOf.getValue(top.noteId) to top.cardOrd
                val n = liveCounts[key] ?: 0
                val ease = if (n == 0) grades[position.getValue(key) % grades.size] else 3
                if (n > 0) liveLabels[key to n] = top.nextReviewTimes
                applier.apply(WatchAnswer(UUID.randomUUID().toString(), top.noteId, top.cardOrd, ease, 3_000, live.id))
                liveCounts[key] = n + 1
                assertTrue("live session doesn't end", ++guard < 200)
            }
        }

        val pack = buildOfflinePack(helper, offline.id, "Offline")
        val queue = OfflineQueue(pack)
        val offlineCounts = HashMap<Pair<String, Int>, Int>()
        val offlineLabels = HashMap<Pair<Pair<String, Int>, Int>, List<String>>()
        val recorded = ArrayList<QueuedAnswer>()
        var now = 0L
        var seq = 0L
        loop@ while (true) {
            when (val next = queue.next(now)) {
                is OfflineQueue.Next.Show -> {
                    val card = next.card
                    val key = offline.textOf.getValue(card.noteId) to card.cardOrd
                    val n = offlineCounts[key] ?: 0
                    val ease = if (n == 0) grades[pack.cards.indexOf(card) % grades.size] else 3
                    if (n > 0) offlineLabels[key to n] = queue.labels(card.key)
                    queue.answer(card.key, ease, now)
                    recorded += queued(card.noteId, card.cardOrd, ease, offline.id, ++seq)
                    offlineCounts[key] = n + 1
                    now += 8_000
                }
                is OfflineQueue.Next.Wait -> now = next.until
                OfflineQueue.Next.Finished -> break@loop
            }
            assertTrue("offline session doesn't end", seq < 200)
        }
        Log.i(TAG, "live answers per card: $liveCounts")
        Log.i(TAG, "offline answers per card: $offlineCounts")
        assertEquals(liveCounts, offlineCounts)

        // A card that comes back shows the times AnkiDroid shows for it then: Again, Hard
        // and Good (Easy may carry AnkiDroid's fuzz), none of them blank: this collection
        // is on SM-2, whose graduating interval the watch knows.
        Log.i(TAG, "repeat labels live: $liveLabels")
        Log.i(TAG, "repeat labels offline: $offlineLabels")
        assertEquals(liveLabels.keys, offlineLabels.keys)
        assertTrue("no card came back", liveLabels.isNotEmpty())
        var shown = 0
        for ((at, live) in liveLabels) {
            val offline = offlineLabels.getValue(at)
            for (i in 0 until 3) {
                val want = IntervalLabel.millis(live[i])!!
                assertTrue("$at button ${i + 1}: blank, AnkiDroid shows ${live[i]}", offline[i].isNotEmpty())
                val got = IntervalLabel.millis(offline[i])!!
                assertTrue("$at button ${i + 1}: watch ${offline[i]}, AnkiDroid ${live[i]}", LearningPlan.close(got, want))
                shown++
            }
        }
        Log.i(TAG, "repeat labels: $shown matched AnkiDroid's")

        val report = sync(FakeQueue(recorded.shuffled(Random(2))))
        assertEquals(recorded.size, report.applied)
        assertEquals(counts(live), counts(offline))
        assertEquals(dueLabels(live), dueLabels(offline))
    }

    /** A PNG of [w]×[h]: left half blue, right half see-through (as pasted diagrams often are). */
    private fun png(w: Int, h: Int): ByteArray {
        val bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(bitmap).drawRect(0f, 0f, w / 2f, h.toFloat(), android.graphics.Paint().apply { color = 0xFF2040C0.toInt() })
        val out = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    private fun size(bytes: ByteArray): Pair<Int, Int> {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        return o.outWidth to o.outHeight
    }

    /**
     * An Image Occlusion note (Anki's own kind: shapes as clozes, the image in another field)
     * reaches the watch as occlusion cards, one per shape, with its image shrunk for the watch,
     * live and in an offline download; a cloze card's image goes along too.
     */
    @Test
    fun imageOcclusionCardsAndImagesReachTheWatch() {
        val nano = System.nanoTime()
        val image = "io-ci-$nano.png"
        val diagram = "diagram-ci-$nano.png"
        val library = MediaLibrary(context)
        library.importedDir.mkdirs()
        java.io.File(library.importedDir, image).writeBytes(png(2400, 1600))
        java.io.File(library.importedDir, diagram).writeBytes(png(300, 200))
        val deckId = createDeck("AnkiWatch IO $nano")
        val model = stockCloze()
        val shapes = "{{c1::image-occlusion:rect:left=.1:top=.1:width=.3:height=.2:oi=1}}" +
            "{{c2::image-occlusion:ellipse:left=.5:top=.5:rx=.1:ry=.1:oi=1}}"
        val noteId = addNote(model, deckId, listOf(shapes, "<img src=\"$image\">") + List(model.fields.size - 2) { "" })
        addNote(model, deckId, listOf("Heart <img src=\"$diagram\"> has {{c1::four}} chambers", "") + List(model.fields.size - 2) { "" })

        helper.setSelectedDeck(deckId)
        val cards = helper.getScheduledCards(deckId, limit = 10)
        assertEquals(3, cards.size)
        val io = cards.filter { it.noteId == noteId }
        assertEquals(2, io.size)
        for (card in io) {
            val o = card.occlusion
            assertNotNull("not an occlusion card: $card", o)
            assertEquals(image, o!!.image)
            assertEquals(card.cardOrd + 1, o.clozeNumber)
            assertEquals(shapes, o.shapes)
            assertTrue(o.asksSomething)
            assertEquals(listOf(image), card.media())
        }
        val cloze = cards.single { it.noteId != noteId }
        assertEquals(listOf(diagram), cloze.media())

        val start = SystemClock.uptimeMillis()
        val media = library.forWatch(cards, Wire.LIVE_MEDIA_BYTES)
        val firstMs = SystemClock.uptimeMillis() - start
        assertEquals(setOf(image, diagram), media.map { it.name }.toSet())
        val (w, h) = size(media.first { it.name == image }.bytes)
        assertEquals(MediaLibrary.MAX_SIDE, w)
        assertEquals(640, h)
        // A second time comes from the prepared copy.
        val again = SystemClock.uptimeMillis()
        assertEquals(media, library.forWatch(cards, Wire.LIVE_MEDIA_BYTES))
        Log.i(TAG, "images: prepared in ${firstMs}ms, again in ${SystemClock.uptimeMillis() - again}ms, ${media.sumOf { it.bytes.size }} bytes")

        val pack = buildOfflinePack(helper, deckId, "IO", media = library)
        assertEquals(setOf(image, diagram), pack.media.map { it.name }.toSet())
        assertEquals(2, pack.cards.count { it.occlusion != null })
        assertEquals(pack, OfflinePackCodec.decode(OfflinePackCodec.encode(pack)))
        // Without a library the download still works, just without images.
        assertTrue(buildOfflinePack(helper, deckId, "IO").media.isEmpty())
    }

    /**
     * Pictures that aren't media files: one written into a card (base64, as some notes made
     * outside Anki have it), one given as a web address. Each gets a file name of its own on
     * the phone and reaches the watch like any other image; the card's text loses the bytes.
     */
    @Test
    fun webAndWrittenInPicturesReachTheWatch() {
        val nano = System.nanoTime()
        val deckId = createDeck("AnkiWatch pictures $nano")
        val bytes = png(400, 300)
        val data = "data:image/png;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.DEFAULT)
        val basic = addNote(stockBasic(), deckId, listOf("National parks <img src=\"$data\">", "Back"))
        val model = stockCloze()
        // Nothing answers at this address: the card comes without the picture, and quickly.
        val cloze = addNote(model, deckId, listOf("Map <img src=\"https://example.invalid/ci-$nano/map.png\"> of {{c1::parks}}", "") +
            List(model.fields.size - 2) { "" })
        helper.setSelectedDeck(deckId)
        val cards = helper.getScheduledCards(deckId, limit = 10)

        val written = cards.single { it.noteId == basic }
        assertFalse("the bytes went into the card's text", written.question.contains("base64"))
        val inline = written.media().single()
        assertTrue(inline, inline.startsWith(ImageSources.INLINE_PREFIX) && inline.endsWith(".png"))
        val library = MediaLibrary(context)
        val sent = library.forWatch(listOf(written), Wire.LIVE_MEDIA_BYTES).single()
        assertEquals(inline, sent.name)
        assertEquals(400 to 300, size(sent.bytes))

        val web = cards.single { it.noteId == cloze }
        val webName = web.media().single()
        assertTrue(webName, ImageSources.isWebName(webName))
        val start = SystemClock.uptimeMillis()
        assertTrue(library.forWatch(listOf(web), Wire.LIVE_MEDIA_BYTES, DataLayerManager.LIVE_DOWNLOAD_MS).isEmpty())
        assertTrue("took ${SystemClock.uptimeMillis() - start}ms", SystemClock.uptimeMillis() - start < DataLayerManager.LIVE_DOWNLOAD_MS + 3_000)
    }

    /** A web picture is downloaded, through redirects; a page that isn't a picture is refused. */
    @Test
    fun webPicturesAreDownloaded() {
        val picture = png(200, 100)
        val server = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val serving = Thread {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (e: java.io.IOException) { break }
                socket.use { s ->
                    val path = s.getInputStream().bufferedReader().readLine().orEmpty().split(' ').getOrElse(1) { "/" }
                    val out = s.getOutputStream()
                    fun reply(head: String, body: ByteArray = ByteArray(0)) {
                        out.write("$head\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(body)
                        out.flush()
                    }
                    when (path) {
                        "/moved" -> reply("HTTP/1.1 302 Found\r\nLocation: /map.png")
                        "/map.png" -> reply("HTTP/1.1 200 OK\r\nContent-Type: image/png", picture)
                        "/login" -> reply("HTTP/1.1 200 OK\r\nContent-Type: text/html", "<html>Sign in</html>".toByteArray())
                        else -> reply("HTTP/1.1 404 Not Found")
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val library = MediaLibrary(context)
            val nano = System.nanoTime()
            fun web(path: String): String {
                val name = "${ImageSources.WEB_PREFIX}ci$nano${path.filter { it.isLetter() }}.png"
                library.cardImages.dir.mkdirs()
                java.io.File(library.cardImages.dir, "$name.url").writeText("http://127.0.0.1:${server.localPort}$path")
                return name
            }
            val moved = web("/moved")
            val file = library.forWatch(moved, System.currentTimeMillis() + 10_000)
            assertNotNull("not downloaded", file)
            assertEquals(200 to 100, size(file!!.bytes))
            // A page that isn't a picture, or a missing one, gives nothing, and isn't asked for again soon.
            for (path in listOf("/login", "/gone")) {
                val name = web(path)
                assertEquals(null, library.forWatch(name, System.currentTimeMillis() + 10_000))
                val again = SystemClock.uptimeMillis()
                assertEquals(null, library.forWatch(name, System.currentTimeMillis() + 10_000))
                assertTrue(SystemClock.uptimeMillis() - again < 500)
            }
            // Out of time: not even tried.
            assertEquals(null, library.forWatch(web("/map.png"), System.currentTimeMillis() - 1))
        } finally {
            server.close()
            serving.join(2_000)
        }
    }

    /**
     * What AnkiDroid writes into a rendered card's HTML for an image, whatever form it takes,
     * reaches the watch as the file's name; and a renamed Image Occlusion Enhanced card,
     * recognised from its template, becomes an occlusion card instead of a bare image.
     */
    @Test
    fun templateCardsKeepTheirImagesAndEnhancedLayoutsAreRecognised() {
        val nano = System.nanoTime()
        val deckId = createDeck("AnkiWatch template images $nano")
        val basic = stockBasic()
        val plain = addNote(basic, deckId, listOf("Heart <img src=\"ci-front-$nano.png\">", "Back <img src=\"ci-back-$nano.jpg\">"))
        val ioe = addNote(basic, deckId, listOf(
            "<div id=\"io-header\">Valves</div><div id=\"io-wrapper\"><div id=\"io-overlay\"><img src=\"m$nano-Q.svg\"></div>" +
                "<div id=\"io-original\"><img src=\"heart$nano.png\"></div></div>",
            "<div id=\"io-extra\">Mitral is left</div>"
        ))
        helper.setSelectedDeck(deckId)
        val cards = helper.getScheduledCards(deckId, limit = 10)
        val first = cards.single { it.noteId == plain }
        Log.i(TAG, "rendered question: ${first.question}")
        assertEquals(listOf("ci-front-$nano.png", "ci-back-$nano.jpg"), first.media())
        val occlusion = cards.single { it.noteId == ioe }
        assertNotNull("not recognised: ${occlusion.question}", occlusion.occlusion)
        assertEquals("heart$nano.png", occlusion.occlusion!!.image)
        assertEquals("m$nano-Q.svg", occlusion.occlusion!!.questionMask)
        assertEquals("", occlusion.question) // never the bare image beside its mask
    }

    /** A phone photo stored sideways with an EXIF turn is sent upright, as Anki shows it. */
    @Test
    fun photosAreTurnedUpright() {
        // 400×200: left half blue, right half see-through; stored with "turn 90° clockwise".
        val file = java.io.File(context.cacheDir, "exif-${System.nanoTime()}.jpg")
        val bitmap = android.graphics.Bitmap.createBitmap(400, 200, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(bitmap).apply {
            drawColor(android.graphics.Color.WHITE)
            drawRect(0f, 0f, 200f, 200f, android.graphics.Paint().apply { color = android.graphics.Color.BLUE })
        }
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it) }
        android.media.ExifInterface(file.path).apply {
            setAttribute(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        val raw = file.readBytes()
        assertEquals(android.media.ExifInterface.ORIENTATION_ROTATE_90, MediaLibrary.orientation(raw))
        val out = MediaLibrary.shrink(raw)!!
        val decoded = android.graphics.BitmapFactory.decodeByteArray(out, 0, out.size)
        assertEquals("turned: width and height swap", 200 to 400, decoded.width to decoded.height)
        // Turned clockwise, the blue left half is now the top half.
        fun blueAt(x: Int, y: Int) = android.graphics.Color.blue(decoded.getPixel(x, y)) > 180 && android.graphics.Color.red(decoded.getPixel(x, y)) < 80
        assertTrue("top is blue", blueAt(100, 100))
        assertFalse("bottom isn't", blueAt(100, 300))
        // And the size an occlusion note's pixels are measured against is the upright one.
        val library = MediaLibrary(context)
        library.importedDir.mkdirs()
        val name = "exif-${System.nanoTime()}.jpg"
        java.io.File(library.importedDir, name).writeBytes(raw)
        assertEquals(200 to 400, library.dimensions(name))
        java.io.File(library.importedDir, name).delete()
    }

    /** An image changed in place, even to the very same size, is prepared again. */
    @Test
    fun anImageChangedInPlaceIsSentAfresh() {
        fun jpeg(color: Int): ByteArray {
            val b = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
            b.eraseColor(color)
            val out = java.io.ByteArrayOutputStream()
            b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
            return out.toByteArray()
        }
        var red = jpeg(android.graphics.Color.RED)
        var green = jpeg(android.graphics.Color.GREEN)
        // Same length: a JPEG decoder ignores bytes after its end marker.
        val size = maxOf(red.size, green.size)
        red = red.copyOf(size)
        green = green.copyOf(size)
        val library = MediaLibrary(context)
        library.importedDir.mkdirs()
        val name = "inplace-${System.nanoTime()}.jpg"
        val file = java.io.File(library.importedDir, name)
        file.writeBytes(red)
        file.setLastModified(1_700_000_000_000)
        fun centre(bytes: ByteArray) = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size).getPixel(32, 32)
        assertTrue(android.graphics.Color.red(centre(library.forWatch(name)!!.bytes)) > 200)
        file.writeBytes(green)
        file.setLastModified(1_700_000_100_000)
        assertTrue("served the old copy", android.graphics.Color.green(centre(library.forWatch(name)!!.bytes)) > 200)
        file.delete()
    }

    /** Shrinking for the watch on Android's own decoders: sizes, transparency, junk, huge. */
    @Test
    fun imagesAreShrunkForTheWatch() {
        val rnd = Random(3)
        repeat(20) {
            val w = rnd.nextInt(1, 3000)
            val h = rnd.nextInt(1, 3000)
            val out = MediaLibrary.shrink(png(w, h))!!
            val (sw, sh) = size(out)
            assertTrue("$w×$h → $sw×$sh", maxOf(sw, sh) <= MediaLibrary.MAX_SIDE)
            if (maxOf(w, h) <= MediaLibrary.MAX_SIDE) assertEquals("$w×$h kept its size", w to h, sw to sh)
            // The shape is kept (within a pixel of rounding).
            assertTrue("$w×$h → $sw×$sh", kotlin.math.abs(sw.toFloat() / sh - w.toFloat() / h) <= maxOf(w.toFloat() / h, 1f) * 0.05f + 1f / minOf(sw, sh))
        }
        for (junk in listOf(ByteArray(0), ByteArray(100) { it.toByte() }, "<svg/>".toByteArray(), png(10, 10).copyOf(30))) {
            assertEquals(null, MediaLibrary.shrink(junk))
        }
        val start = SystemClock.uptimeMillis()
        val huge = MediaLibrary.shrink(png(6000, 4000))!!
        assertEquals(MediaLibrary.MAX_SIDE, size(huge).first)
        Log.i(TAG, "6000×4000 shrunk in ${SystemClock.uptimeMillis() - start}ms to ${huge.size} bytes")
    }

    @Test
    fun queuedGradesGoInOnceAndInTheOrderGiven() {
        val deck = deckWith("AnkiWatch order ${System.nanoTime()}", listOf("x {{c1::one}}", "y {{c1::two}}", "z {{c1::three}}"))
        helper.setSelectedDeck(deck.id)
        val (c1, c2, c3) = helper.getScheduledCards(deck.id, limit = 10)
        val items = listOf(
            queued(c1.noteId, 0, 1, deck.id, seq = 1), // Again …
            queued(c1.noteId, 0, 3, deck.id, seq = 2), // … then Good: the second learning step
            queued(c2.noteId, 0, 4, deck.id, seq = 3), // Easy: graduated
            queued(c3.noteId, 0, Wire.EASE_BURY, deck.id, seq = 4)
        )
        // Delivered backwards: applying Good before Again would leave c1 relearning instead.
        val firstQueue = FakeQueue(items.reversed())
        val first = sync(firstQueue)
        assertEquals(4, first.applied)
        assertEquals(Triple(0, 1, 0), counts(deck))
        val due = helper.getScheduledCards(deck.id, limit = 10)
        assertEquals(listOf(c1.noteId), due.map { it.noteId })
        val afterFirst = dueLabels(deck)
        // The watch is told about all four at once, in one ack.
        assertEquals(1, firstQueue.acks.size)
        assertEquals(names(items), firstQueue.acks.single().toSet())

        // Redelivered (a delete that didn't stick): nothing is applied twice, and the watch
        // is told again, so its copies go too.
        val againQueue = FakeQueue(items)
        val again = sync(againQueue)
        assertEquals(0, again.applied)
        assertEquals(4, again.duplicates)
        assertEquals(afterFirst, dueLabels(deck))
        assertEquals(names(items), againQueue.acks.flatten().toSet())

        // An item without an ease is skipped, not read as Bury; a live answer last gets a reply.
        // Both are done with, so both are acknowledged.
        val broken = queued(c1.noteId, 0, null, deck.id, seq = 10)
        val liveOne = queued(c1.noteId, 0, 3, deck.id, seq = 11, offline = false)
        val fake = FakeQueue(listOf(liveOne, broken))
        val third = sync(fake)
        assertEquals(1, third.malformed)
        assertEquals(1, third.applied)
        assertEquals(c1.noteId, third.replyTo?.noteId)
        assertTrue(fake.items.isEmpty())
        assertEquals(names(listOf(liveOne, broken)), fake.acks.flatten().toSet())
        assertEquals(Triple(0, 0, 0), counts(deck)) // Good on the second step graduated c1

        // Nothing queued: nothing to acknowledge.
        val empty = FakeQueue(emptyList())
        assertEquals(null, runBlocking { AnswerSync(helper, empty, AnswerDedupeStore(context), ExchangeLog(context)).run() })
        assertTrue(empty.acks.isEmpty())
    }

    @Test
    fun answersThatArriveGoInEvenIfTheQueueCantBeListed() {
        val deck = deckWith("AnkiWatch unlisted ${System.nanoTime()}", listOf("q {{c1::one}}", "r {{c1::two}}"))
        helper.setSelectedDeck(deck.id)
        val (a, b) = helper.getScheduledCards(deck.id, limit = 10)
        val broken = object : AnswerQueue {
            val deleted = ArrayList<Uri>()
            val acked = ArrayList<String>()
            override suspend fun pendingAnswers(): List<QueuedAnswer> = throw IllegalStateException("Wearable API unavailable")
            override suspend fun deleteAnswerItem(uri: Uri) {
                check(Wire.answerName(uri.path)!! in acked) { "deleted $uri before acknowledging it" }
                deleted += uri
            }
            override suspend fun acknowledge(names: List<String>) {
                acked += names
            }
        }
        val arrived = listOf(queued(b.noteId, 0, 4, deck.id, seq = 2, offline = false), queued(a.noteId, 0, 4, deck.id, seq = 1))
        val report = runBlocking {
            AnswerSync(helper, broken, AnswerDedupeStore(context), ExchangeLog(context)).run(arrived = arrived)
        }!!
        assertEquals(2, report.applied)
        assertEquals(b.noteId, report.replyTo?.noteId) // the live one came last
        assertEquals(arrived.map { it.first }.reversed(), broken.deleted) // applied in the order given
        assertEquals(names(arrived), broken.acked.toSet())
        assertEquals(Triple(0, 0, 0), counts(deck))
    }

    @Test
    fun aBigOfflineBacklogGoesInQuickly() {
        // Ten decks of twenty new cards, all answered offline and delivered at once.
        val nano = System.nanoTime()
        val decks = (1..10).map { d -> deckWith("AnkiWatch backlog $d $nano", (1..10).map { n -> "d$d n$n {{c1::a}} {{c2::b}}" }) }
        val rnd = Random(3)
        var seq = 0L
        val recorded = ArrayList<QueuedAnswer>()
        for (deck in decks) {
            val pack = buildOfflinePack(helper, deck.id, "Backlog")
            assertEquals(20, pack.cards.size)
            for (card in pack.cards) recorded += queued(card.noteId, card.cardOrd, listOf(3, 4, 4, Wire.EASE_BURY)[rnd.nextInt(4)], deck.id, ++seq)
        }
        val start = SystemClock.uptimeMillis()
        val queue = FakeQueue(recorded.shuffled(rnd))
        val report = sync(queue)
        val perAnswer = (SystemClock.uptimeMillis() - start) / recorded.size
        Log.i(TAG, "backlog: ${recorded.size} offline grades applied in ${perAnswer}ms each: ${report.outcome}")
        assertEquals(200, report.applied)
        assertTrue("${perAnswer}ms per grade", perAnswer < 500)
        for (deck in decks) assertEquals(0, counts(deck).first)
        // All 200 acknowledged, each once, a hundred at a time (each batch before its deletes).
        assertEquals(listOf(100, 100), queue.acks.map { it.size })
        assertEquals(names(recorded), queue.acks.flatten().toSet())
    }

    @Test
    fun gradesStayQueuedUntilTheWatchCanBeTold() {
        val deck = deckWith("AnkiWatch unconfirmed ${System.nanoTime()}", listOf("u {{c1::one}}", "v {{c1::two}}"))
        helper.setSelectedDeck(deck.id)
        val (a, b) = helper.getScheduledCards(deck.id, limit = 10)
        val items = listOf(queued(a.noteId, 0, 4, deck.id, seq = 1), queued(b.noteId, 0, 4, deck.id, seq = 2, offline = false))
        val queue = FakeQueue(items)
        queue.failAcks = true
        val first = sync(queue)
        // In AnkiDroid, but kept queued (and no next card sent) while the watch can't be told.
        assertEquals(2, first.applied)
        assertEquals(2, first.unconfirmed)
        assertEquals(null, first.replyTo)
        assertEquals(2, queue.items.size)
        assertEquals(Triple(0, 0, 0), counts(deck))

        queue.failAcks = false
        val second = sync(queue)
        assertEquals(0, second.applied) // not twice
        assertEquals(2, second.duplicates)
        assertEquals(0, second.unconfirmed)
        assertEquals(b.noteId, second.replyTo?.noteId)
        assertTrue(queue.items.isEmpty())
        assertEquals(names(items), queue.acks.flatten().toSet())
    }
}
