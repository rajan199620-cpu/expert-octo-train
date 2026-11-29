package com.ankiwatch.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Reads the part of SVG that Image Occlusion masks and simple diagrams use into [VectorArt]:
 * `rect`, `circle`, `ellipse`, `line`, `polyline`, `polygon`, `path` (every command, curves
 * and arcs flattened) and `text`, inside `g` groups, with `transform`, fill, stroke, opacity
 * and `display`/`visibility` from attributes or `style`. Gradients, patterns, filters, `use`
 * and the like are skipped. Input is untrusted: it never throws and never grows without bound.
 */
object Svg {

    const val MAX_SHAPES = 20_000
    const val MAX_POINTS = 400_000
    const val MAX_DEPTH = 64
    private const val CURVE_STEPS = 12
    private const val ELLIPSE_STEPS = 48

    /** Containers whose contents are never drawn directly. */
    private val SKIPPED = setOf(
        "defs", "clippath", "mask", "symbol", "pattern", "marker", "lineargradient", "radialgradient",
        "filter", "metadata", "foreignobject", "desc", "switch", "style", "script"
    )

    fun parse(svg: String): VectorArt? = try {
        Parser(svg).run()
    } catch (e: RuntimeException) {
        null
    } catch (e: StackOverflowError) {
        null
    }

    private class Paint(
        val fill: Int?,
        val stroke: Int?,
        val strokeWidth: Float,
        val opacity: Float,
        val fillOpacity: Float,
        val strokeOpacity: Float,
        val fontSize: Float,
        val hidden: Boolean
    )

    private class Frame(val name: String, val matrix: Matrix, val paint: Paint, val skipping: Boolean)

    private class Parser(private val s: String) {
        private val shapes = ArrayList<VShape>()
        private val texts = ArrayList<VText>()
        private var points = 0
        private var width = 0f
        private var height = 0f
        private var sawRoot = false
        private val stack = ArrayList<Frame>()

        fun run(): VectorArt? {
            var i = s.indexOf('<')
            var pendingText: Triple<Matrix, Paint, FloatArray>? = null
            val textBuf = StringBuilder()
            while (i in s.indices) {
                val scan = TagScanner.scan(s, i)
                if (scan == null) {
                    i = s.indexOf('<', i + 1)
                    continue
                }
                if (scan is TagScanner.Scan.TagScan) {
                    val tag = scan.tag
                    if (tag.isEnd) {
                        if (tag.name == "text" && pendingText != null) {
                            emitText(pendingText, textBuf.toString())
                            pendingText = null
                            textBuf.setLength(0)
                        }
                        pop(tag.name)
                    } else {
                        if (tag.name == "text") {
                            pendingText = startText(tag)
                            textBuf.setLength(0)
                            if (tag.isSelfClosing) pendingText = null
                        } else {
                            open(tag)
                        }
                    }
                }
                val next = s.indexOf('<', scan.end)
                if (pendingText != null) {
                    val end = if (next < 0) s.length else next
                    if (end > scan.end && textBuf.length < 500) textBuf.append(Entities.decode(s.substring(scan.end, end)))
                }
                i = next
            }
            if (!sawRoot || width <= 0f || height <= 0f || !width.isFinite() || !height.isFinite()) return null
            return VectorArt(width, height, shapes, texts)
        }

        private fun top(): Frame? = stack.lastOrNull()

        private fun pop(name: String) {
            // Close back to the matching element; a stray end tag closes nothing.
            val at = stack.indexOfLast { it.name == name }
            if (at < 0) return
            while (stack.size > at) stack.removeAt(stack.size - 1)
        }

        private fun open(tag: Node.Tag) {
            val parent = top()
            val name = tag.name
            if (name == "svg" && !sawRoot) {
                sawRoot = true
                rootSize(tag)
            }
            if (!sawRoot) return
            val skipping = (parent?.skipping ?: false) || name in SKIPPED
            val paint = paintOf(tag, parent?.paint ?: ROOT_PAINT)
            var matrix = (parent?.matrix ?: rootMatrix)
            tag.attrs["transform"]?.let { t -> parseTransform(t)?.let { matrix = matrix.times(it) } }
            if (!skipping && !paint.hidden) draw(name, tag, matrix, paint)
            val container = !tag.isSelfClosing && name !in LEAVES
            if (container && stack.size < MAX_DEPTH) stack.add(Frame(name, matrix, paint, skipping))
        }

