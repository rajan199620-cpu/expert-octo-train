package com.ankiwear.wear

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.util.Log
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ankiwatch.core.CardKey
import com.ankiwatch.core.ImageOcclusion
import com.ankiwatch.core.MediaFile
import com.ankiwatch.core.OcclusionCard
import com.ankiwatch.core.OfflinePack
import com.ankiwatch.core.OfflinePackCodec
import com.ankiwatch.core.PackCard
import com.ankiwear.wear.media.ImageStore
import com.ankiwear.wear.model.CardData
import com.ankiwear.wear.model.ClozeCard
import com.ankiwear.wear.offline.OfflineStore
import com.ankiwear.wear.review.Press
import com.ankiwear.wear.review.SideButtons
import com.ankiwear.wear.screens.ImageTags
import com.ankiwear.wear.screens.ReviewScreen
import com.ankiwear.wear.screens.ReviewTags
import com.ankiwear.wear.theme.AnkiWearTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.random.Random

/**
 * Images on the watch, checked on the pixels drawn: card images show (never from inside a
 * covered cloze), an Image Occlusion card's asked shape is painted over on the question side
 * and open on the answer side, the bare image never shows on a question side whose mask is
 * missing, and the zoom view opens, zooms and closes without touching the card underneath.
 */
@RunWith(AndroidJUnit4::class)
class ImageReviewTest {

    @get:Rule(order = 0)
    val timeout: Timeout = Timeout.builder().withTimeout(300, TimeUnit.SECONDS).withLookingForStuckThread(true).build()

    @get:Rule(order = 1)
    val rule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = ImageStore.get(context)
    private val answers = mutableListOf<Int>()
    private lateinit var cardState: MutableState<CardData>

    /**
     * Left half blue, right half green: what is under a shape tells which half. Wide, so the
     * whole image fits on screen clear of the list's faded edges and pixels can be read.
     */
    private val blue = 0xFF1E50D2.toInt()
    private val green = 0xFF19B43C.toInt()

    private fun picture(width: Int = 500, height: Int = 200): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawRect(0f, 0f, width / 2f, height.toFloat(), Paint().apply { color = blue })
        canvas.drawRect(width / 2f, 0f, width.toFloat(), height.toFloat(), Paint().apply { color = green })
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    private fun show(card: CardData) {
        rule.setContent {
            val state = remember { mutableStateOf(card) }
            cardState = state
            AnkiWearTheme {
                ReviewScreen(
                    card = state.value,
                    revisionKey = "${state.value.noteId}:${state.value.cardOrd}",
                    focusMode = false,
                    onAnswer = { _, _, ease, _ -> answers.add(ease) },
                    onFinished = {}
                )
            }
        }
        rule.waitForIdle()
    }

    private fun switchTo(card: CardData) {
        rule.runOnIdle { cardState.value = card }
        rule.waitForIdle()
    }

