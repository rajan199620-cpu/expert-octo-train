package com.ankiwatch.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.random.Random

/**
 * Images on cards: media file names, image blocks (never inside a covered cloze), Image
 * Occlusion's shapes (the asked shape is always covered on the question side), the SVG reader
 * Image Occlusion Enhanced's masks go through, and images in offline downloads. Randomised
 * parts scale with -Dstress.iterations=N.
 */
class ImagesTest {

    private val iterations = (System.getProperty("stress.iterations") ?: "2500").toInt()

    // ── Media names ──────────────────────────────────────────────────────────────────────

    @Test
    fun onlyPlainFileNamesAreMedia() {
        for (ok in listOf("a.png", "paste-123abc.jpg", "my%20diagram.png", "Ünïcødé.webp", "a b.gif", "x.SVG", "-1.jpeg", "map.jfif", "noext", "scan.dat")) {
            assertTrue(ok, MediaName.isImageSrc(ok))
        }
        for (bad in listOf(
            null, "", " ", "../a.png", "a/b.png", "a\\b.png", "C:x.png", "https://x.org/a.png", "data:image/png;base64,AA",
            ".hidden.png", " a.png", "a.png ", "a\u0000.png", "a\n.png", "notes.txt", "song.mp3", "clip.MP4", "x".repeat(300) + ".png", "a.png/"
        )) {
            assertFalse(bad.toString(), MediaName.isImageSrc(bad))
        }
    }

    @Test
    fun percentEncodedNamesAreTriedBothWays() {
        assertEquals(listOf("my%20diagram.png", "my diagram.png"), MediaName.candidates("my%20diagram.png"))
        assertEquals(listOf("plain.png"), MediaName.candidates("plain.png"))
        assertEquals(listOf("100%.png"), MediaName.candidates("100%.png")) // not an escape
        assertEquals(listOf("%E0%A4%95.png", "क.png"), MediaName.candidates("%E0%A4%95.png"))
        assertEquals(listOf("%FF.png"), MediaName.candidates("%FF.png")) // not UTF-8
        // Decoding must never smuggle in a path.
        assertEquals(listOf("a%2Fb.png"), MediaName.candidates("a%2Fb.png"))
        assertEquals(listOf("%2E%2E%2Fx.png"), MediaName.candidates("%2E%2E%2Fx.png"))
        assertEquals(emptyList<String>(), MediaName.candidates("../x.png"))
    }

    @Test
    fun theImagesACardShowsAreFoundOnce() {
        val html = """<img src="a.png"> text <IMG SRC='b.jpg' alt=x> <img src="a.png"> <!-- <img src="c.png"> -->
            <script>var s='<img src="d.png">'</script><img src="https://x/e.png"><img src="data:image/png;base64,AA"><img>
            {{c1::<img src="f.png">}}"""
        assertEquals(listOf("a.png", "b.jpg", "f.png"), MediaName.images(html))
        assertEquals(emptyList<String>(), MediaName.images("no images < here > at all"))
    }

    @Test
    fun theSanitizerKeepsMediaNamesOnly() {
        assertEquals("""<img src="a.png" alt="x &quot;y&quot;">""", HtmlSanitizer.forWatch("""<img src="a.png" alt='x "y"' onerror="evil()">"""))
        // A picture written into the card leaves its bytes behind, named for the phone to fill.
        val inline = HtmlSanitizer.forWatch("""<img src="data:image/png;base64,${"A".repeat(5000)}">""")
        assertTrue(inline, Regex("""<img src="inline-[0-9a-f]{16}\.png">""").matches(inline))
        assertEquals("<img>", HtmlSanitizer.forWatch("""<img src="../../etc/x.png">"""))
        // An image-only field isn't blank: Image Occlusion's Image field is just that.
        assertFalse(HtmlSanitizer.isBlank("""<img src="a.png">"""))
    }

    // ── Pictures from the web or written into the card ───────────────────────────────────