        private var rootMatrix = Matrix.IDENTITY

        private fun rootSize(tag: Node.Tag) {
            val vb = tag.attrs["viewbox"]?.let { numbers(it) }
            val w = length(tag.attrs["width"])
            val h = length(tag.attrs["height"])
            if (vb != null && vb.size == 4 && vb[2] > 0 && vb[3] > 0) {
                width = vb[2]
                height = vb[3]
                rootMatrix = Matrix(1f, 0f, 0f, 1f, -vb[0], -vb[1])
            } else if (w != null && h != null) {
                width = w
                height = h
            }
        }

        private fun draw(name: String, tag: Node.Tag, m: Matrix, p: Paint) {
            val a = tag.attrs
            when (name) {
                "rect" -> {
                    val x = num(a["x"]) ?: 0f
                    val y = num(a["y"]) ?: 0f
                    val w = num(a["width"]) ?: return
                    val h = num(a["height"]) ?: return
                    if (w <= 0f || h <= 0f) return
                    add(floatArrayOf(x, y, x + w, y, x + w, y + h, x, y + h), true, m, p)
                }
                "circle" -> {
                    val r = num(a["r"]) ?: return
                    ellipse(num(a["cx"]) ?: 0f, num(a["cy"]) ?: 0f, r, r, m, p)
                }
                "ellipse" -> ellipse(num(a["cx"]) ?: 0f, num(a["cy"]) ?: 0f, num(a["rx"]) ?: return, num(a["ry"]) ?: return, m, p)
                "line" -> add(
                    floatArrayOf(num(a["x1"]) ?: 0f, num(a["y1"]) ?: 0f, num(a["x2"]) ?: 0f, num(a["y2"]) ?: 0f),
                    false, m, p
                )
                "polyline", "polygon" -> {
                    val pts = numbers(a["points"].orEmpty()) ?: return
                    val even = if (pts.size % 2 == 0) pts else pts.copyOf(pts.size - 1)
                    if (even.size >= 4) add(even, name == "polygon", m, p)
                }
                "path" -> path(a["d"].orEmpty(), m, p)
            }
        }

        private fun ellipse(cx: Float, cy: Float, rx: Float, ry: Float, m: Matrix, p: Paint) {
            if (rx <= 0f || ry <= 0f) return
            val pts = FloatArray(ELLIPSE_STEPS * 2)
            for (k in 0 until ELLIPSE_STEPS) {
                val t = 2 * PI * k / ELLIPSE_STEPS
                pts[2 * k] = cx + rx * cos(t).toFloat()
                pts[2 * k + 1] = cy + ry * sin(t).toFloat()
            }
            add(pts, true, m, p)
        }

        private fun add(pts: FloatArray, closed: Boolean, m: Matrix, p: Paint) {
            if (shapes.size >= MAX_SHAPES || points + pts.size / 2 > MAX_POINTS) return
            val out = FloatArray(pts.size)
            for (k in 0 until pts.size / 2) {
                val x = pts[2 * k]
                val y = pts[2 * k + 1]
                out[2 * k] = m.a * x + m.c * y + m.e
                out[2 * k + 1] = m.b * x + m.d * y + m.f
                if (!out[2 * k].isFinite() || !out[2 * k + 1].isFinite()) return
            }
            val fill = if (closed) p.fill?.let { withAlpha(it, p.opacity * p.fillOpacity) } else null
            val stroke = p.stroke?.let { withAlpha(it, p.opacity * p.strokeOpacity) }
            if (fill == null && stroke == null) return
            points += out.size / 2
            shapes.add(VShape(out, closed, fill, stroke, p.strokeWidth * m.scale()))
        }

