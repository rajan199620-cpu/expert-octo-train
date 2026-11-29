package com.ankiwatch.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Image Occlusion cards: an image with shapes over it. Two kinds reach the watch:
 *
 * - Anki's own Image Occlusion (Anki 23.10 and later, and AnkiDroid): the shapes are written
 *   into the note's Occlusion field as clozes, `{{c2::image-occlusion:rect:left=.1:top=.2:
 *   width=.3:height=.1:oi=1}}`, in fractions of the image (or, from the first versions, in its
 *   pixels). [native] draws them.
 * - The Image Occlusion Enhanced add-on: each card has its own question and answer mask as an
 *   SVG file, drawn over the image as they are ([Svg]).
 *
 * For Anki's own kind, as Anki shows it: on the question side the shapes being asked are
 * covered in red; other shapes are covered in yellow when the note hides them all ("hide all,
 * guess one", `oi=1`) and left open otherwise. On the answer side the asked shapes open,
 * outlined so the eye finds them; the others stay as they were.
 */
object ImageOcclusion {

    const val ACTIVE_FILL = 0xFFFF8E8E.toInt()
    const val INACTIVE_FILL = 0xFFFFEBA2.toInt()
    const val BORDER = 0xFF212121.toInt()
    const val ANSWER_OUTLINE = 0xFFFF3B30.toInt()
    const val TEXT_COLOR = 0xFF000000.toInt()

    private const val MAX_SHAPES = 2_000
    private const val ELLIPSE_STEPS = 48
    // Every brace escaped: Android's regex engine (ICU) rejects a bare "}".
    private val CLOZE = Regex("""\{\{c(\d{1,4})::image-occlusion:([a-zA-Z]+):(.*?)\}\}""", RegexOption.DOT_MATCHES_ALL)

    /** One shape as the note stores it. */
    data class Shape(val ordinal: Int, val kind: String, val props: Map<String, String>)

    /** The shapes in an Occlusion field, in order; text labels have ordinal 0 only if Anki wrote them outside clozes. */
    fun shapes(field: String): List<Shape> {
        val text = Entities.decode(field.replace(Regex("""<[^>]{0,200}>"""), " "))
        val out = ArrayList<Shape>()
        for (m in CLOZE.findAll(text)) {
            if (out.size >= MAX_SHAPES) break
            val ordinal = m.groupValues[1].toIntOrNull() ?: continue
            // A cloze may carry a hint after "::"; it isn't part of the shape.
            val body = m.groupValues[3].substringBefore("::")
            out.add(Shape(ordinal, m.groupValues[2].lowercase(), props(body)))
        }
        return out
    }

    /** "left=.1:top=.2:text=a:b" → {left=.1, top=.2, text=a:b}: a piece without '=' belongs to the value before it. */
    internal fun props(body: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        var lastKey: String? = null
        for (piece in body.split(':')) {
            val eq = piece.indexOf('=')
            val key = if (eq > 0) piece.substring(0, eq).trim() else null
            if (key != null && key.all { it.isLetterOrDigit() || it == '_' || it == '-' }) {
                map[key] = piece.substring(eq + 1)
                lastKey = key
            } else if (lastKey != null) {
                map[lastKey] = map[lastKey] + ":" + piece
            }
        }
        return map
    }

    /**
     * What to draw over the image for card [clozeNumber]'s [revealed] side, or null when the
     * field holds no shapes. [imageWidth] and [imageHeight] are needed only for notes from the
     * first Anki versions, which stored pixels rather than fractions.
     */
    fun native(field: String, clozeNumber: Int, revealed: Boolean, imageWidth: Int = 0, imageHeight: Int = 0): VectorArt? {
        val shapes = shapes(field)
        if (shapes.isEmpty()) return null
        val pixels = usesPixels(shapes)
        val (w, h) = if (pixels) {
            if (imageWidth <= 0 || imageHeight <= 0) return null
            imageWidth.toFloat() to imageHeight.toFloat()
        } else 1f to 1f
        val drawn = ArrayList<VShape>()
        val texts = ArrayList<VText>()
        for (shape in shapes) {
            if (shape.kind == "text") {
                text(shape, h)?.let { texts.add(it) }
                continue
            }
            val active = shape.ordinal == clozeNumber
            val hideInactive = shape.props["oi"] == "1"
            val outline = outline(shape) ?: continue
            when {
                active && !revealed -> drawn.add(VShape(outline, true, ACTIVE_FILL, BORDER, 0.002f * w, ShapeRole.ACTIVE, shape.ordinal))
                active -> drawn.add(VShape(outline, true, null, ANSWER_OUTLINE, 0.006f * w, ShapeRole.ACTIVE, shape.ordinal))
                hideInactive -> drawn.add(VShape(outline, true, INACTIVE_FILL, BORDER, 0.002f * w, ShapeRole.INACTIVE, shape.ordinal))
            }
        }
        return VectorArt(w, h, drawn, texts)
    }

    /** The note's shapes are in pixels when any coordinate is well past 1. */
    internal fun usesPixels(shapes: List<Shape>): Boolean = shapes.any { s ->
        listOf("left", "top", "width", "height", "rx", "ry").any { (s.props[it]?.toFloatOrNull() ?: 0f) > 1.5f } ||
            (s.props["points"]?.let { Svg.numbers(it) }?.any { it > 1.5f } ?: false)
    }

    private fun f(shape: Shape, key: String): Float? = shape.props[key]?.trim()?.toFloatOrNull()?.takeIf { it.isFinite() }

    /** The shape's outline as a polygon, or null if it is malformed. */
    internal fun outline(shape: Shape): FloatArray? {
        val left = f(shape, "left") ?: 0f
        val top = f(shape, "top") ?: 0f
        val pts: FloatArray = when (shape.kind) {
            "rect" -> {
                val w = f(shape, "width") ?: return null
                val h = f(shape, "height") ?: return null
                if (w <= 0f || h <= 0f) return null
                floatArrayOf(left, top, left + w, top, left + w, top + h, left, top + h)
            }
            "ellipse" -> {
                val rx = f(shape, "rx") ?: return null
                val ry = f(shape, "ry") ?: return null
                if (rx <= 0f || ry <= 0f) return null
                // Stored by its bounding box's top-left corner, as the editor draws it.
                val cx = left + rx
                val cy = top + ry
                FloatArray(ELLIPSE_STEPS * 2) { i ->
                    val t = 2 * PI * (i / 2) / ELLIPSE_STEPS
                    if (i % 2 == 0) cx + rx * cos(t).toFloat() else cy + ry * sin(t).toFloat()
                }
            }
            "polygon" -> {
                val raw = shape.props["points"]?.let { Svg.numbers(it) } ?: return null
                if (raw.size < 6) return null
                if (raw.size % 2 == 0) raw else raw.copyOf(raw.size - 1)
            }
            else -> return null
        }
        val angle = f(shape, "angle") ?: 0f
        if (angle != 0f && shape.kind != "polygon") rotate(pts, left, top, angle)
        return pts.takeIf { p -> p.all { it.isFinite() } }
    }

    private fun rotate(pts: FloatArray, ox: Float, oy: Float, degrees: Float) {
        val r = degrees * PI / 180
        val c = cos(r).toFloat()
        val s = sin(r).toFloat()
        for (k in 0 until pts.size / 2) {
            val x = pts[2 * k] - ox
            val y = pts[2 * k + 1] - oy
            pts[2 * k] = ox + x * c - y * s
            pts[2 * k + 1] = oy + x * s + y * c
        }
    }

    private fun text(shape: Shape, artHeight: Float): VText? {
        val text = shape.props["text"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val left = f(shape, "left") ?: return null
        val top = f(shape, "top") ?: return null
        val scale = f(shape, "scale")?.takeIf { it > 0f } ?: 1f
        // Font size as a fraction of the image height; Anki's default is about 4%.
        val size = (f(shape, "fs")?.takeIf { it > 0f } ?: (0.04f * artHeight)) * scale
        return VText(left, top + size, size, text.take(200), TEXT_COLOR)
    }
}

/**
 * An Image Occlusion card as the phone sends it: [image] (a media file name) with shapes over
 * it, from Anki's own Occlusion field ([shapes], the cloze text; [clozeNumber] the one asked)
 * or from the Image Occlusion Enhanced add-on's per-card SVG masks ([questionMask],
 * [answerMask], media file names).
 */
data class OcclusionCard(
    val image: String,
    val shapes: String,
    val clozeNumber: Int,
    val questionMask: String?,
    val answerMask: String?,
    /** Shown above the image on both sides (HTML). */
    val header: String,
    /** (field name, HTML) for the answer side, non-blank only, in model order. */
    val extras: List<Pair<String, String>>,
    /**
     * The image's original size, for notes from the first Anki versions whose shapes are in
     * its pixels (the watch gets a smaller copy); 0 when not needed.
     */
    val imageWidth: Int = 0,
    val imageHeight: Int = 0
) {
    /** Whether the shapes are in the image's pixels rather than fractions of it. */
    val usesPixels: Boolean get() = shapes.isNotBlank() && ImageOcclusion.usesPixels(ImageOcclusion.shapes(shapes))

    /** The media files the card needs: the image and any masks. */
    val media: List<String> get() = listOfNotNull(image, questionMask, answerMask)

    /**
     * What to draw over the image on the [revealed] side, or null for nothing. [svg] reads a
     * mask file's text.
     */
    fun art(revealed: Boolean, svg: (String) -> String?): VectorArt? {
        if (shapes.isNotBlank()) return ImageOcclusion.native(shapes, clozeNumber, revealed, imageWidth, imageHeight)
        val mask = (if (revealed) answerMask else questionMask) ?: return null
        return svg(mask)?.let { Svg.parse(it) }
    }

    /** Whether the question side must hide something: if it can't be drawn, the card can't be asked. */
    val asksSomething: Boolean get() = if (shapes.isNotBlank()) ImageOcclusion.shapes(shapes).any { it.ordinal == clozeNumber && it.kind != "text" } else questionMask != null
}
