package com.ankiwatch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Clozes on several cards (`{{c1,3::answer}}`, as Anki writes them), image addresses, renamed
 * Image Occlusion Enhanced types and masks that hide nothing. Scales with
 * -Dstress.iterations=N.
 */
class ClozeNumbersTest {

    private val iterations = (System.getProperty("stress.iterations") ?: "2500").toInt()

    private fun question(html: String, card: Int) = CardRenderer.render(html, RenderOptions(activeOrd = card)).plainText()
    private fun answer(html: String, card: Int) = CardRenderer.render(html, RenderOptions(activeOrd = card, showAnswer = true)).plainText()

    @Test
    fun aClozeOnSeveralCardsIsAskedOnEach() {
        val html = "Punishment: {{c1,3::seven years::term}} and {{c2::fine::money}}."
        assertEquals(listOf(1, 2, 3), ClozeParser.parse(html).clozeNumbers())
        for (card in listOf(1, 3)) {
            assertEquals("Punishment: [term] and [money].", question(html, card))
            assertTrue(answer(html, card).contains("seven years"))
        }
        // On card 2 it is a sibling: covered, not asked.
        assertEquals("Punishment: [term] and [money].", question(html, 2))
        assertFalse(answer(html, 2).contains("seven years"))
    }

    @Test
    fun oddNumberListsAreReadAsAnkiReadsThem() {
        assertEquals(listOf(1, 3), ClozeParser.clozeNumbers("3,1,3"))
        assertEquals(listOf(1, 2), ClozeParser.clozeNumbers("1,,2"))
        assertEquals(listOf(2), ClozeParser.clozeNumbers("0,2"))
        assertEquals(emptyList<Int>(), ClozeParser.clozeNumbers(","))
        assertEquals(emptyList<Int>(), ClozeParser.clozeNumbers("99999999999"))
        // Not a cloze at all: shown as the text it is.
        assertEquals("{{c,::x}}", question("{{c,::x}}", 1))
        assertEquals("{{c0::x}}", question("{{c0::x}}", 1))
        // The planner still finds the field.
        val plan = NotePlanner.plan(null, listOf("Front", "Text"), listOf("front", "{{c2,3::x}}"), 2)
        assertTrue(plan is NotePlanner.Plan.Cloze)
        assertEquals("Text", (plan as NotePlanner.Plan.Cloze).contentField)
    }

    /** Random notes of single and multi-card clozes, some nested: an asked answer never shows on its question side. */
    @Test
    fun randomMultiCardClozesNeverShowTheirAnswer() {
        val rnd = Random(17)
        repeat(iterations) { run ->
            val owners = HashMap<String, Set<Int>>()
            var n = 0
            val sb = StringBuilder()
            fun piece(depth: Int) {
                repeat(rnd.nextInt(1, 4)) {
                    if (depth < 2 && rnd.nextInt(3) != 0) {
                        val ords = List(rnd.nextInt(1, 4)) { rnd.nextInt(1, 6) }.toSet()
                        val token = "ans${n++}x"
                        owners[token] = ords
                        sb.append("{{c${ords.joinToString(",")}::$token ")
                        if (rnd.nextBoolean()) piece(depth + 1)
                        if (rnd.nextInt(4) == 0) sb.append("::hint${n}")
                        sb.append("}} ")
                    } else sb.append("word${rnd.nextInt(50)} ")
                }
            }
            piece(0)
            val html = sb.toString()
            for (card in 1..5) {
                val q = question(html, card)
                val a = answer(html, card)
                for ((token, ords) in owners) {
                    if (card in ords) {
                        assertFalse("run $run card $card shows $token: $html → $q", q.contains(token))
                        assertTrue("run $run card $card answer lacks $token: $html → $a", a.contains(token))
                    }
                }
            }
        }
    }

    // ── Image addresses ──────────────────────────────────────────────────────────────────

