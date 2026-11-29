package com.ankiwatch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotePlannerTest {

    private fun cloze(plan: NotePlanner.Plan) = plan as NotePlanner.Plan.Cloze

    @Test
    fun enhancedClozeLawNoteType() {
        val plan = cloze(
            NotePlanner.plan(
                NotePlanner.MODEL_TYPE_CLOZE,
                listOf("Content", "Note", "Extra"),
                listOf("{{c1::a}} {{c2::b}}", "plain words", "<br>"),
                cardOrd = 1
            )
        )
        assertEquals("Content", plan.contentField)
        assertEquals(2, plan.clozeNumber)
        assertEquals(listOf("Note" to "plain words"), plan.extras) // blank Extra dropped
    }

    @Test
    fun enhancedCloze21v2WithMnemonics() {
        val plan = cloze(
            NotePlanner.plan(
                NotePlanner.MODEL_TYPE_CLOZE,
                listOf("Content", "Note", "Mnemonics", "Extra"),
                listOf("{{c1::a}}", "", "hook", "&nbsp;"),
                cardOrd = 0
            )
        )
        assertEquals(listOf("Mnemonics" to "hook"), plan.extras)
    }

    @Test
    fun stockClozeUsesTextAndBackExtra() {
        val plan = cloze(NotePlanner.plan(1, listOf("Text", "Back Extra"), listOf("{{c1::x}}", "more"), 0))
        assertEquals("Text", plan.contentField)
        assertEquals(listOf("Back Extra" to "more"), plan.extras)
    }

    @Test
    fun basicNoteIsText() {
        assertTrue(NotePlanner.plan(0, listOf("Front", "Back"), listOf("q", "a"), 0) is NotePlanner.Plan.Text)
        // Even if a basic field happens to contain cloze syntax.
        assertTrue(NotePlanner.plan(0, listOf("Front", "Back"), listOf("{{c1::q}}", "a"), 0) is NotePlanner.Plan.Text)
    }

    @Test
    fun unknownTypeFallsBackToContentSniffing() {
        assertTrue(NotePlanner.plan(null, listOf("Front"), listOf("{{c1::q}}"), 0) is NotePlanner.Plan.Cloze)
        assertTrue(NotePlanner.plan(null, listOf("Front"), listOf("q"), 0) is NotePlanner.Plan.Text)
    }

    @Test
    fun oddFieldNamesPickTheFieldWithTheTestedCloze() {
        val plan = cloze(NotePlanner.plan(1, listOf("Header", "Body"), listOf("{{c1::h}}", "{{c2::b}}"), 1))
        assertEquals("Body", plan.contentField)
    }

    @Test
    fun imageOcclusionIsDrawnOnTheWatch() {
        // AnkiDroid's stock Image Occlusion type, as listed by its provider.
        val plan = NotePlanner.plan(
            NotePlanner.MODEL_TYPE_CLOZE,
            listOf("Occlusion", "Image", "Header", "Back Extra", "Comments"),
            listOf(
                "{{c1::image-occlusion:rect:left=.1:top=.2:width=.3:height=.1:oi=1}}",
                "<img src=\"diagram.png\">", "Organs", "", "Seen in lab 3"
            ),
            cardOrd = 0
        )
        assertEquals(
            NotePlanner.Plan.Occlusion(OcclusionCard("diagram.png", "{{c1::image-occlusion:rect:left=.1:top=.2:width=.3:height=.1:oi=1}}", 1, null, null, "Organs", listOf("Comments" to "Seen in lab 3"))),
            plan
        )
    }

    @Test
    fun imageOcclusionWithoutItsImageKeepsItsTemplate() {
        val plan = NotePlanner.plan(
            NotePlanner.MODEL_TYPE_CLOZE,
            listOf("Occlusion", "Image", "Header"),
            listOf("{{c1::image-occlusion:rect:left=.1:top=.2:width=.3:height=.1:oi=1}}", "", "Organs"),
            cardOrd = 0
        )
        assertTrue(plan is NotePlanner.Plan.Text)
    }

    @Test
    fun imageOcclusionEnhancedUsesItsMasks() {
        // The add-on's note type: a standard type with masks as SVG files.
        val names = listOf("ID (hidden)", "Header", "Image", "Question Mask", "Footer", "Remarks", "Sources", "Extra 1", "Extra 2", "Answer Mask", "Original Mask")
        val values = listOf(
            "abc-1", "Heart", "<img src=\"heart.jpg\" />", "<img src=\"abc-1-Q.svg\" />", "", "Remember the valves", "", "", "",
            "<img src=\"abc-1-A.svg\" />", "<img src=\"abc-O.svg\" />"
        )
        assertEquals(
            NotePlanner.Plan.Occlusion(OcclusionCard("heart.jpg", "", 0, "abc-1-Q.svg", "abc-1-A.svg", "Heart", listOf("Remarks" to "Remember the valves"))),
            NotePlanner.plan(NotePlanner.MODEL_TYPE_STANDARD, names, values, 0)
        )
        // Masks that aren't SVG files, or no image: the template.
        assertTrue(NotePlanner.plan(0, names, values.toMutableList().also { it[2] = "" }, 0) is NotePlanner.Plan.Text)
        assertTrue(NotePlanner.plan(0, names, values.toMutableList().also { it[3] = "<img src=x.png>"; it[9] = "" }, 0) is NotePlanner.Plan.Text)
    }

    @Test
    fun clozeTypeWithoutAnyClozeIsText() {
        assertTrue(NotePlanner.plan(1, listOf("Content"), listOf("no clozes"), 0) is NotePlanner.Plan.Text)
    }

    @Test
    fun mismatchedFieldCountsAreTolerated() {
        assertTrue(NotePlanner.plan(1, listOf("Content", "Note"), listOf("{{c1::x}}"), 0) is NotePlanner.Plan.Cloze)
        assertTrue(NotePlanner.plan(1, emptyList(), emptyList(), 0) is NotePlanner.Plan.Text)
        assertTrue(NotePlanner.plan(1, listOf("Content"), listOf("{{c1::x}}"), -1) is NotePlanner.Plan.Text)
    }

    @Test
    fun splitFields() {
        assertEquals(listOf("a", "", "b"), NotePlanner.splitFields("a\u001f\u001fb"))
        assertEquals(emptyList<String>(), NotePlanner.splitFields(null))
    }
}

