package com.ankiwatch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardRendererTest {

    private fun render(html: String, ord: Int = 0, answer: Boolean = false, toggled: Set<Int> = emptySet()) =
        CardRenderer.render(html, RenderOptions(activeOrd = ord, showAnswer = answer, toggled = toggled))

    private fun RenderedField.text() = plainText()

    // ── Basic cloze behaviour ────────────────────────────────────────────────────────────

    @Test
    fun genuineClozeShowsHintOnFrontAndAnswerOnBack() {
        val html = "Punishment: {{c1::seven years::term}} and {{c2::fine::money}}."
        assertEquals("Punishment: [term] and [money].", render(html, ord = 1).text())
        assertEquals("Punishment: seven years and [money].", render(html, ord = 1, answer = true).text())
    }

    @Test
    fun missingHintShowsEllipsis() {
        assertEquals("a […] b", render("a {{c1::x}} b", ord = 1).text())
        assertEquals("a […] b", render("a {{c1::x::   }} b", ord = 1).text())
    }

    @Test
    fun pseudoClozeTapToReveal() {
        val html = "{{c1::one::h1}} {{c2::two::h2}}"
        assertEquals("[h1] [h2]", render(html, ord = 1).text())
        // Ids are document order: c1 → 0, c2 → 1.
        assertEquals("[h1] two", render(html, ord = 1, toggled = setOf(1)).text())
    }

    @Test
    fun genuineCanBePeekedOnFrontAndHiddenOnBack() {
        val html = "{{c1::one}} {{c1::uno}}"
        assertEquals("one […]", render(html, ord = 1, toggled = setOf(0)).text())
        assertEquals("[…] uno", render(html, ord = 1, answer = true, toggled = setOf(0)).text())
    }

    @Test
    fun anchorIsAlwaysVisibleOnSiblingCardsButTestedOnItsOwn() {
        val html = "{{c1::#Anchor statement::which act?}} then {{c2::detail::d}}"
        assertEquals("Anchor statement then [d]", render(html, ord = 2).text())
        assertEquals("[which act?] then [d]", render(html, ord = 1).text())
        assertEquals("Anchor statement then [d]", render(html, ord = 1, answer = true).text())
        val anchorRun = render(html, ord = 2).blocks[0].runs.first { it.cloze != null }
        assertEquals(ClozeState.CONTEXT, anchorRun.cloze!!.state)
        assertFalse(anchorRun.cloze!!.toggleable)
    }

    @Test
    fun pseudoWrappingTheTestedClozeStaysOpen() {
        val html = "{{c1::outer {{c2::inner::ih}} tail::oh}}"
        assertEquals("outer [ih] tail", render(html, ord = 2).text())
        assertEquals("outer inner tail", render(html, ord = 2, answer = true).text())
        assertEquals("[oh]", render(html, ord = 1).text())
    }

    @Test
    fun coveredClozeDropsItsTagsLikeTheTemplate() {
        // The template replaces the whole span, so the </li><li> inside a covered cloze vanishes.
        val html = "<ul><li>a {{c1::b</li><li>c}} d</li></ul>"
        assertEquals("• a […] d", render(html, ord = 1).text())
        val shown = render(html, ord = 1, answer = true).text()
        assertTrue(shown, shown.contains("b"))
        assertTrue(shown, shown.contains("c"))
    }

    @Test
    fun genuineBlocksAreMarked() {
        val r = render("<p>{{c1::a}}</p><p>plain</p><p>x {{c2::b}}</p>", ord = 2)
        assertEquals(listOf(false, false, true), r.blocks.map { it.containsGenuine })
        assertEquals(2, r.firstGenuineBlock())
    }

    // ── The real layouts ─────────────────────────────────────────────────────────────────

    @Test
    fun lawSectionFront() {
        val r = render(Fixtures.LAW_SECTION, ord = 3)
        val text = r.text()
        assertTrue(text, text.startsWith("Act §999 — Example offence"))
        assertTrue(text, text.contains("A person commits the example offence")) // # anchor shown
        assertTrue(text, text.contains("1. First limb: [first mode]"))
        assertTrue(text, text.contains("2. Second limb: [second mode]; [condition]"))
        assertTrue(text, text.contains("3. Third limb: [third mode]"))
        assertTrue(text, text.contains("[punishment]"))
        for ((ord, secrets) in Fixtures.LAW_SECRETS) for (s in secrets) {
            assertFalse("c$ord secret '$s' leaked:\n$text", text.contains(s))
        }
    }

    @Test
    fun lawSectionBackRevealsOnlyTheTestedCloze() {
        val text = render(Fixtures.LAW_SECTION, ord = 3, answer = true).text()
        assertTrue(text.contains("by agreeing with others and acting on it"))
        assertTrue(text.contains("an act in pursuance must follow"))
        assertFalse(text.contains("persuading"))
        assertFalse(text.contains("seven years"))
    }

    @Test
    fun lawSectionHeadingsAndAccents() {
        val r = render(Fixtures.LAW_SECTION, ord = 5)
        val heading = r.blocks.first()
        assertEquals(BlockKind.HEADING, heading.kind)
        assertEquals(Accent.BLUE, heading.accent)
        val punishment = r.blocks.first { it.text == "Punishment" }
        assertEquals(BlockKind.SUBHEADING, punishment.kind)
        assertEquals(Accent.RED, punishment.accent)
        val proviso = r.blocks.first { it.text == "Proviso" }
        assertEquals(Accent.YELLOW, proviso.accent)
        assertTrue(r.blocks.first { it.text.contains("A person commits") }.boxed)
    }

    @Test
    fun lawFocusShowsHeadingColumnTitleAndClozeBlock() {
        val r = render(Fixtures.LAW_SECTION, ord = 5)
        val focus = r.focusIndices()!!.map { r.blocks[it].text }
        assertEquals(listOf("Act §999 — Example offence", "Punishment", "[punishment]"), focus)
    }

    @Test
    fun anthroFocusShowsParentListItem() {
        val r = render(Fixtures.ANTHRO_SKELETON, ord = 4)
        val focus = r.focusIndices()!!.map { b -> r.blocks[b].let { (it.label?.plus(" ") ?: "") + it.text } }
        assertEquals(listOf("Theories of the origin of the institution", "2. Occupational theory", "2. Critique: […]"), focus)
    }

    @Test
    fun anthroNestedListDepthsAndLabels() {
        val r = render(Fixtures.ANTHRO_SKELETON, ord = 1)
        val items = r.blocks.filter { it.label != null }.map { Triple(it.depth, it.label, it.text) }
        assertEquals(
            listOf(
                Triple(0, "1.", "Racial theory"),
                Triple(1, "1.", "[…] — stated in […]"),
                Triple(1, "2.", "Evidence: […]"),
                Triple(0, "2.", "Occupational theory"),
                Triple(1, "1.", "[…] argued […]"),
                Triple(1, "2.", "Critique: […]")
            ),
            items
        )
    }

    @Test
    fun focusIsNullWithoutTestedCloze() {
        assertNull(render("<p>a</p><p>{{c2::b}}</p>", ord = 1).focusIndices())
        assertNull(render("plain text").focusIndices())
    }

    // ── HTML handling ────────────────────────────────────────────────────────────────────

    @Test
    fun inlineStyles() {
        val r = render("<b>B</b><i>I</i><u>U</u><s>S</s>x<sup>2</sup><code>c</code><span style=\"font-weight: 700\">W</span>")
        val styles = r.blocks.single().runs.associate { it.text to it.style }
        assertEquals(Style.BOLD, styles["B"])
        assertEquals(Style.ITALIC, styles["I"])
        assertEquals(Style.UNDERLINE, styles["U"])
        assertEquals(Style.STRIKE, styles["S"])
        assertEquals(Style.SUPERSCRIPT, styles["2"])
        assertEquals(Style.CODE, styles["c"])
        assertEquals(Style.BOLD, styles["W"])
    }

    @Test
    fun hiddenElementsAreSkipped() {
        val html = "a<span style=\"display: none\">SECRET</span>b<div hidden>SECRET</div>c" +
            "<span style='visibility:hidden'>SECRET</span>d"
        // The hidden <div> is a block, so "c" starts a new line; the hidden <span> is inline.
        assertEquals("ab\ncd", render(html).text())
    }

    @Test
    fun enhancedClozeTemplateQuestionDoesNotLeak() {
        // What AnkiDroid's rendered question looks like for the Enhanced Cloze template.
        val q = """<style>.card{}</style><div id="card-body"><span id="enhanced-clozes"></span>
            <div id="note" class="content" style="display:none">NOTE-SECRET</div></div>
            <span id="enhanced-cloze-content" style="display:none">{{c1::RAW-SECRET::h}}</span>
            <span style="display:none;" id="edit-clozes">CLOZE-SECRET</span>
            <script>var x = 1</script>"""
        val text = render(q).text()
        assertFalse(text, text.contains("SECRET"))
    }

    @Test
    fun brAndParagraphsMakeBlocks() {
        assertEquals("line one\nline two\npara", render("line one<br>line two<p>para</p>").text())
    }

    @Test
    fun whitespaceCollapses() {
        assertEquals("a b c", render("  a \n\t b   <b> c </b>  ").text())
    }

    @Test
    fun orderedListTypesAndStart() {
        val r = render("<ol type=\"a\" start=\"3\"><li>x</li><li>y</li></ol><ol type=\"I\"><li>z</li><li value=\"9\">w</li></ol>")
        assertEquals(listOf("c.", "d.", "I.", "IX."), r.blocks.map { it.label })
    }

    @Test
    fun unclosedListItemsCloseEachOther() {
        val r = render("<ul><li>a<li>b<li>c</ul>")
        assertEquals(listOf("a", "b", "c"), r.blocks.map { it.text })
        assertTrue(r.blocks.all { it.context.isEmpty() })
    }

    @Test
    fun continuationLinesInsideListItem() {
        val r = render("<ol><li>head<br>more {{c1::x}}</li></ol>", ord = 1)
        assertEquals("1.", r.blocks[0].label)
        assertTrue(r.blocks[1].continuation)
        assertEquals(listOf(0), r.blocks[1].context)
        assertEquals(listOf(0, 1), r.focusIndices())
    }

    // ── Tables ───────────────────────────────────────────────────────────────────────────

    @Test
    fun aTableWithoutTitlesIsLaidOutRowByRowOneCellPerLine() {
        val r = render("<table><tr><td>a</td><td>b</td></tr><tr><td>c</td><td>d</td></tr></table>")
        assertEquals("a\nb\nc\nd", r.text())
        assertEquals(listOf(true, false, true, false), r.blocks.map { it.rowStart })
        assertTrue(r.blocks.all { it.label == null })
    }

    private val reserves = "<b>Tiger reserves</b>" +
        "<table><tr><th>S.No.</th><th>Tiger Reserve</th><th>State</th><th>Year</th></tr>" +
        "<tr><td>40</td><td>Biligiri Ranganatha Temple</td><td>{{c1::Karnataka::state}}</td><td>{{c2::2010}}</td></tr>" +
        "<tr><td>41</td><td>Kawal</td><td>{{c3::Telangana}}</td><td>2012</td></tr></table>after"

    @Test
    fun eachCellIsLabelledWithItsColumnTitle() {
        val r = render(reserves, ord = 1)
        assertEquals(
            "Tiger reserves\nS.No.: 40\nTiger Reserve: Biligiri Ranganatha Temple\nState: [state]\nYear: […]\n" +
                "S.No.: 41\nTiger Reserve: Kawal\nState: […]\nYear: 2012\nafter",
            r.text()
        )
        // The title row itself isn't shown; each row begins under a line.
        assertEquals(listOf(1, 5), r.blocks.filter { it.rowStart }.map { it.index })
        assertEquals(r.blocks.indices.toList(), r.blocks.map { it.index })
    }

    @Test
    fun focusModeShowsTheWholeRowOfTheTestedCloze() {
        // The bold line above is the table's title, then the row holding c1: nothing of row 41.
        assertEquals(listOf(0, 1, 2, 3, 4), render(reserves, ord = 1).focusIndices())
        assertEquals(listOf(0, 5, 6, 7, 8), render(reserves, ord = 3).focusIndices())
    }

    @Test
    fun aPlainFirstRowIsTakenAsTitlesOnlyOverRowsWithClozes() {
        val plain = "<table><tr><td>Act</td><td>Year</td></tr><tr><td>NDPS</td><td>1985</td></tr></table>"
        assertEquals("Act\nYear\nNDPS\n1985", render(plain).text())
        val tested = "<table><tr><td>Act</td><td>Year</td></tr><tr><td>NDPS</td><td>{{c1::1985}}</td></tr></table>"
        assertEquals("Act: NDPS\nYear: […]", render(tested, ord = 1).text())
        assertEquals("Act: NDPS\nYear: 1985", render(tested, ord = 1, answer = true).text())
    }

    @Test
    fun aFirstRowWithAClozeOrAnImageIsNotTitles() {
        val cloze = "<table><tr><th>{{c1::Act}}</th><th>Year</th></tr><tr><td>NDPS</td><td>1985</td></tr></table>"
        assertEquals("[…]\nYear\nNDPS\n1985", render(cloze, ord = 1).text())
        val image = "<table><tr><th><img src=\"a.png\"></th><th>Year</th></tr><tr><td>NDPS</td><td>1985</td></tr></table>"
        assertEquals("[image]\nYear\nNDPS\n1985", render(image).text())
    }

    @Test
    fun aTableInsideAnAlwaysOpenClozeKeepsItsTitles() {
        val html = "{{c2::#<table><tr><th>Act</th><th>Year</th></tr><tr><td>NDPS</td><td>{{c1::1985}}</td></tr></table>}}"
        assertEquals("Act: NDPS\nYear: […]", render(html, ord = 1).text())
    }

    @Test
    fun aTitleOverColumnsNoRowReachesKeepsTheTableAsItIs() {
        // The second title spans columns 2–3, but the rows below have only two cells: its
        // text would label nothing, so nothing is taken as titles and nothing is lost.
        val html = "<table><tr><td colspan=\"2\">Name</td><td colspan=\"2\">{{c2::#Kept}} too</td></tr>" +
            "<tr><td>a</td><td>{{c1::b}}</td></tr></table>"
        val text = render(html, ord = 1).text()
        assertTrue(text, text.contains("Kept too"))
        assertEquals("Name\nKept too\na\n[…]", text)
    }

    @Test
    fun aTitleOverOnlyEmptyCellsKeepsTheTableAsItIs() {
        // "Year" would label nothing (its cells are empty): taken out, its text would be lost.
        val html = "<table><tr><th>Act</th><th>Year</th></tr><tr><td>NDPS</td><td> </td></tr><tr><td>{{c1::BNS}}</td><td></td></tr></table>"
        assertEquals("Act\nYear\nNDPS\n[…]", render(html, ord = 1).text())
    }

    @Test
    fun aLongPlainFirstRowIsContentNotTitles() {
        // Plain text over rows with clozes, but too long to be a title: cut short, its end
        // (an open anchor here) would be lost.
        val long = "Caste and tribe in India, as described by Ghurye, with {{c2::#the anchor}} at the end"
        val html = "<table><tr><td>$long</td><td>Notes</td></tr><tr><td>a</td><td>{{c1::b}}</td></tr></table>"
        val text = render(html, ord = 1).text()
        assertTrue(text, text.contains("the anchor at the end"))
        // A marked title row may be shortened: its text is titles, not answers.
        val marked = "<table><tr><th>Area of the core or critical tiger habitat in square kilometres</th><th>Name</th></tr>" +
            "<tr><td>{{c1::574}}</td><td>Kawal</td></tr></table>"
        assertTrue(render(marked, ord = 1).blocks[0].label!!.endsWith("…:"))
    }

    @Test
    fun aTableOfOnlyTitlesIsShownAsItIs() {
        assertEquals("Act\nYear", render("<table><tr><th>Act</th><th>Year</th></tr></table>").text())
    }

    @Test
    fun spansKeepCellsUnderTheirOwnColumn() {
        val html = "<table><thead><tr><td>Offence</td><td>Section</td><td>Punishment</td></tr></thead>" +
            "<tr><td rowspan=\"2\">Theft</td><td>303</td><td>3 years</td></tr>" +
            "<tr><td>304</td><td>{{c1::5 years}}</td></tr>" +
            "<tr><td colspan=\"2\">Robbery 309</td><td>10 years</td></tr></table>"
        assertEquals(
            "Offence: Theft\nSection: 303\nPunishment: 3 years\nSection: 304\nPunishment: […]\nOffence: Robbery 309\nPunishment: 10 years",
            render(html, ord = 1).text()
        )
    }

    @Test
    fun endTagsLeftOutStillMakeRowsAndCells() {
        val html = "<table><tr><th>A<th>B<tr><td>1<td>{{c1::2}}<tr><td>3<td>4"
        assertEquals("A: 1\nB: […]\nA: 3\nB: 4", render(html, ord = 1).text())
    }

    @Test
    fun aCellOverSeveralLinesIsLabelledOnceAndAListKeepsItsMarkers() {
        val html = "<table><tr><th>Name</th><th>Points</th></tr>" +
            "<tr><td>X</td><td>one<br>{{c1::two}}</td></tr>" +
            "<tr><td>Y</td><td><ul><li>p</li><li>q</li></ul></td></tr></table>"
        assertEquals("Name: X\nPoints: one\n[…]\nName: Y\nPoints: • p\n• q", render(html, ord = 1).text())
    }

    @Test
    fun longTitlesAreShortened() {
        val title = "Area of the core or critical tiger habitat in square kilometres"
        val r = render("<table><tr><th>Name</th><th>$title</th></tr><tr><td>X</td><td>{{c1::574}}</td></tr></table>", ord = 1)
        val label = r.blocks[1].label!!
        assertTrue(label, label.length <= 42 && label.endsWith("…:"))
        // Bracketed units go first.
        val units = render("<table><tr><th>Name</th><th>Area of the core/critical tiger habitat (In Sq. Kms.)</th></tr>" +
            "<tr><td>X</td><td>{{c1::574}}</td></tr></table>", ord = 1)
        assertEquals("Area of the core/critical tiger habitat:", units.blocks[1].label)
        assertEquals("Short (km):", render("<table><tr><th>N</th><th>Short (km)</th></tr><tr><td>X</td><td>{{c1::5}}</td></tr></table>", ord = 1).blocks[1].label)
    }

    @Test
    fun aTableInsideAListOrAnotherTableKeepsEveryPointerValid() {
        val html = "<h3>Top</h3><ol><li><table><tr><th>K</th><th>V</th></tr><tr><td>a</td><td>" +
            "<table><tr><th>X</th><th>Y</th></tr><tr><td>{{c1::x}}</td><td>y</td></tr></table>" +
            "</td></tr></table>tail {{c2::z}}</li></ol>end"
        for (ord in 1..2) {
            val r = render(html, ord = ord)
            assertEquals(r.blocks.indices.toList(), r.blocks.map { it.index })
            for (b in r.blocks) for (c in b.context) assertTrue("block ${b.index} context $c", c in r.blocks.indices && c != b.index)
        }
        val r = render(html, ord = 1)
        assertEquals("Top\n1. K: a\nV: X: […]\nY: y\ntail […]\nend", r.text())
    }

    @Test
    fun imagesWithoutAFileBecomePlaceholders() {
        assertEquals("see [image] and [image: chart of sections]", render("see <img src=\"https://x/y.png\"> and <img alt=\"chart of sections\" src=\"data:...\">").text())
    }

    @Test
    fun mediaImagesGetABlockOfTheirOwn() {
        val r = render("Heart <img src=\"heart.png\" alt=\"the heart\"> valves")
        assertEquals(listOf(BlockKind.TEXT, BlockKind.IMAGE, BlockKind.TEXT), r.blocks.map { it.kind })
        assertEquals("heart.png", r.blocks[1].image)
        assertEquals("[image: the heart]", r.blocks[1].text)
        assertEquals("Heart\n[image: the heart]\nvalves", r.plainText())
    }

    @Test
    fun answerDividerIsFound() {
        val r = render("Question<hr id=answer>Answer")
        assertEquals(2, r.answerStartBlock())
        assertEquals("Answer", r.blocks[2].text)
    }

    @Test
    fun preKeepsLines() {
        assertEquals("  a\n b", render("<pre>  a\n b</pre>").text())
    }

    @Test
    fun emptyAndWhitespaceOnly() {
        assertTrue(render("").blocks.isEmpty())
        assertTrue(render("   <br> &nbsp; <div> </div>").blocks.isEmpty())
    }

    @Test
    fun contextIndicesPointBackwardsOutsideTables() {
        val r = render(Fixtures.LAW_SECTION + Fixtures.ANTHRO_SKELETON, ord = 2)
        for (b in r.blocks) for (c in b.context) assertTrue("block ${b.index} context $c", c < b.index)
        assertEquals(r.blocks.indices.toList(), r.blocks.map { it.index })
    }

    @Test
    fun plainClozesForExtras() {
        val r = CardRenderer.render("Memory: {{c1::I-C-A}}", RenderOptions(plainClozes = true))
        assertEquals("Memory: I-C-A", r.plainText())
        assertNotNull(r.blocks.single())
    }
}