        private fun startText(tag: Node.Tag): Triple<Matrix, Paint, FloatArray>? {
            val parent = top()
            if (!sawRoot || parent?.skipping == true) return null
            val paint = paintOf(tag, parent?.paint ?: ROOT_PAINT)
            if (paint.hidden) return null
            var matrix = parent?.matrix ?: rootMatrix
            tag.attrs["transform"]?.let { t -> parseTransform(t)?.let { matrix = matrix.times(it) } }
            val x = numbers(tag.attrs["x"].orEmpty())?.firstOrNull() ?: 0f
            val y = numbers(tag.attrs["y"].orEmpty())?.firstOrNull() ?: 0f
            return Triple(matrix, paint, floatArrayOf(x, y))
        }

        private fun emitText(t: Triple<Matrix, Paint, FloatArray>, raw: String) {
            val text = raw.collapseSpaces()
            if (text.isEmpty() || texts.size >= MAX_SHAPES) return
            val (m, p, xy) = t
            val color = p.fill?.let { withAlpha(it, p.opacity * p.fillOpacity) } ?: return
            val x = m.a * xy[0] + m.c * xy[1] + m.e
            val y = m.b * xy[0] + m.d * xy[1] + m.f
            val size = p.fontSize * m.scale()
            if (!x.isFinite() || !y.isFinite() || !size.isFinite() || size <= 0f) return
            texts.add(VText(x, y, size, text.take(200), color))
        }

        // ── Paths ────────────────────────────────────────────────────────────────────────

        private fun path(d: String, m: Matrix, p: Paint) {
            val tokens = PathTokens(d)
            val current = ArrayList<Float>()
            var x = 0f
            var y = 0f
            var startX = 0f
            var startY = 0f
            var lastCtrlX = 0f
            var lastCtrlY = 0f
            var lastCmd = ' '
            var cmd = ' '
            fun flush(closed: Boolean) {
                // SVG fills an open subpath as if it were closed: a mask drawn without a
                // final Z must still cover what is under it.
                if (current.size >= 4) add(current.toFloatArray(), closed || p.fill != null, m, p)
                current.clear()
            }
            fun lineTo(nx: Float, ny: Float) {
                if (current.isEmpty()) {
                    current.add(x); current.add(y)
                }
                current.add(nx); current.add(ny)
                x = nx; y = ny
            }
            var guard = 0
            while (tokens.hasMore() && guard++ < MAX_POINTS) {
                val c = tokens.command()
                if (c != null) cmd = c else if (cmd == ' ') return
                val rel = cmd.isLowerCase()
                val ox = if (rel) x else 0f
                val oy = if (rel) y else 0f
                when (cmd.uppercaseChar()) {
                    'M' -> {
                        flush(false)
                        x = ox + (tokens.number() ?: return)
                        y = oy + (tokens.number() ?: return)
                        startX = x; startY = y
                        current.add(x); current.add(y)
                        // Further pairs after a moveto are linetos.
                        cmd = if (rel) 'l' else 'L'
                    }
                    'L' -> lineTo(ox + (tokens.number() ?: return), oy + (tokens.number() ?: return))
                    'H' -> lineTo((if (rel) x else 0f) + (tokens.number() ?: return), y)
                    'V' -> lineTo(x, (if (rel) y else 0f) + (tokens.number() ?: return))
                    'C' -> {
                        val x1 = ox + (tokens.number() ?: return); val y1 = oy + (tokens.number() ?: return)
                        val x2 = ox + (tokens.number() ?: return); val y2 = oy + (tokens.number() ?: return)
                        val ex = ox + (tokens.number() ?: return); val ey = oy + (tokens.number() ?: return)
                        cubic(x, y, x1, y1, x2, y2, ex, ey, ::lineTo)
                        lastCtrlX = x2; lastCtrlY = y2
                    }
                    'S' -> {
                        val x1 = if (lastCmd.uppercaseChar() in "CS") 2 * x - lastCtrlX else x
                        val y1 = if (lastCmd.uppercaseChar() in "CS") 2 * y - lastCtrlY else y
                        val x2 = ox + (tokens.number() ?: return); val y2 = oy + (tokens.number() ?: return)
                        val ex = ox + (tokens.number() ?: return); val ey = oy + (tokens.number() ?: return)
                        cubic(x, y, x1, y1, x2, y2, ex, ey, ::lineTo)
                        lastCtrlX = x2; lastCtrlY = y2
                    }
                    'Q' -> {
                        val x1 = ox + (tokens.number() ?: return); val y1 = oy + (tokens.number() ?: return)
                        val ex = ox + (tokens.number() ?: return); val ey = oy + (tokens.number() ?: return)
                        quad(x, y, x1, y1, ex, ey, ::lineTo)
                        lastCtrlX = x1; lastCtrlY = y1
                    }
                    'T' -> {
                        val x1 = if (lastCmd.uppercaseChar() in "QT") 2 * x - lastCtrlX else x
                        val y1 = if (lastCmd.uppercaseChar() in "QT") 2 * y - lastCtrlY else y
                        val ex = ox + (tokens.number() ?: return); val ey = oy + (tokens.number() ?: return)
                        quad(x, y, x1, y1, ex, ey, ::lineTo)
                        lastCtrlX = x1; lastCtrlY = y1
                    }
                    'A' -> {
                        val rx = tokens.number() ?: return; val ry = tokens.number() ?: return
                        val rot = tokens.number() ?: return
                        val large = tokens.flag() ?: return; val sweep = tokens.flag() ?: return
                        val ex = ox + (tokens.number() ?: return); val ey = oy + (tokens.number() ?: return)
                        arc(x, y, rx, ry, rot, large, sweep, ex, ey, ::lineTo)
                    }
                    'Z' -> {
                        if (current.isNotEmpty()) {
                            flush(true)
                        }
                        x = startX; y = startY
                        current.add(x); current.add(y)
                        cmd = ' '
                    }
                    else -> return
                }
                lastCmd = cmd
                if (cmd == ' ') {
                    // After Z a new command must follow; a stray number ends the path.
                    if (tokens.hasMore() && tokens.peekIsNumber()) return
                }
            }
            flush(false)
        }