class BoundedOrderedSetTest {

    @Test
    fun evictsOldestFirst() {
        val set = BoundedOrderedSet(3)
        listOf("a", "b", "c", "d").forEach(set::add)
        assertEquals(listOf("b", "c", "d"), set.toList())
        assertFalse("a" in set)
    }

    @Test
    fun reAddMakesNewest() {
        val set = BoundedOrderedSet(3)
        listOf("a", "b", "c").forEach(set::add)
        set.add("a")
        set.add("d")
        assertEquals(listOf("c", "a", "d"), set.toList())
    }

    @Test
    fun roundTripKeepsOrder() {
        val set = BoundedOrderedSet(200)
        val ids = (1..250).map { "uuid-$it" }
        ids.forEach(set::add)
        val restored = BoundedOrderedSet.deserialize(200, set.serialize())
        assertEquals(ids.takeLast(200), restored.toList())
        // The most recent answer is always remembered — the one a redelivery would repeat.
        assertTrue("uuid-250" in restored)
        assertFalse("uuid-50" in restored)
    }

    @Test
    fun ignoresUnstorableValues() {
        val set = BoundedOrderedSet(5)
        set.add("")
        set.add("a\nb")
        assertEquals(0, set.size)
        assertEquals(0, BoundedOrderedSet.deserialize(5, null).size)
        assertEquals(listOf("x"), BoundedOrderedSet.deserialize(5, "\n\nx\n").toList())
    }
}

class EntitiesTest {

    @Test
    fun namedNumericAndWindows1252() {
        assertEquals("§ – — … ‘’ “” ⇒ ≤ ✓", Entities.decode("&sect; &ndash; &mdash; &hellip; &lsquo;&rsquo; &ldquo;&rdquo; &rArr; &le; &check;"))
        assertEquals("A A –", Entities.decode("&#65; &#x41; &#150;"))
    }