    @Test
    fun webAndWrittenInPicturesGetFileNamesOfTheirOwn() {
        val web = ImageSources.nameFor("https://upload.wikimedia.org/a/b/India_map.PNG?width=500")!!
        assertTrue(web, Regex("""web-[0-9a-f]{16}\.png""").matches(web))
        assertTrue(MediaName.isImageSrc(web))
        assertTrue(ImageSources.isWebName(web))
        // The same address, the same name; another address, another.
        assertEquals(web, ImageSources.nameFor("  https://upload.wikimedia.org/a/b/India_map.PNG?width=500 "))
        assertFalse(web == ImageSources.nameFor("https://upload.wikimedia.org/a/b/India_map.PNG?width=600"))
        assertTrue(ImageSources.nameFor("//cdn.x.org/p")!!.endsWith(".img"))
        assertTrue(ImageSources.nameFor("http://x.org/p.svg")!!.endsWith(".svg"))
        assertTrue(ImageSources.nameFor("data:image/jpeg;base64,/9j/4AAQ")!!.matches(Regex("""inline-[0-9a-f]{16}\.jpg""")))
        assertTrue(ImageSources.nameFor("data:image/svg+xml;utf8,<svg></svg>")!!.endsWith(".svg"))
        // Not pictures to fetch: media files, the phone's own server, other schemes, non-images.
        for (src in listOf(
            null, "a.png", "http://127.0.0.1:8080/a.png", "http://localhost/x", "http://[::1]:9/x", "file:///x/y.png",
            "javascript:alert(1)", "ftp://x.org/a.png", "data:text/html;base64,AAAA", "data:image/png;base64", "https://",
            "https://user@evil.org/a.png", "https://x.org/a\n.png", "https://x.org/" + "a".repeat(5000)
        )) {
            assertEquals(src.toString(), null, ImageSources.nameFor(src))
        }
    }