        private fun cubic(x0: Float, y0: Float, x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float, line: (Float, Float) -> Unit) {
            for (k in 1..CURVE_STEPS) {
                val t = k / CURVE_STEPS.toFloat()
                val u = 1 - t
                line(
                    u * u * u * x0 + 3 * u * u * t * x1 + 3 * u * t * t * x2 + t * t * t * x3,
                    u * u * u * y0 + 3 * u * u * t * y1 + 3 * u * t * t * y2 + t * t * t * y3
                )
            }
        }

        private fun quad(x0: Float, y0: Float, x1: Float, y1: Float, x2: Float, y2: Float, line: (Float, Float) -> Unit) {
            for (k in 1..CURVE_STEPS) {
                val t = k / CURVE_STEPS.toFloat()
                val u = 1 - t
                line(u * u * x0 + 2 * u * t * x1 + t * t * x2, u * u * y0 + 2 * u * t * y1 + t * t * y2)
            }
        }

        /** An elliptical arc, by the SVG spec's endpoint-to-centre conversion (F.6.5). */
        private fun arc(
            x0: Float, y0: Float, rxIn: Float, ryIn: Float, rotDeg: Float, large: Boolean, sweep: Boolean,
            x: Float, y: Float, line: (Float, Float) -> Unit
        ) {
            var rx = abs(rxIn).toDouble()
            var ry = abs(ryIn).toDouble()
            if (rx == 0.0 || ry == 0.0 || (x0 == x && y0 == y)) {
                line(x, y)
                return
            }
            val phi = rotDeg * PI / 180
            val cosP = cos(phi)
            val sinP = sin(phi)
            val dx = (x0 - x) / 2.0
            val dy = (y0 - y) / 2.0
            val x1p = cosP * dx + sinP * dy
            val y1p = -sinP * dx + cosP * dy
            val lambda = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry)
            if (lambda > 1) {
                rx *= sqrt(lambda)
                ry *= sqrt(lambda)
            }
            val num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
            val den = rx * rx * y1p * y1p + ry * ry * x1p * x1p
            var coef = if (den == 0.0) 0.0 else sqrt(max(0.0, num / den))
            if (large == sweep) coef = -coef
            val cxp = coef * rx * y1p / ry
            val cyp = -coef * ry * x1p / rx
            val cx = cosP * cxp - sinP * cyp + (x0 + x) / 2.0
            val cy = sinP * cxp + cosP * cyp + (y0 + y) / 2.0
            fun angle(ux: Double, uy: Double, vx: Double, vy: Double): Double = atan2(ux * vy - uy * vx, ux * vx + uy * vy)
            val theta1 = angle(1.0, 0.0, (x1p - cxp) / rx, (y1p - cyp) / ry)
            var delta = angle((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry)
            if (!sweep && delta > 0) delta -= 2 * PI
            if (sweep && delta < 0) delta += 2 * PI
            if (!delta.isFinite() || !cx.isFinite() || !cy.isFinite()) {
                line(x, y)
                return
            }
            val steps = max(2, (abs(delta) / (2 * PI) * ELLIPSE_STEPS).toInt())
            for (k in 1..steps) {
                val t = theta1 + delta * k / steps
                if (k == steps) line(x, y) else line(
                    (cx + rx * cos(t) * cosP - ry * sin(t) * sinP).toFloat(),
                    (cy + rx * cos(t) * sinP + ry * sin(t) * cosP).toFloat()
                )
            }
        }

