package com.ankiwatch.core

/**
 * Shapes to draw over an image: Image Occlusion masks, or an SVG image. Everything is already
 * flattened to polygons in one coordinate space, [width] × [height], which is stretched onto
 * the image (so a mask written in the image's pixels, or in fractions of it, both fit). The
 * watch only has to draw polygons and text, and tests can ask what covers a point.
 */
data class VectorArt(val width: Float, val height: Float, val shapes: List<VShape>, val texts: List<VText> = emptyList()) {

    /** The topmost shape whose fill covers ([x], [y]) opaquely enough to hide what is under it, or null. */
    fun coverAt(x: Float, y: Float): VShape? =
        shapes.lastOrNull { it.closed && it.fill != null && alpha(it.fill) >= OPAQUE && it.contains(x, y) }

    /** Whether anything here hides what is under it: a mask that hides nothing asks nothing. */
    fun coversSomething(): Boolean = shapes.any { it.closed && it.fill != null && alpha(it.fill) >= OPAQUE && it.pointCount >= 3 }

    companion object {
        /** Fill alpha at or above which a shape counts as hiding what is under it. */
        const val OPAQUE = 0xE0

        fun alpha(argb: Int): Int = (argb ushr 24) and 0xFF
    }
}

/** What a shape is to an occlusion card: the one being asked, another one, or neither. */
enum class ShapeRole { NONE, ACTIVE, INACTIVE }

/**
 * One polygon or polyline. [points] holds x0, y0, x1, y1, … in the art's space. [fill] and
 * [stroke] are ARGB, null for none.
 */
class VShape(
    val points: FloatArray,
    val closed: Boolean,
    val fill: Int?,
    val stroke: Int?,
    val strokeWidth: Float,
    val role: ShapeRole = ShapeRole.NONE,
    /** The cloze number of an occlusion shape, 0 otherwise. */
    val ordinal: Int = 0
) {
    val pointCount: Int get() = points.size / 2

    /** Whether ([x], [y]) is inside the polygon (even–odd rule). */
    fun contains(x: Float, y: Float): Boolean {
        val n = pointCount
        if (n < 3) return false
        var inside = false
        var j = n - 1
        for (i in 0 until n) {
            val xi = points[2 * i]
            val yi = points[2 * i + 1]
            val xj = points[2 * j]
            val yj = points[2 * j + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) inside = !inside
            j = i
        }
        return inside
    }

    /** The average of the corners: inside any convex shape. */
    fun center(): Pair<Float, Float> {
        var sx = 0.0
        var sy = 0.0
        for (i in 0 until pointCount) {
            sx += points[2 * i]
            sy += points[2 * i + 1]
        }
        return (sx / pointCount).toFloat() to (sy / pointCount).toFloat()
    }

    override fun toString(): String = "VShape(${role}, ordinal=$ordinal, ${pointCount} points, fill=${fill?.let { Integer.toHexString(it) }})"
}

/** A label: [x], [y] is the left end of its baseline, [size] the font height, all in the art's space. */
data class VText(val x: Float, val y: Float, val size: Float, val text: String, val color: Int)