    private fun waitFor(tag: String) {
        rule.waitUntil(10_000) { rule.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
        rule.scrollContentTo(hasTestTag(tag))
        rule.waitForIdle()
    }

    private fun reveal() {
        rule.onNodeWithTag(ReviewTags.SHOW_ANSWER).performClick()
        rule.waitForIdle()
    }

    /** The colour drawn at ([fx], [fy]), fractions of the image node. */
    private fun colorAt(tag: String, fx: Float, fy: Float): Int {
        val pixels = rule.onNodeWithTag(tag).captureToImage().toPixelMap()
        val x = (fx * (pixels.width - 1)).toInt().coerceIn(0, pixels.width - 1)
        val y = (fy * (pixels.height - 1)).toInt().coerceIn(0, pixels.height - 1)
        val c = pixels[x, y]
        return android.graphics.Color.argb((c.alpha * 255).toInt(), (c.red * 255).toInt(), (c.green * 255).toInt(), (c.blue * 255).toInt())
    }

    private fun near(expected: Int, actual: Int, tolerance: Int = 40): Boolean {
        fun ch(c: Int, s: Int) = (c shr s) and 0xFF
        return listOf(16, 8, 0).all { abs(ch(expected, it) - ch(actual, it)) <= tolerance }
    }

    private fun assertColor(what: String, expected: Int, actual: Int) =
        assertTrue("$what: expected #${Integer.toHexString(expected)}, drew #${Integer.toHexString(actual)}", near(expected, actual))

    private fun occlusionCard(name: String, shapes: String, ord: Int, q: String? = null, a: String? = null) = CardData(
        noteId = 50L + ord, cardOrd = ord - 1, question = "", answer = "", buttonCount = 4,
        occlusion = OcclusionCard(name, shapes, ord, q, a, "<b>Chambers</b>", listOf("Back Extra" to "Four of them"))
    )

    @Test
    fun aClozeCardShowsItsImagesButNotTheOneItAsksFor() {
        store.put("always.png", picture())
        store.put("hidden.png", picture())
        show(CardData(1, 0, "", "", 4, cloze = ClozeCard("""Heart <img src="always.png"> and {{c1::<img src="hidden.png">}} chambers""", 1)))
        waitFor(ImageTags.IMAGE)
        rule.scrollContentTo(hasContentDescription("always.png"))
        // The list only composes what is near the screen: walk to its end looking for the other.
        repeat(6) {
            assertEquals("the asked image shows on the question side", 0, rule.onAllNodes(hasContentDescription("hidden.png")).fetchSemanticsNodes().size)
            rule.scrollContentBy(rule.contentViewport().height * 0.6f)
        }
        reveal()
        rule.waitUntil(10_000) {
            rule.scrollContentTo(hasTestTag(ImageTags.IMAGE))
            rule.onAllNodes(hasContentDescription("hidden.png")).fetchSemanticsNodes().isNotEmpty()
        }
        rule.scrollContentTo(hasContentDescription("hidden.png"))
        rule.screenshot("image-cloze-answer")
        rule.scrollContentTo(hasContentDescription("always.png"))
    }

    @Test
    fun anImageNotOnTheWatchSaysSo() {
        show(CardData(2, 0, "<div>Look: <img src=\"never-sent-${System.nanoTime()}.png\"></div>", "", 4))
        waitFor(ImageTags.MISSING)
    }

    @Test
    fun ankisOwnOcclusionCoversTheAskedShapeUntilTheAnswer() {
        store.put("heart-io.png", picture())
        // c1 over the blue half, c2 over the green half; both hide-all.
        val shapes = "{{c1::image-occlusion:rect:left=.1:top=.3:width=.3:height=.4:oi=1}}" +
            "{{c2::image-occlusion:rect:left=.6:top=.3:width=.3:height=.4:oi=1}}"
        show(occlusionCard("heart-io.png", shapes, 1))
        waitFor(ImageTags.IMAGE)
        rule.screenshot("occlusion-question")
        assertColor("asked shape on the question side", ImageOcclusion.ACTIVE_FILL, colorAt(ImageTags.OCCLUSION, .25f, .5f))
        assertColor("other shape, hide all", ImageOcclusion.INACTIVE_FILL, colorAt(ImageTags.OCCLUSION, .75f, .5f))
        assertColor("uncovered image", blue, colorAt(ImageTags.OCCLUSION, .05f, .1f))
        reveal()
        waitFor(ImageTags.IMAGE)
        rule.screenshot("occlusion-answer")
        assertColor("asked shape opens on the answer", blue, colorAt(ImageTags.OCCLUSION, .25f, .5f))
        assertColor("other shape stays covered", ImageOcclusion.INACTIVE_FILL, colorAt(ImageTags.OCCLUSION, .75f, .5f))
    }

    @Test
    fun enhancedMasksAreDrawnAsTheyAre() {
        store.put("ioe.png", picture())
        store.put("ioe-1-Q.svg", """<svg width="500" height="200"><g><title>Masks</title>
            <rect x="50" y="50" width="150" height="100" fill="#FF7E7E" stroke="#2D2D2D" class="qshape"/>
            <rect x="300" y="50" width="150" height="100" fill="#FFEBA2" stroke="#2D2D2D"/></g></svg>""".toByteArray())
        store.put("ioe-1-A.svg", """<svg width="500" height="200"><g><title>Masks</title>
            <rect x="300" y="50" width="150" height="100" fill="#FFEBA2" stroke="#2D2D2D"/></g></svg>""".toByteArray())
        show(occlusionCard("ioe.png", "", 0, "ioe-1-Q.svg", "ioe-1-A.svg"))
        waitFor(ImageTags.IMAGE)
        assertColor("question mask", 0xFFFF7E7E.toInt(), colorAt(ImageTags.OCCLUSION, .25f, .5f))
        assertColor("question mask", 0xFFFFEBA2.toInt(), colorAt(ImageTags.OCCLUSION, .75f, .5f))
        reveal()
        waitFor(ImageTags.IMAGE)
        assertColor("answer mask opens it", blue, colorAt(ImageTags.OCCLUSION, .25f, .5f))
        assertColor("answer mask", 0xFFFFEBA2.toInt(), colorAt(ImageTags.OCCLUSION, .75f, .5f))
    }

    @Test
    fun withoutItsMaskTheQuestionNeverShowsTheImage() {
        store.put("bare.png", picture())
        show(occlusionCard("bare.png", "", 0, "missing-${System.nanoTime()}-Q.svg", null))
        waitFor(ImageTags.MASK_MISSING)
        assertEquals(0, rule.onAllNodes(hasTestTag(ImageTags.IMAGE)).fetchSemanticsNodes().size)
        reveal()
        waitFor(ImageTags.IMAGE)
    }

    @Test
    fun aMaskThatHidesNothingKeepsTheImageHidden() {
        store.put("faint.png", picture())
        // Only see-through shapes, and a kind of drawing this app doesn't read.
        store.put("faint-Q.svg", """<svg width="500" height="200"><rect width="500" height="200" fill="#FF7E7E" fill-opacity="0.2"/>
            <use href="#m"/></svg>""".toByteArray())
        show(occlusionCard("faint.png", "", 0, "faint-Q.svg", null))
        waitFor(ImageTags.MASK_MISSING)
        assertEquals(0, rule.onAllNodes(hasTestTag(ImageTags.IMAGE)).fetchSemanticsNodes().size)
    }

    @Test
    fun theZoomViewOpensZoomsAndClosesWithoutBurying() {
        store.put("zoom.png", picture())
        show(occlusionCard("zoom.png", "{{c1::image-occlusion:rect:left=.1:top=.3:width=.3:height=.4:oi=1}}", 1))
        waitFor(ImageTags.IMAGE)
        rule.onNodeWithTag(ImageTags.OCCLUSION).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(ImageTags.ZOOM).assertExists()
        // Double taps zoom in and out here; they must not bury the card underneath.
        rule.onNodeWithTag(ImageTags.ZOOM).performTouchInput { doubleClick(center) }
        rule.waitForIdle()
        rule.screenshot("zoomed")
        rule.onNodeWithTag(ImageTags.ZOOM).performTouchInput { doubleClick(center) }
        rule.waitForIdle()
        // The side button closes it first, then works on the card again.
        rule.runOnIdle { SideButtons.handler!!.invoke(Press.SHORT) }
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodes(hasTestTag(ImageTags.ZOOM)).fetchSemanticsNodes().size)
        rule.onNodeWithTag(ReviewTags.SHOW_ANSWER).assertExists()
        // And ✕ closes it too.
        rule.onNodeWithTag(ImageTags.OCCLUSION).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(ImageTags.ZOOM_CLOSE).performClick()
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodes(hasTestTag(ImageTags.ZOOM)).fetchSemanticsNodes().size)
        assertEquals(emptyList<Int>(), answers)
    }

    /**
     * Random occlusion notes, one shape per cell of a 4×2 grid, random asked shape and
     * hide-all flags, checked on the pixels at every shape's centre on both sides.
     */
    @Test
    fun randomOcclusionCardsCoverExactlyWhatTheyShould() {
        store.put("grid.png", picture())
        val rnd = Random(77)
        var checked = 0
        show(occlusionCard("grid.png", "{{c1::image-occlusion:rect:left=.1:top=.1:width=.1:height=.1}}", 1))
        repeat(25) { run ->
            data class Made(val ord: Int, val fx: Float, val fy: Float, val oi: Boolean)
            val made = (0 until 8).shuffled(rnd).take(rnd.nextInt(1, 7)).map { cell ->
                Made(rnd.nextInt(1, 4), (cell % 4) / 4f + 1 / 8f, (cell / 4) / 2f + 1 / 4f, rnd.nextBoolean())
            }
            val shapes = made.joinToString("") { m ->
                val kind = if (rnd.nextBoolean()) "rect:left=${m.fx - .1f}:top=${m.fy - .1f}:width=.2:height=.2"
                else "ellipse:left=${m.fx - .1f}:top=${m.fy - .1f}:rx=.1:ry=.1"
                "{{c${m.ord}::image-occlusion:$kind${if (m.oi) ":oi=1" else ""}}}"
            }
            val asked = made.random(rnd).ord
            switchTo(occlusionCard("grid.png", shapes, asked).copy(noteId = 1_000L + run))
            waitFor(ImageTags.IMAGE)
            fun under(m: Made) = if (m.fx < .5f) blue else green
            for (m in made) {
                val c = colorAt(ImageTags.OCCLUSION, m.fx, m.fy)
                val want = when {
                    m.ord == asked -> ImageOcclusion.ACTIVE_FILL
                    m.oi -> ImageOcclusion.INACTIVE_FILL
                    else -> under(m)
                }
                assertColor("run $run question $m of $shapes", want, c)
                checked++
            }
            reveal()
            waitFor(ImageTags.IMAGE)
            for (m in made) {
                val c = colorAt(ImageTags.OCCLUSION, m.fx, m.fy)
                val want = if (m.ord != asked && m.oi) ImageOcclusion.INACTIVE_FILL else under(m)
                assertColor("run $run answer $m of $shapes", want, c)
                checked++
            }
        }
        Log.i("AnkiWatchTest", "occlusion pixels: $checked shape centres checked")
    }

    /** Where the card list's image row is now (its top edge), or null when it has scrolled away. */
    private fun imageTop(): Float? = rule.onAllNodes(hasTestTag(ImageTags.IMAGE)).fetchSemanticsNodes().firstOrNull()?.positionInRoot?.y

    @OptIn(ExperimentalTestApi::class)
    private fun turnBezel() {
        rule.onNodeWithTag(ReviewTags.CONTENT).performRotaryScrollInput { rotateToScrollVertically(300f) }
        rule.waitForIdle()
    }

    /** The zoom view takes the bezel to zoom; once it closes, the bezel must scroll the card again. */
    @Test
    fun theBezelScrollsTheCardAgainAfterZooming() {
        store.put("bezel.png", picture())
        val lines = (1..40).joinToString("<br>") { "line $it of a long note" }
        show(CardData(3, 0, "<div><img src=\"bezel.png\"></div>$lines", "", 4))
        rule.waitUntil(10_000) { imageTop() != null }
        // First, that the bezel scrolls the card at all here.
        val start = imageTop()!!
        turnBezel()
        val moved = imageTop()
        assertTrue("the bezel didn't scroll the card to begin with ($start → $moved)", moved == null || moved < start - 50f)
        rule.scrollContentTo(hasTestTag(ImageTags.IMAGE))
        // Zoom in and out, then the bezel again.
        rule.onNodeWithTag(ImageTags.IMAGE).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(ImageTags.ZOOM_CLOSE).performClick()
        rule.waitForIdle()
        val before = imageTop()!!
        turnBezel()
        val after = imageTop()
        assertTrue("after zooming the bezel no longer scrolls the card ($before → $after)", after == null || after < before - 50f)
    }

    /** A download's images stay when the store fills up with others; once it is gone they may go. */
    @Test
    fun offlineImagesSurviveTheStoreFillingUp() {
        val dir = File(context.cacheDir, "pin-${System.nanoTime()}")
        val images = ImageStore(File(context.cacheDir, "pin-media-${System.nanoTime()}"), capBytes = 60_000)
        val offline = OfflineStore(dir, images)
        val keep = ByteArray(20_000) { (it * 31).toByte() }
        val card = PackCard(8, 0, 4, emptyList(), "<img src=\"keep.png\">", "")
        offline.import(OfflinePackCodec.encode(OfflinePack(77, 9, "Pinned", 0, listOf(card), listOf(MediaFile("keep.png", keep)))))
        assertEquals(setOf("keep.png"), offline.pinnedMedia())
        repeat(40) { images.put("other$it.png", ByteArray(10_000) { k -> (k + it).toByte() }) }
        assertTrue("an offline deck's image was dropped", images.has("keep.png"))
        assertTrue("the store grew past its cap: ${images.bytes()}", images.bytes() <= 60_000)
        // Gone from the watch's downloads, it is an ordinary image again.
        offline.remove(9)
        assertEquals(emptySet<String>(), offline.pinnedMedia())
        repeat(40) { images.put("more$it.png", ByteArray(10_000) { k -> (k * it).toByte() }) }
        assertTrue(!images.has("keep.png"))
        dir.deleteRecursively()
    }

    /**
     * A new download that can't be saved (the watch full, say) leaves the deck's previous one
     * whole: its cards, how far its review got, and its images, still kept from being trimmed.
     */
    @Test
    fun aDownloadThatCantBeSavedLeavesThePreviousOneWhole() {
        val dir = File(context.cacheDir, "fail-${System.nanoTime()}")
        val images = ImageStore(File(context.cacheDir, "fail-media-${System.nanoTime()}"), capBytes = 60_000)
        val offline = OfflineStore(dir, images)
        val first = listOf(PackCard(8, 0, 4, emptyList(), "<img src=\"old.png\">", ""), PackCard(10, 0, 4, emptyList(), "b", ""))
        offline.import(OfflinePackCodec.encode(OfflinePack(1, 9, "Deck", 0, first, listOf(MediaFile("old.png", ByteArray(20_000) { (it * 7).toByte() })))))
        offline.open(9)!!.also { it.answer(CardKey(8, 0), 3, 0); offline.save(it) }
        // The next download's cards can't be written: something already sits where they go.
        File(dir, "pack-9.bin.tmp").mkdirs()
        val second = listOf(PackCard(11, 0, 4, emptyList(), "<img src=\"new.png\">", ""))
        try {
            offline.import(OfflinePackCodec.encode(OfflinePack(2, 9, "Deck", 0, second, listOf(MediaFile("new.png", ByteArray(20_000) { (it * 3).toByte() })))))
            fail("a download was stored over a file that can't be written")
        } catch (e: IOException) {
            // as it should
        }
        for (store in listOf(offline, OfflineStore(dir, images))) {
            val queue = store.open(9)!!
            assertEquals(1L, queue.pack.id)
            assertEquals("the review of the previous download was reset", 1, queue.state.answers)
        }
        assertTrue("old.png" in offline.pinnedMedia())
        repeat(40) { images.put("other$it.png", ByteArray(10_000) { k -> (k + it).toByte() }) }
        assertTrue("the previous download's image was trimmed away", images.has("old.png"))
        dir.deleteRecursively()
    }

    @Test
    fun aDownloadsImagesReachTheStoreAndThePackStaysSmall() {
        val dir = File(context.cacheDir, "offline-img-${System.nanoTime()}")
        val images = ImageStore(File(context.cacheDir, "media-${System.nanoTime()}"))
        val png = picture()
        val card = PackCard(7, 0, 4, emptyList(), "", "", occlusion = OcclusionCard("dl.png", "{{c1::image-occlusion:rect:left=.1:top=.1:width=.2:height=.2:oi=1}}", 1, null, null, "", emptyList()))
        val pack = OfflinePack(99, 5, "IO deck", 0, listOf(card), listOf(MediaFile("dl.png", png)))
        val offline = OfflineStore(dir, images)
        offline.import(OfflinePackCodec.encode(pack))
        assertTrue(images.has("dl.png"))
        assertTrue("stored pack still holds the image", File(dir, dir.list()!!.first { it.startsWith("pack") }).length() < png.size)
        assertEquals(card, offline.open(5)!!.cards.single())
        dir.deleteRecursively()
    }

    @Test
    fun theStoreKeepsWithinItsCapAndNeverWritesOutside() {
        val dir = File(context.cacheDir, "cap-${System.nanoTime()}")
        val small = ImageStore(dir, capBytes = 50_000)
        repeat(30) { small.put("img$it.png", ByteArray(5_000) { k -> (k + it).toByte() }) }
        assertTrue(small.bytes() <= 50_000)
        assertTrue(small.has("img29.png"))
        for (bad in listOf("../x.png", "a/b.png", "")) {
            small.put(bad, ByteArray(10))
            assertTrue(!small.has(bad))
        }
        assertTrue(dir.parentFile!!.list()!!.none { it == "x.png" })
        dir.deleteRecursively()
    }
}