    @Test
    fun malformedIsLeftAlone() {
        assertEquals("&nosuch; & &; &#; &#xZZ; &amp", Entities.decode("&nosuch; & &; &#; &#xZZ; &amp"))
    }

    @Test
    fun invalidCodePointsBecomeReplacementChar() {
        assertEquals("���", Entities.decode("&#0;&#xD800;&#x110000;"))
    }
}

class PayloadBudgetTest {

    private fun card(contentBytes: Int) = PayloadBudget.CardText("", "", "a ".repeat(contentBytes / 2), emptyList())

    @Test
    fun countsCardsThatFit() {
        val cards = listOf(card(40_000), card(40_000), card(40_000))
        assertEquals(2, PayloadBudget.cardsThatFit(cards))
        assertEquals(1, PayloadBudget.cardsThatFit(listOf(card(200_000), card(10))))
        assertEquals(0, PayloadBudget.cardsThatFit(emptyList()))
    }

    @Test
    fun shrinkPrefersDroppingExtras() {
        val big = PayloadBudget.CardText("", "", "x ".repeat(20_000), listOf("Note" to "n ".repeat(60_000)))
        val shrunk = PayloadBudget.shrink(big)
        assertTrue(shrunk.byteSize() <= PayloadBudget.MAX_BYTES)
        assertEquals(big.content, shrunk.content)
    }

    @Test
    fun smallDeckListIsSentWhole() {
        val names = listOf("Law", "Law::BNS", "Law::BNS::Chapter III - General Exceptions")
        assertEquals(listOf(0, 1, 2), PayloadBudget.decksThatFit(names, listOf(true, false, true)))
    }

    @Test
    fun hugeDeckListKeepsDueDecksFirstInOrder() {
        // 3,000 long subdeck names: well over the DataItem limit.
        val names = (0 until 3_000).map { "UPSC::ANTHRO+::Paper ${it % 2 + 1}::Unit ${it / 10}::Topic $it — " + "x".repeat(60) }
        val hasDue = names.indices.map { it % 3 == 0 }
        val kept = PayloadBudget.decksThatFit(names, hasDue)
        val bytes = kept.sumOf { PayloadBudget.DECK_OVERHEAD_BYTES + PayloadBudget.utf8Length(names[it]) }
        assertTrue("kept $bytes bytes", bytes <= PayloadBudget.MAX_BYTES)
        assertTrue(kept.isNotEmpty())
        assertEquals(kept.sorted(), kept) // original order
        // Every due deck that fits is kept before any deck with nothing due.
        val keptDue = kept.count { hasDue[it] }
        val allDue = hasDue.count { it }
        val keptIdle = kept.size - keptDue
        assertTrue("dropped due decks while keeping idle ones", keptIdle == 0 || keptDue == allDue)
    }

    @Test
    fun aSingleOversizedNameDoesNotStopTheRest() {
        val names = listOf("x".repeat(200_000), "Law", "Anthro")
        assertEquals(listOf(1, 2), PayloadBudget.decksThatFit(names, listOf(true, true, true)))
    }

    @Test
    fun utf8Length() {
        assertEquals(1, PayloadBudget.utf8Length("a"))
        assertEquals(2, PayloadBudget.utf8Length("§"))
        assertEquals(3, PayloadBudget.utf8Length("दं".substring(0, 1)))
        assertEquals(4, PayloadBudget.utf8Length("😀"))
    }

    @Test
    fun truncateNeverSplitsSurrogatesOrTags() {
        val html = "😀 <b>bold</b> " + "😀".repeat(50)
        for (limit in 0..150) {
            val cut = SafeTruncate.truncate(html, limit)
            assertTrue(PayloadBudget.utf8Length(cut) <= limit || cut.isEmpty())
            val body = cut.removeSuffix(PayloadBudget.TRUNCATION_NOTE)
            assertFalse(body.isNotEmpty() && Character.isHighSurrogate(body.last()))
            assertEquals(body.count { it == '<' }, body.count { it == '>' })
        }
    }
}