        // ── Paint ────────────────────────────────────────────────────────────────────────

        private fun paintOf(tag: Node.Tag, parent: Paint): Paint {
            val props = HashMap<String, String>()
            for (key in PAINT_KEYS) tag.attrs[key]?.let { props[key] = it }
            tag.attrs["style"]?.split(';')?.forEach { decl ->
                val colon = decl.indexOf(':')
                if (colon > 0) {
                    val k = decl.substring(0, colon).trim().lowercase()
                    if (k in PAINT_KEYS) props[k] = decl.substring(colon + 1).trim()
                }
            }
            fun color(key: String, inherited: Int?): Int? {
                val v = props[key]?.trim() ?: return inherited
                if (v.equals("inherit", ignoreCase = true)) return inherited
                return parseColor(v) ?: if (v.startsWith("url(")) 0xFF888888.toInt() else null
            }
            fun fraction(key: String, inherited: Float): Float =
                props[key]?.let { v -> parsePercentOrNumber(v)?.coerceIn(0f, 1f) } ?: inherited
            val hidden = parent.hidden ||
                props["display"]?.trim().equals("none", ignoreCase = true) ||
                props["visibility"]?.trim()?.lowercase() in setOf("hidden", "collapse")
            return Paint(
                fill = color("fill", parent.fill),
                stroke = color("stroke", parent.stroke),
                strokeWidth = props["stroke-width"]?.let { length(it) }?.coerceIn(0f, 1e6f) ?: parent.strokeWidth,
                // Group opacity multiplies down; fill and stroke opacity are inherited as set.
                opacity = parent.opacity * (props["opacity"]?.let { parsePercentOrNumber(it) }?.coerceIn(0f, 1f) ?: 1f),
                fillOpacity = fraction("fill-opacity", parent.fillOpacity),
                strokeOpacity = fraction("stroke-opacity", parent.strokeOpacity),
                fontSize = props["font-size"]?.let { length(it) }?.takeIf { it > 0f && it < 1e6f } ?: parent.fontSize,
                hidden = hidden
            )
        }
    }

    private val LEAVES = setOf("rect", "circle", "ellipse", "line", "polyline", "polygon", "path", "image", "use")
    private val PAINT_KEYS = setOf(
        "fill", "stroke", "stroke-width", "opacity", "fill-opacity", "stroke-opacity", "display", "visibility", "font-size"
    )
    private val ROOT_PAINT = Paint(0xFF000000.toInt(), null, 1f, 1f, 1f, 1f, 16f, false)