    @Test
    fun thePhoneGetsEachPictureOnceWithItsBytes() {
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 1, 2, 3)
        val b64 = java.util.Base64.getEncoder().encodeToString(png)
        // Base64 as Anki writes it, wrapped over lines; an entity in the address.
        val html = """<img src="data:image/png;base64,${b64.chunked(4).joinToString("\n")}"> <img src="https://x.org/a.png?a=1&amp;b=2">
            <img src="data:image/png;base64,${b64.chunked(4).joinToString("\n")}"> <img src="local.png">
            <img src="data:image/svg+xml,%3Csvg%3E%3C/svg%3E"> <img src="data:image/png;base64,!!!!">"""
        val sources = ImageSources.sources(html)
        assertEquals(3, sources.size) // the repeat once, the undecodable one left out
        val inline = sources[0] as ImageSources.Source.Inline
        assertArrayEquals(png, inline.bytes)
        assertEquals((sources[1] as ImageSources.Source.Web).url, "https://x.org/a.png?a=1&b=2")
        assertEquals("<svg></svg>", String((sources[2] as ImageSources.Source.Inline).bytes))
        // The names are the sanitizer's: what the watch is told is what the phone saves.
        val clean = HtmlSanitizer.forWatch(html)
        val shown = MediaName.images(clean)
        assertEquals(5, shown.size) // the undecodable one too: its name then finds no file
        assertTrue(shown.containsAll(sources.map { it.name } + "local.png"))
        assertFalse(clean, clean.contains("base64") || clean.contains("x.org"))
        assertEquals(emptyList<ImageSources.Source>(), ImageSources.sources("plain <b>text</b> with a.png"))
    }

    @Test
    fun picturesAreToldByTheirFirstBytes() {
        fun b(vararg x: Int) = ByteArray(x.size) { x[it].toByte() }
        assertTrue(MediaName.looksLikeImage(b(0xFF, 0xD8, 0xFF, 0xE0, 0, 0x10, 'J'.code, 'F'.code, 'I'.code, 'F'.code)))
        assertTrue(MediaName.looksLikeImage(b(0x89, 'P'.code, 'N'.code, 'G'.code, 13, 10)))
        assertTrue(MediaName.looksLikeImage("GIF89a".toByteArray()))
        assertTrue(MediaName.looksLikeImage("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)))
        assertTrue(MediaName.looksLikeImage("\u0000\u0000\u0000\u001cftypavif".toByteArray(Charsets.ISO_8859_1)))
        assertTrue(MediaName.looksLikeImage("  <?xml version=\"1.0\"?><svg".toByteArray()))
        assertTrue(MediaName.looksLikeImage("<SVG xmlns=".toByteArray()))
        for (not in listOf("", "<html><body>Login</body>", "ID3\u0004", "%PDF-1.4", "\u0000\u0000\u0000\u0018ftypmp42", "{\"a\":1}")) {
            assertFalse(not, MediaName.looksLikeImage(not.toByteArray(Charsets.ISO_8859_1)))
        }
        assertFalse(MediaName.looksLikeImage(ByteArray(0)))
    }

    // ── Image blocks ─────────────────────────────────────────────────────────────────────

    @Test
    fun anImageInsideACoveredClozeIsNeverShown() {
        val html = """Heart {{c1::<img src="answer.png">}} and {{c2::<img src="sibling.png">}} <img src="always.png">"""
        fun images(r: RenderedField) = r.blocks.filter { it.kind == BlockKind.IMAGE }.map { it.image }
        val question = CardRenderer.render(html, RenderOptions(activeOrd = 1))
        assertEquals(listOf("always.png"), images(question))
        val answer = CardRenderer.render(html, RenderOptions(activeOrd = 1, showAnswer = true))
        assertEquals(listOf("answer.png", "always.png"), images(answer))
        assertTrue(answer.blocks.first { it.image == "answer.png" }.containsGenuine)
        // Tapping the sibling open shows its image too.
        val siblingId = 1
        assertEquals(listOf("sibling.png", "always.png"), images(CardRenderer.render(html, RenderOptions(activeOrd = 1, toggled = setOf(siblingId)))))
    }

    /** Random notes with images in and out of clozes: a covered cloze's image never renders. */
    @Test
    fun randomNotesNeverShowACoveredImage() {
        val rnd = Random(21)
        repeat(iterations) { run ->
            val sb = StringBuilder()
            val inCloze = HashMap<String, Int>() // image → the cloze number it is inside (innermost)
            var n = 0
            fun piece(depth: Int, owner: Int) {
                repeat(rnd.nextInt(1, 4)) {
                    when (rnd.nextInt(6)) {
                        0, 1 -> sb.append(" word${rnd.nextInt(100)} ")
                        2 -> {
                            val name = "img${n++}.png"
                            if (owner > 0) inCloze[name] = owner
                            sb.append("<img src=\"$name\">")
                        }
                        3 -> if (depth < 3) {
                            val ord = rnd.nextInt(1, 4)
                            sb.append("{{c$ord::")
                            piece(depth + 1, ord)
                            sb.append("}}")
                        }
                        4 -> sb.append(listOf("<br>", "<div>", "</div>", "<ul><li>", "</li></ul>", "<b>", "</b>")[rnd.nextInt(7)])
                        else -> sb.append("<img src=\"https://x/y.png\">")
                    }
                }
            }
            piece(0, 0)
            val html = sb.toString()
            val field = ClozeParser.parse(html)
            for (ord in 1..3) {
                val shown = CardRenderer.render(field, RenderOptions(activeOrd = ord)).blocks.mapNotNull { it.image }
                for (name in shown) {
                    // Shown on the question side: never inside the asked cloze.
                    assertTrue("run $run ord $ord: $name shown in $html", inCloze[name] == null || !insideOrd(html, name, ord))
                }
            }
            // With everything open, every image appears.
            val all = CardRenderer.render(field, RenderOptions(plainClozes = true)).blocks.mapNotNull { it.image }
            assertEquals("run $run: $html", (0 until n).map { "img$it.png" }, all)
        }
    }

    /** Whether [name]'s tag sits inside any `{{c[ord]::` cloze in [html]. */
    private fun insideOrd(html: String, name: String, ord: Int): Boolean {
        val at = html.indexOf("\"$name\"")
        val stack = ArrayList<Int>()
        var i = 0
        while (i < at) {
            if (html.startsWith("{{c", i)) {
                val colon = html.indexOf("::", i)
                stack.add(html.substring(i + 3, colon).toInt())
                i = colon + 2
                continue
            }
            if (html.startsWith("}}", i) && stack.isNotEmpty()) {
                stack.removeAt(stack.size - 1)
                i += 2
                continue
            }
            i++
        }
        return ord in stack
    }

    // ── Image Occlusion (Anki's own) ────────────────────────────────────────────────────

    private val field = "{{c1::image-occlusion:rect:left=.1:top=.1:width=.2:height=.1:oi=1}}<br>" +
        "{{c2::image-occlusion:ellipse:left=.5:top=.5:rx=.1:ry=.05:oi=1}}<br>" +
        "{{c3::image-occlusion:polygon:points=.7,.1 .9,.1 .8,.3:oi=1}}<br>" +
        "{{c4::image-occlusion:rect:left=.1:top=.7:width=.2:height=.1}}<br>" +
        "{{c5::image-occlusion:text:text=Aorta: main:left=.4:top=.05:fs=.05}}"

    @Test
    fun theAskedShapeIsCoveredUntilTheAnswer() {
        val q = ImageOcclusion.native(field, 2, revealed = false)!!
        assertEquals(1f, q.width)
        val ellipseCenter = .6f to .55f
        assertEquals(ShapeRole.ACTIVE, q.coverAt(ellipseCenter.first, ellipseCenter.second)?.role)
        assertEquals(ImageOcclusion.ACTIVE_FILL, q.coverAt(.6f, .55f)!!.fill)
        // Hide all, guess one: the others covered in yellow too.
        assertEquals(ShapeRole.INACTIVE, q.coverAt(.2f, .15f)?.role)
        assertEquals(ShapeRole.INACTIVE, q.coverAt(.8f, .15f)?.role)
        // Hide one, guess one (no oi): an inactive shape stays open.
        assertNull(q.coverAt(.2f, .75f))
        // Text labels show on both sides; a colon in the text survives.
        assertEquals(listOf("Aorta: main"), q.texts.map { it.text })

        val a = ImageOcclusion.native(field, 2, revealed = true)!!
        assertNull("the answer opens the asked shape", a.coverAt(.6f, .55f))
        assertEquals(ImageOcclusion.ANSWER_OUTLINE, a.shapes.single { it.role == ShapeRole.ACTIVE }.stroke)
        assertEquals(ShapeRole.INACTIVE, a.coverAt(.2f, .15f)?.role)
    }

    @Test
    fun shapesInPixelsNeedTheImageSize() {
        val px = "{{c1::image-occlusion:rect:left=100:top=50:width=200:height=100:oi=1}}"
        assertNull(ImageOcclusion.native(px, 1, false))
        val art = ImageOcclusion.native(px, 1, false, imageWidth = 800, imageHeight = 600)!!
        assertEquals(800f, art.width)
        assertNotNull(art.coverAt(200f, 100f))
        assertTrue(OcclusionCard("a.png", px, 1, null, null, "", emptyList()).usesPixels)
        assertFalse(OcclusionCard("a.png", field, 1, null, null, "", emptyList()).usesPixels)
    }

    @Test
    fun oddFieldsDontBreak() {
        for (f in listOf("", "no shapes", "{{c1::image-occlusion:rect:left=x:top=.1:width=.2:height=.1}}",
            "{{c1::image-occlusion:rect:left=.1:top=.1:width=-1:height=.1}}", "{{c1::image-occlusion:star:left=.1}}",
            "{{c1::image-occlusion:polygon:points=1,2}}", "{{c99999::image-occlusion:rect:left=.1:top=.1:width=.2:height=.1}}",
            "{{c1::image-occlusion:rect:left=NaN:top=Infinity:width=.2:height=.1}}", "{{c1::image-occlusion:rect:left=.1:top=.1:width=.2:height=.1::hint}}"
        )) {
            try {
                ImageOcclusion.native(f, 1, false)
                ImageOcclusion.native(f, 1, true)
            } catch (e: Throwable) {
                fail("'$f' threw $e")
            }
        }
        // A hint after the shape is ignored, and the shape still drawn.
        assertNotNull(ImageOcclusion.native("{{c1::image-occlusion:rect:left=.1:top=.1:width=.2:height=.1:oi=1::hint}}", 1, false)!!.coverAt(.2f, .15f))
        // HTML entities and tags around the clozes, as the editor writes them.
        assertNotNull(ImageOcclusion.native("<div>{{c1::image-occlusion:rect:left=.1:top=.1:width=.2:height=.1}}</div>&nbsp;", 1, false)!!.coverAt(.2f, .15f))
    }

    /**
     * Random notes as Anki writes them: rects and ellipses (some turned, the angle stored in
     * ten-thousandths of a turn), polygons whose points sit elsewhere and are moved to
     * left/top, clozes naming several cards (`{{c1,3::…}}`) or card 0, hide-all or hide-one;
     * one shape per cell of a 4×4 grid so none overlap. A separate model of Anki's reviewer
     * says what covers each shape's centre on each side of each card.
     */
    @Test
    fun randomOcclusionNotesFollowAnkisRules() {
        val rnd = Random(8)
        var checked = 0
        var turned = 0
        var multi = 0
        repeat(iterations) { run ->
            val cells = (0 until 16).shuffled(rnd).take(rnd.nextInt(1, 9))
            data class Made(val ords: Set<Int>, val cx: Float, val cy: Float, val oi: Boolean)
            val made = ArrayList<Made>()
            val sb = StringBuilder("<div>")
            for (cell in cells) {
                val ox = (cell % 4) * .25f + .07f // a corner well inside the cell
                val oy = (cell / 4) * .25f + .07f
                val ords = when (rnd.nextInt(10)) {
                    0 -> setOf(0)
                    1, 2 -> List(rnd.nextInt(2, 4)) { rnd.nextInt(1, 5) }.toSet()
                    else -> setOf(rnd.nextInt(1, 5))
                }
                if (ords.size > 1) multi++
                val oi = rnd.nextBoolean()
                val steps = if (rnd.nextInt(3) == 0) rnd.nextInt(0, 10_000) else 0
                if (steps != 0) turned++
                val deg = steps / 10_000.0 * 360
                fun turn(dx: Double, dy: Double) = Pair(
                    (ox + dx * Math.cos(Math.toRadians(deg)) - dy * Math.sin(Math.toRadians(deg))).toFloat(),
                    (oy + dx * Math.sin(Math.toRadians(deg)) + dy * Math.cos(Math.toRadians(deg))).toFloat()
                )
                val angle = if (steps != 0) ":angle=$steps" else ""
                val (shape, center) = when (rnd.nextInt(3)) {
                    0 -> "rect:left=$ox:top=$oy:width=.08:height=.06$angle" to turn(.04, .03)
                    1 -> "ellipse:left=$ox:top=$oy:rx=.04:ry=.03$angle" to turn(.04, .03)
                    else -> {
                        // A triangle stored somewhere else; Anki moves it to left/top.
                        val px = rnd.nextFloat() * .8f
                        val py = rnd.nextFloat() * .8f
                        "polygon:left=$ox:top=$oy:points=$px,$py ${px + .1f},$py $px,${py + .1f}" to Pair(ox + .03f, oy + .03f)
                    }
                }
                val numbers = ords.joinToString(",")
                sb.append("{{c$numbers::image-occlusion:$shape${if (oi) ":oi=1" else ""}}}<br>")
                made.add(Made(ords, center.first, center.second, oi))
            }
            sb.append("{{c1::image-occlusion:text:text=Label\\: a:left=.01:top=.01:fs=.02}}</div>")
            val text = sb.toString()
            for (asked in 1..4) {
                for (revealed in listOf(false, true)) {
                    val art = ImageOcclusion.native(text, asked, revealed)!!
                    for (m in made) {
                        val want = when {
                            0 in m.ords -> ImageOcclusion.ACTIVE_FILL
                            asked in m.ords -> if (revealed) null else ImageOcclusion.ACTIVE_FILL
                            m.oi -> ImageOcclusion.INACTIVE_FILL
                            else -> null
                        }
                        assertEquals("run $run card $asked ${if (revealed) "answer" else "question"} $m: $text", want, art.coverAt(m.cx, m.cy)?.fill)
                        checked++
                    }
                    assertEquals("Label: a", art.texts.single().text)
                }
            }
        }
        println("image occlusion: $checked shape sides checked over $iterations notes ($turned turned, $multi on several cards)")
        assertTrue(turned > iterations / 2)
        assertTrue(multi > iterations / 4)
    }

    @Test
    fun anglesAreTenThousandthsOfATurn() {
        // 2500 = a quarter turn about the top-left corner: the rect now hangs to the left.
        val art = ImageOcclusion.native("{{c1::image-occlusion:rect:left=.5:top=.5:width=.2:height=.1:angle=2500:oi=1}}", 1, false)!!
        assertNotNull(art.coverAt(.45f, .6f))
        assertNull(art.coverAt(.6f, .55f))
        // An angle past a full turn wraps, as in Anki.
        val wrapped = ImageOcclusion.native("{{c1::image-occlusion:rect:left=.5:top=.5:width=.2:height=.1:angle=12500}}", 1, false)!!
        assertNotNull(wrapped.coverAt(.45f, .6f))
    }

    @Test
    fun aClozeOnSeveralCardsCoversOnEach() {
        val field = "{{c1,3::image-occlusion:rect:left=.1:top=.1:width=.2:height=.2:oi=1}}{{c2::image-occlusion:rect:left=.6:top=.6:width=.2:height=.2:oi=1}}"
        for (card in listOf(1, 3)) {
            assertEquals(ImageOcclusion.ACTIVE_FILL, ImageOcclusion.native(field, card, false)!!.coverAt(.2f, .2f)?.fill)
            assertNull(ImageOcclusion.native(field, card, true)!!.coverAt(.2f, .2f))
        }
        assertEquals(ImageOcclusion.INACTIVE_FILL, ImageOcclusion.native(field, 2, false)!!.coverAt(.2f, .2f)?.fill)
        assertTrue(OcclusionCard("a.png", field, 3, null, null, "", emptyList()).asksSomething)
        assertFalse(OcclusionCard("a.png", field, 4, null, null, "", emptyList()).asksSomething)
    }

    @Test
    fun polygonsAreMovedToTheirPosition() {
        // Points near the origin, left/top at the middle: Anki draws it in the middle.
        val art = ImageOcclusion.native("{{c1::image-occlusion:polygon:left=.5:top=.5:points=0,0 .2,0 .2,.2 0,.2}}", 1, false)!!
        assertNotNull(art.coverAt(.6f, .6f))
        assertNull(art.coverAt(.1f, .1f))
        // Without left/top the points stand as they are.
        assertNotNull(ImageOcclusion.native("{{c1::image-occlusion:polygon:points=0,0 .2,0 .2,.2 0,.2}}", 1, false)!!.coverAt(.1f, .1f))
    }

    @Test
    fun shapeZeroIsAlwaysCoveredAndValuesAreUnescaped() {
        val field = "{{c0::image-occlusion:rect:left=.1:top=.1:width=.2:height=.2}}{{c1::image-occlusion:rect:left=.6:top=.6:width=.2:height=.2}}" +
            "{{c1::image-occlusion:text:text=a\\:b \\\\ c:left=.5:top=.05}}"
        for (revealed in listOf(false, true)) {
            assertEquals(ImageOcclusion.ACTIVE_FILL, ImageOcclusion.native(field, 1, revealed)!!.coverAt(.2f, .2f)?.fill)
        }
        assertEquals("a:b \\ c", ImageOcclusion.native(field, 1, false)!!.texts.single().text)
        // A hide-all shape with its own colour keeps it; a see-through one falls back to yellow.
        val coloured = ImageOcclusion.native("{{c2::image-occlusion:rect:left=.1:top=.1:width=.2:height=.2:oi=1:fill=#00ff00}}" +
            "{{c3::image-occlusion:rect:left=.6:top=.6:width=.2:height=.2:oi=1:fill=#00ff0010}}", 1, false)!!
        assertEquals(0xFF00FF00.toInt(), coloured.coverAt(.2f, .2f)?.fill)
        assertEquals(ImageOcclusion.INACTIVE_FILL, coloured.coverAt(.7f, .7f)?.fill)
    }

    // ── SVG (Image Occlusion Enhanced's masks) ───────────────────────────────────────────

    /** A question mask as the add-on writes it (svg-edit's output). */
    private val ioeMask = """<?xml version="1.0"?>
        <svg width="800" height="600" xmlns="http://www.w3.org/2000/svg" xmlns:svg="http://www.w3.org/2000/svg">
         <!-- Created with Image Occlusion Enhanced -->
         <g>
          <title>Labels</title>
         </g>
         <g>
          <title>Masks</title>
          <rect id="oa1" height="60" width="200" y="40" x="100" stroke="#2D2D2D" fill="#FFEBA2" class="shape"/>
          <rect id="oa2" class="qshape" height="60" width="200" y="300" x="400" stroke="#2D2D2D" fill="#FF7E7E"/>
          <ellipse id="oa3" ry="40" rx="80" cy="500" cx="150" stroke-width="2" stroke="#2D2D2D" fill="#FFEBA2"/>
          <g id="oa4" transform="translate(600 50) rotate(45)"><rect width="40" height="40" fill="#FFEBA2"/></g>
          <path d="M 10 550 L 90 550 L 90 590 Z" fill="#FFEBA2"/>
         </g>
        </svg>"""

    @Test
    fun anEnhancedMaskIsReadAsDrawn() {
        val art = Svg.parse(ioeMask)!!
        assertEquals(800f, art.width)
        assertEquals(600f, art.height)
        assertEquals(0xFFFF7E7E.toInt(), art.coverAt(500f, 330f)?.fill)
        assertEquals(0xFFFFEBA2.toInt(), art.coverAt(200f, 70f)?.fill)
        assertEquals(0xFFFFEBA2.toInt(), art.coverAt(150f, 500f)?.fill)
        assertNull(art.coverAt(150f, 545f)) // just above the ellipse
        assertNotNull(art.coverAt(600f, 75f)) // inside the rotated square
        assertNull(art.coverAt(625f, 55f)) // where the unrotated square would be, not the rotated one
        assertNotNull(art.coverAt(50f, 570f)) // the path triangle
        assertNull(art.coverAt(700f, 500f))
        // Title text isn't drawn.
        assertTrue(art.texts.isEmpty())
    }

    @Test
    fun svgDetails() {
        // viewBox maps onto the drawing; units and percentages; styles beat attributes.
        val a = Svg.parse("""<svg viewBox="100 100 50 50"><rect x="110" y="110" width="10px" height="10" style="fill: rgb(255, 0, 0); stroke:none" fill="blue"/></svg>""")!!
        assertEquals(50f, a.width)
        assertEquals("viewBox + style", 0xFFFF0000.toInt(), a.coverAt(15f, 15f)?.fill)
        // Hidden things, defs and fill="none" don't cover.
        val b = Svg.parse("""<svg width="10" height="10"><defs><rect width="10" height="10"/></defs><rect width="10" height="10" display="none"/>
            <g visibility="hidden"><rect width="10" height="10"/></g><rect width="10" height="10" fill="none" stroke="black"/>
            <rect width="10" height="10" fill-opacity="0.2"/></svg>""")!!
        assertNull("hidden or see-through", b.coverAt(5f, 5f))
        assertEquals("the stroked and the faint rect", 2, b.shapes.size)
        // Every path command, relative and absolute, and arcs.
        val c = Svg.parse("""<svg width="100" height="100"><path d="m10,10 h20 v20 H10 z M50 50 C 60 40 70 40 80 50 S 90 70 80 80 Q 70 90 60 80 T 50 50 Z
            M 10 60 a 10 10 0 1 0 20 0 a 10 10 0 1 0 -20 0" fill="#000"/></svg>""")!!
        assertNotNull("square", c.coverAt(20f, 20f))
        assertNotNull("curves", c.coverAt(65f, 60f))
        assertNotNull("arc circle, no Z", c.coverAt(20f, 60f))
        assertNull("outside", c.coverAt(40f, 20f))
        // Colours.
        assertEquals(0xFF112233.toInt(), Svg.parseColor("#123"))
        assertEquals(0x80112233.toInt(), Svg.parseColor("#11223380"))
        assertEquals(0xFF808080.toInt(), Svg.parseColor("Grey"))
        assertNull(Svg.parseColor("none"))
        assertNull(Svg.parseColor("#12"))
        assertNull(Svg.parseColor("rgb(1,2)"))
        // Text.
        val t = Svg.parse("""<svg width="100" height="100"><text x="10" y="20" font-size="12" fill="black">Left <tspan>atrium</tspan> &amp; more</text></svg>""")!!
        assertEquals("text", "Left atrium & more", t.texts.single().text)
        assertEquals(12f, t.texts.single().size)
    }

    @Test
    fun notSvgOrEmptyIsNull() {
        for (s in listOf("", "hello", "<svg>", "<svg width='0' height='10'></svg>", "<div><rect width=1 height=1/></div>", "<svg width=\"-5\" height=\"5\"/>")) {
            assertNull(s, Svg.parse(s))
        }
    }

    @Test
    fun randomSvgNeverThrowsOrGrowsWithoutBound() {
        val rnd = Random(31)
        val pieces = listOf(
            "<svg width=\"100\" height=\"100\">", "<svg viewBox=\"0 0 10 10\">", "</svg>", "<g transform=\"rotate(30 5 5) scale(2)\">", "</g>",
            "<rect x=\"1\" y=\"1\" width=\"5\" height=\"5\"/>", "<circle cx=\"5\" cy=\"5\" r=\"3\" fill=\"red\"/>",
            "<path d=\"M1 1 L 5 5 C 1 2 3 4 5 6 A 3 3 0 1 1 9 9 Z\"/>", "<path d=\"m 1e3 -1e3 l 1e38 1e38 q\"/>",
            "<polygon points=\"1,1 2,2 3\"/>", "<text x=1 y=1>hi</text>", "<defs>", "</defs>", "<rect style=\"fill:#FFF;opacity:.5\" width=\"1\" height=\"1\"/>",
            "<ellipse rx=\"0\" ry=\"1\"/>", "<line x1=\"0\" y1=\"0\" x2=\"9\" y2=\"9\" stroke=\"black\"/>", "&amp;", "<", ">", "\"", "<!-- x -->",
            "<g transform=\"matrix(1 2 3)\">", "<g transform=\"scale(1e30)\">", "<path d=\"" + "L1 1 ".repeat(50) + "\"/>"
        )
        repeat(iterations * 2) {
            val svg = List(rnd.nextInt(0, 40)) { pieces[rnd.nextInt(pieces.size)] }.joinToString("")
            val art = try {
                Svg.parse(svg)
            } catch (e: Throwable) {
                fail("'$svg' threw $e"); null
            }
            if (art != null) {
                assertTrue(art.shapes.size <= Svg.MAX_SHAPES)
                for (shape in art.shapes) assertTrue(shape.points.all { it.isFinite() })
            }
        }
        // Huge input stays bounded and quick.
        val start = System.nanoTime()
        val huge = Svg.parse("<svg width=\"10\" height=\"10\">" + "<rect width=\"1\" height=\"1\"/>".repeat(30_000) + "</svg>")!!
        assertEquals(Svg.MAX_SHAPES, huge.shapes.size)
        val deep = Svg.parse("<svg width=\"10\" height=\"10\">" + "<g>".repeat(10_000) + "<rect width=\"1\" height=\"1\"/>" + "</g>".repeat(10_000) + "</svg>")
        assertNotNull(deep)
        assertTrue("took too long", (System.nanoTime() - start) / 1_000_000 < 10_000)
    }

    // ── Offline downloads with images ────────────────────────────────────────────────────

    private fun occlusionCard(n: Int) = PackCard(
        n.toLong(), 0, 4, listOf("1m", "6m", "10m", "4d"), "", "",
        occlusion = OcclusionCard("img$n.png", if (n % 2 == 0) field else "", n % 3, if (n % 2 == 0) null else "m$n-Q.svg", if (n % 2 == 0) null else "m$n-A.svg",
            "<b>Header $n</b>", listOf("Back Extra" to "e$n"), imageWidth = n * 10, imageHeight = n * 7)
    )

    @Test
    fun downloadsCarryOcclusionCardsAndImages() {
        val rnd = Random(4)
        val media = (0 until 20).map { MediaFile("img$it.png", ByteArray(rnd.nextInt(0, 5000)) { rnd.nextInt().toByte() }) } +
            MediaFile("m1-Q.svg", ioeMask.toByteArray())
        val pack = OfflinePack(1, 2, "IO", 3, (0 until 20).map { occlusionCard(it) }, media)
        val bytes = OfflinePackCodec.encode(pack)
        val back = OfflinePackCodec.decode(bytes)
        assertEquals(pack, back)
        assertArrayEquals(media[5].bytes, back.media[5].bytes)
        // A pack without images or occlusion cards round-trips too, and older ones still read.
        val plain = OfflinePack(9, 2, "plain", 3, listOf(PackCard(1, 0, 4, emptyList(), "q", "a")))
        assertEquals(plain, OfflinePackCodec.decode(OfflinePackCodec.encode(plain)))
    }

    @Test
    fun damagedOrOversizedImagesAreRefused() {
        val rnd = Random(6)
        val pack = OfflinePack(1, 2, "IO", 3, (0 until 5).map { occlusionCard(it) },
            (0 until 5).map { MediaFile("img$it.png", ByteArray(2_000) { k -> (k * 7).toByte() }) })
        val good = OfflinePackCodec.encode(pack)
        repeat(iterations / 5) { i ->
            val bad = when (rnd.nextInt(3)) {
                0 -> good.copyOf(rnd.nextInt(0, good.size))
                1 -> good.copyOf().also { b -> repeat(rnd.nextInt(1, 4)) { b[rnd.nextInt(b.size)] = rnd.nextInt(256).toByte() } }
                else -> good + ByteArray(rnd.nextInt(1, 20))
            }
            try {
                assertEquals("case $i", pack, OfflinePackCodec.decode(bad))
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message, e.message!!.startsWith("Offline pack is damaged"))
            } catch (e: Throwable) {
                fail("case $i threw $e")
            }
        }
        // The same name twice, and too many bytes, are refused when encoding.
        for (media in listOf(
            listOf(MediaFile("a.png", ByteArray(1)), MediaFile("a.png", ByteArray(2))),
            listOf(MediaFile("a.png", ByteArray(OfflinePackCodec.MAX_MEDIA_BYTES + 1)))
        )) {
            try {
                OfflinePackCodec.encode(pack.copy(media = media))
                fail("encoded $media")
            } catch (e: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun aVersionTwoDownloadStillOpens() {
        // Version 2 (deck settings, no images), as phones from before images wrote it.
        val raw = ByteArrayOutputStream()
        DataOutputStream(GZIPOutputStream(raw)).use { out ->
            out.writeInt(0x41575031); out.writeByte(2)
            out.writeLong(5); out.writeLong(6); out.writeLong(7)
            val strings = listOf("Deck", "1m", "", "x {{c1::y}}", "Cloze")
            out.writeInt(strings.size)
            strings.forEach { val b = it.toByteArray(); out.writeInt(b.size); out.write(b) }
            out.writeInt(0)
            out.writeInt(0) // no deck settings
            out.writeInt(1)
            out.writeLong(9); out.writeInt(0); out.writeInt(2)
            out.writeByte(1); out.writeInt(1)
            out.writeInt(2); out.writeInt(2); out.writeInt(3); out.writeInt(1)
            out.writeByte(0)
            out.writeInt(4)
            out.writeInt(-1)
        }
        val p = OfflinePackCodec.decode(raw.toByteArray())
        assertEquals(OfflinePack(5, 6, "Deck", 7, listOf(PackCard(9, 0, 2, listOf("1m"), "", "", "x {{c1::y}}", 1, emptyList(), "Cloze"))), p)
    }
}

/**
 * Android's regex engine (ICU) refuses a bare `{` or `}` that the JVM's accepts, which crashed
 * the Image Occlusion code on the first real device. Every Regex literal in the code is
 * checked here: once escapes and `{n,m}` counts are removed, no brace may be left.
 */
class RegexPortabilityTest {
    @Test
    fun noRegexHasABareBrace() {
        val roots = listOf("src/main/kotlin", "../mobile/src/main/java", "../wear/src/main/java").map { java.io.File(it) }.filter { it.isDirectory }
        assertTrue("no sources found", roots.isNotEmpty())
        val literal = Regex("""Regex\(\s*(""${'"'}(.*?)""${'"'}|"((?:\\.|[^"\\])*)")""", RegexOption.DOT_MATCHES_ALL)
        var checked = 0
        for (file in roots.flatMap { it.walkTopDown().filter { f -> f.extension == "kt" }.toList() }) {
            for (m in literal.findAll(file.readText())) {
                val raw = m.groupValues[2].ifEmpty { m.groupValues[3].replace("\\\\", "\\") }
                val left = raw.replace(Regex("""\\[pP]\{\w+\}"""), "").replace(Regex("""\\."""), "").replace(Regex("""\{\d+(,\d*)?\}"""), "")
                assertFalse("${file.name}: bare brace in ${m.value}", left.contains('{') || left.contains('}'))
                checked++
            }
        }
        assertTrue("found only $checked regexes", checked > 10)
    }
}