    @Test
    fun localAddressesNameTheirFile() {
        assertEquals("a.png", MediaName.fromSrc("a.png"))
        assertEquals("a.png", MediaName.fromSrc("file:///storage/emulated/0/AnkiDroid/collection.media/a.png"))
        assertEquals("my%20a.png", MediaName.fromSrc("http://127.0.0.1:8765/my%20a.png"))
        assertEquals("b.jpg", MediaName.fromSrc("http://localhost/b.jpg?x=1#y"))
        assertEquals("c.png", MediaName.fromSrc("https://[::1]:9/sub/c.png"))
        for (no in listOf("https://example.org/a.png", "http://127.0.0.2/a.png", "http://127.0.0.1.evil.com/a.png", "data:image/png;base64,AA", "file:///", "http://localhost/", "ftp://localhost/a.png")) {
            assertNull(no, MediaName.fromSrc(no))
        }
        // The sanitizer and the renderer agree on them.
        val html = """<img src="file:///x/collection.media/heart.png"> and <img src="http://127.0.0.1:1/lung.png">"""
        assertEquals("""<img src="heart.png"> and <img src="lung.png">""", HtmlSanitizer.forWatch(html))
        assertEquals(listOf("heart.png", "lung.png"), CardRenderer.render(html, RenderOptions()).blocks.mapNotNull { it.image })
        assertEquals(listOf("heart.png", "lung.png"), MediaName.images(html))
    }

    // ── Renamed Image Occlusion Enhanced types ───────────────────────────────────────────

    private val ioeQuestion = """<div id="io-header">Heart <b>valves</b></div>
        <div id="io-wrapper"><div id="io-overlay"><img src="abc-1-Q.svg"></div><div id="io-original"><img src="heart.jpg"></div></div>
        <div id="io-footer">from Gray's</div>"""
    private val ioeAnswer = """<div id="io-header">Heart <b>valves</b></div>
        <div id="io-wrapper"><div id="io-overlay"><img src="abc-1-A.svg"></div><div id="io-original"><img src="heart.jpg"></div></div>
        <div id="io-footer">from Gray's</div><div id="io-extra-wrapper"><div id="io-extra"><div class="io-field">Mitral <div>is left</div></div></div></div>"""

    @Test
    fun aRenamedEnhancedTypeIsFoundFromItsTemplate() {
        val card = IoeTemplate.detect(ioeQuestion, ioeAnswer)!!
        assertEquals("heart.jpg", card.image)
        assertEquals("abc-1-Q.svg", card.questionMask)
        assertEquals("abc-1-A.svg", card.answerMask)
        assertEquals("Heart <b>valves</b>", card.header)
        assertEquals(listOf("Footer", "Notes"), card.extras.map { it.first })
        assertTrue(card.extras[1].second.contains("is left</div></div>"))
        // Not that layout, or a mask that isn't SVG: nothing found.
        assertNull(IoeTemplate.detect("<img src=a.png>", ""))
        assertNull(IoeTemplate.detect(ioeQuestion.replace("abc-1-Q.svg", "abc-1-Q.png"), ioeAnswer))
        assertNull(IoeTemplate.detect(ioeQuestion.replace("io-original", "io-other"), ioeAnswer))
        // Unclosed elements read to the end; nothing throws on junk.
        assertEquals(" x <b>y", IoeTemplate.innerHtml("<div id=a> x <b>y", "a"))
        for (junk in listOf("", "<", "<div id=io-overlay>", "<div id=io-overlay/><div id=io-original><img src=a.png>")) IoeTemplate.detect(junk, junk)
    }

    @Test
    fun aMaskThatHidesNothingAsksNothing() {
        val faint = Svg.parse("""<svg width="10" height="10"><rect width="5" height="5" fill="red" fill-opacity="0.3"/><line x1="0" y1="0" x2="9" y2="9" stroke="black"/></svg>""")!!
        assertFalse(faint.coversSomething())
        assertTrue(Svg.parse("""<svg width="10" height="10"><rect width="5" height="5" fill="#FF7E7E"/></svg>""")!!.coversSomething())
    }
}