    private fun withAlpha(argb: Int, factor: Float): Int? {
        val a = (VectorArt.alpha(argb) * factor).toInt().coerceIn(0, 255)
        if (a == 0) return null
        return (a shl 24) or (argb and 0xFFFFFF)
    }

    // ── Values ───────────────────────────────────────────────────────────────────────────

    private val NUMBER = Regex("""[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?""")

    /** Every number in [s] (lists separated by commas and/or spaces), or null if one is out of range. */
    internal fun numbers(s: String): FloatArray? {
        if (s.length > 2_000_000) return null
        val out = ArrayList<Float>()
        for (m in NUMBER.findAll(s)) {
            val v = m.value.toFloatOrNull() ?: return null
            if (!v.isFinite()) return null
            out.add(v)
            if (out.size > MAX_POINTS * 2) return null
        }
        return out.toFloatArray()
    }

    private fun num(s: String?): Float? = s?.let { length(it) }

    /** A length such as "12", "12px", "1.5e2" (units other than px are read as user units). */
    internal fun length(s: String?): Float? {
        if (s == null) return null
        val m = NUMBER.find(s.trim()) ?: return null
        if (m.range.first != 0) return null
        val v = m.value.toFloatOrNull() ?: return null
        return v.takeIf { it.isFinite() }
    }

    private fun parsePercentOrNumber(v: String): Float? {
        val t = v.trim()
        return if (t.endsWith("%")) length(t.dropLast(1))?.div(100f) else length(t)
    }

    private val NAMED = mapOf(
        "black" to 0x000000, "white" to 0xFFFFFF, "red" to 0xFF0000, "green" to 0x008000, "blue" to 0x0000FF,
        "yellow" to 0xFFFF00, "orange" to 0xFFA500, "gray" to 0x808080, "grey" to 0x808080, "silver" to 0xC0C0C0,
        "maroon" to 0x800000, "purple" to 0x800080, "fuchsia" to 0xFF00FF, "magenta" to 0xFF00FF, "lime" to 0x00FF00,
        "olive" to 0x808000, "navy" to 0x000080, "teal" to 0x008080, "aqua" to 0x00FFFF, "cyan" to 0x00FFFF,
        "pink" to 0xFFC0CB, "brown" to 0xA52A2A, "gold" to 0xFFD700, "lightgray" to 0xD3D3D3, "darkgray" to 0xA9A9A9
    )

    /** An ARGB colour, or null for `none`/`transparent`/anything unreadable. */
    internal fun parseColor(v: String): Int? {
        val t = v.trim().lowercase()
        if (t.isEmpty() || t == "none" || t == "transparent") return null
        if (t == "currentcolor") return 0xFF000000.toInt()
        NAMED[t]?.let { return (0xFF shl 24) or it }
        if (t.startsWith("#")) {
            val hex = t.substring(1)
            if (hex.any { Character.digit(it, 16) < 0 }) return null
            return when (hex.length) {
                3 -> (0xFF shl 24) or hex.map { Character.digit(it, 16) * 17 }.let { (r, g, b) -> (r shl 16) or (g shl 8) or b }
                4 -> hex.map { Character.digit(it, 16) * 17 }.let { (r, g, b, a) -> (a shl 24) or (r shl 16) or (g shl 8) or b }
                6 -> (0xFF shl 24) or hex.toInt(16)
                8 -> hex.substring(6, 8).toInt(16).shl(24) or hex.substring(0, 6).toInt(16)
                else -> null
            }
        }
        if (t.startsWith("rgb")) {
            val open = t.indexOf('(')
            val close = t.indexOf(')')
            if (open < 0 || close < open) return null
            val parts = t.substring(open + 1, close).split(',', ' ', '/').filter { it.isNotBlank() }
            if (parts.size < 3) return null
            fun channel(p: String): Int? = if (p.endsWith("%")) length(p.dropLast(1))?.let { (it * 2.55f).toInt() } else length(p)?.toInt()
            val r = channel(parts[0])?.coerceIn(0, 255) ?: return null
            val g = channel(parts[1])?.coerceIn(0, 255) ?: return null
            val b = channel(parts[2])?.coerceIn(0, 255) ?: return null
            val a = parts.getOrNull(3)?.let { parsePercentOrNumber(it) }?.coerceIn(0f, 1f) ?: 1f
            return ((a * 255).toInt() shl 24) or (r shl 16) or (g shl 8) or b
        }
        return null
    }

    internal class Matrix(val a: Float, val b: Float, val c: Float, val d: Float, val e: Float, val f: Float) {
        fun times(o: Matrix) = Matrix(
            a * o.a + c * o.b, b * o.a + d * o.b,
            a * o.c + c * o.d, b * o.c + d * o.d,
            a * o.e + c * o.f + e, b * o.e + d * o.f + f
        )

        fun scale(): Float = sqrt(abs(a * d - b * c)).takeIf { it.isFinite() } ?: 1f

        companion object {
            val IDENTITY = Matrix(1f, 0f, 0f, 1f, 0f, 0f)
        }
    }

    private val TRANSFORM = Regex("""(matrix|translate|scale|rotate|skewx|skewy)\s*\(([^)]*)\)""", RegexOption.IGNORE_CASE)

    internal fun parseTransform(s: String): Matrix? {
        if (s.length > 10_000) return null
        var m = Matrix.IDENTITY
        for (match in TRANSFORM.findAll(s)) {
            val v = numbers(match.groupValues[2]) ?: return null
            val t = when (match.groupValues[1].lowercase()) {
                "matrix" -> if (v.size == 6) Matrix(v[0], v[1], v[2], v[3], v[4], v[5]) else return null
                "translate" -> Matrix(1f, 0f, 0f, 1f, v.getOrElse(0) { 0f }, v.getOrElse(1) { 0f })
                "scale" -> {
                    val sx = v.getOrElse(0) { 1f }
                    Matrix(sx, 0f, 0f, v.getOrElse(1) { sx }, 0f, 0f)
                }
                "rotate" -> {
                    val r = v.getOrElse(0) { 0f } * PI.toFloat() / 180f
                    val rot = Matrix(cos(r), sin(r), -sin(r), cos(r), 0f, 0f)
                    if (v.size >= 3) Matrix(1f, 0f, 0f, 1f, v[1], v[2]).times(rot).times(Matrix(1f, 0f, 0f, 1f, -v[1], -v[2])) else rot
                }
                "skewx" -> Matrix(1f, 0f, tan(v.getOrElse(0) { 0f } * PI.toFloat() / 180f), 1f, 0f, 0f)
                "skewy" -> Matrix(1f, tan(v.getOrElse(0) { 0f } * PI.toFloat() / 180f), 0f, 1f, 0f, 0f)
                else -> return null
            }
            m = m.times(t)
        }
        return m
    }

    private fun String.collapseSpaces(): String = trim().replace(Regex("""\s+"""), " ")

    /** Reads a path's `d`: commands, numbers and arc flags in any of SVG's spellings. */
    private class PathTokens(private val d: String) {
        private var i = 0

        private fun skip() {
            while (i < d.length && (d[i].isWhitespace() || d[i] == ',')) i++
        }

        fun hasMore(): Boolean {
            skip()
            return i < d.length
        }

        fun peekIsNumber(): Boolean {
            skip()
            return i < d.length && (d[i].isDigit() || d[i] in "+-.")
        }

        fun command(): Char? {
            skip()
            if (i < d.length && d[i].isLetter()) {
                val c = d[i]
                i++
                return if (c.uppercaseChar() in "MLHVCSQTAZ") c else ' '.also { i = d.length }
            }
            return null
        }

        fun number(): Float? {
            skip()
            val m = NUMBER.find(d, i)?.takeIf { it.range.first == i } ?: return null
            i = m.range.last + 1
            return m.value.toFloatOrNull()?.takeIf { it.isFinite() }
        }

        fun flag(): Boolean? {
            skip()
            if (i >= d.length) return null
            val c = d[i]
            if (c != '0' && c != '1') return null
            i++
            return c == '1'
        }
    }
}
