package com.ankiwear.wear.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.ankiwatch.core.ImageSources
import com.ankiwatch.core.MediaName
import com.ankiwatch.core.OcclusionCard
import com.ankiwatch.core.Svg
import com.ankiwatch.core.VectorArt
import com.ankiwear.wear.media.ImageStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

object ImageTags {
    const val IMAGE = "media-image"
    const val MISSING = "media-missing"
    const val OCCLUSION = "occlusion"
    const val MASK_MISSING = "occlusion-mask-missing"
    const val ZOOM = "zoom-viewer"
    const val ZOOM_CLOSE = "zoom-close"
}

/** Longest side, in px, an image is decoded to on the watch: enough to zoom in a little. */
private const val DECODE_SIDE = 960

/** What a picture is once loaded. */
sealed class Picture {
    abstract val width: Int
    abstract val height: Int

    class Raster(val bitmap: ImageBitmap) : Picture() {
        override val width get() = bitmap.width
        override val height get() = bitmap.height
    }

    /** An SVG image, drawn from its shapes. */
    class Vector(val art: VectorArt) : Picture() {
        override val width get() = max(1, art.width.toInt())
        override val height get() = max(1, art.height.toInt())
    }

    object Missing : Picture() {
        override val width = 1
        override val height = 1
    }

    object Loading : Picture() {
        override val width = 1
        override val height = 1
    }
}

/** Loads [name] from the watch's image store, again whenever the store gets a new image. */
@Composable
fun rememberPicture(name: String): Picture {
    val store = ImageStore.get(LocalContext.current)
    val version by store.version.collectAsState()
    val picture by produceState<Picture>(Picture.Loading, name, version) {
        value = withContext(Dispatchers.IO) { loadPicture(store, name) }
    }
    return picture
}

internal fun loadPicture(store: ImageStore, src: String): Picture {
    for (name in MediaName.candidates(src).ifEmpty { listOf(src) }) {
        if (!store.has(name)) continue
        if (MediaName.isSvg(MediaName.percentDecode(name) ?: name)) {
            val art = store.text(name)?.let { Svg.parse(it) } ?: continue
            return Picture.Vector(art)
        }
        val bitmap: Bitmap = store.bitmap(name, DECODE_SIDE) ?: continue
        return Picture.Raster(bitmap.asImageBitmap())
    }
    return Picture.Missing
}

/**
 * An image from a card, full width, with [art] drawn over it. Tapping it calls [onClick]
 * (to zoom). While the image isn't on the watch a short note says so instead.
 */
@Composable
fun CardImage(name: String, art: VectorArt?, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val picture = rememberPicture(name)
    // The caller's modifier (and test tag) on a box of its own, so the picture's tag never clashes with it.
    Box(modifier.fillMaxWidth()) {
        when (picture) {
            Picture.Loading -> Box(Modifier.fillMaxWidth().aspectRatio(2f))
            Picture.Missing -> Text(
                // It may never come: the phone only has the images of its last import, and a
                // picture from the web only once the phone could download it.
                text = if (ImageSources.isWebName(name)) {
                    "🖼 A picture from the web: the phone hasn't downloaded it yet. Open the deck again with the phone online."
                } else {
                    "🖼 Image not on the watch yet. Still missing later? Import a new export in the phone app."
                },
                fontSize = 11.sp,
                color = MaterialTheme.colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag(ImageTags.MISSING)
            )
            else -> {
                // Very tall images are shown letterboxed rather than taking several screens.
                val aspect = (picture.width.toFloat() / picture.height).coerceIn(0.6f, 4f)
                var m = Modifier.fillMaxWidth().aspectRatio(aspect)
                if (onClick != null) m = m.clickable(onClick = onClick)
                Canvas(m.testTag(ImageTags.IMAGE).semantics { contentDescription = name }) { drawPicture(picture, art) }
            }
        }
    }
}

/** An occlusion card's shapes for one side: still being read, or read (null: nothing to draw). */
private sealed class Mask {
    object Loading : Mask()
    class Ready(val art: VectorArt?) : Mask()
}

/**
 * An Image Occlusion card's image with its shapes for the [revealed] side. On the question
 * side the image is never shown without a mask that hides something: if the mask can't be
 * drawn (its file hasn't reached the watch, or it holds nothing this app can draw), a note
 * says so instead, since the bare image would give the answer away. Masks are read and
 * parsed off the main thread.
 */
@Composable
fun OcclusionImage(card: OcclusionCard, revealed: Boolean, modifier: Modifier = Modifier, onOpen: (VectorArt?) -> Unit) {
    val store = ImageStore.get(LocalContext.current)
    val version by store.version.collectAsState()
    // Reset only for another card or side; a new image arriving keeps what is shown meanwhile.
    val mask = remember(card, revealed) { mutableStateOf<Mask>(Mask.Loading) }
    LaunchedEffect(card, revealed, version) {
        mask.value = Mask.Ready(withContext(Dispatchers.IO) { card.art(revealed) { store.text(it) } })
    }
    when (val m = mask.value) {
        Mask.Loading -> Box(modifier.fillMaxWidth().aspectRatio(2f))
        is Mask.Ready -> {
            val art = m.art
            if (!revealed && card.asksSomething && art?.coversSomething() != true) {
                Text(
                    text = "This card's mask isn't on the watch, so its image stays hidden. Show the answer, or open the deck with the phone nearby. Still missing then? Import a new export in the phone app.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = modifier.fillMaxWidth().padding(vertical = 6.dp).testTag(ImageTags.MASK_MISSING)
                )
            } else {
                CardImage(card.image, art, modifier.testTag(ImageTags.OCCLUSION)) { onOpen(art) }
            }
        }
    }
}

/** Draws [picture] fitted inside the canvas, on white (diagrams are often transparent), with [art] over it. */
fun DrawScope.drawPicture(picture: Picture, art: VectorArt?) {
    val dst = fit(picture.width, picture.height, size) ?: return
    drawRect(Color.White, topLeft = dst.topLeft, size = dst.size)
    clipRect(dst.left, dst.top, dst.right, dst.bottom) {
        when (picture) {
            is Picture.Raster -> drawImage(
                picture.bitmap,
                dstOffset = IntOffset(dst.left.toInt(), dst.top.toInt()),
                dstSize = IntSize(dst.width.toInt().coerceAtLeast(1), dst.height.toInt().coerceAtLeast(1))
            )
            is Picture.Vector -> drawArt(picture.art, dst)
            else -> Unit
        }
        if (art != null) drawArt(art, dst)
    }
}

/** [w]×[h] scaled to fit inside [box], centred; null for an empty box. */
internal fun fit(w: Int, h: Int, box: Size): Rect? {
    if (box.width <= 0f || box.height <= 0f || w <= 0 || h <= 0) return null
    val scale = min(box.width / w, box.height / h)
    val dw = w * scale
    val dh = h * scale
    val left = (box.width - dw) / 2
    val top = (box.height - dh) / 2
    return Rect(left, top, left + dw, top + dh)
}

/** [art]'s shapes and labels, its space stretched onto [dst]. */
fun DrawScope.drawArt(art: VectorArt, dst: Rect) {
    if (art.width <= 0f || art.height <= 0f) return
    val sx = dst.width / art.width
    val sy = dst.height / art.height
    for (shape in art.shapes) {
        val n = shape.pointCount
        if (n < 2) continue
        val path = Path()
        path.moveTo(dst.left + shape.points[0] * sx, dst.top + shape.points[1] * sy)
        for (k in 1 until n) path.lineTo(dst.left + shape.points[2 * k] * sx, dst.top + shape.points[2 * k + 1] * sy)
        if (shape.closed) path.close()
        shape.fill?.let { drawPath(path, Color(it)) }
        shape.stroke?.let { drawPath(path, Color(it), style = Stroke(width = max(1f, shape.strokeWidth * min(sx, sy)))) }
    }
    if (art.texts.isEmpty()) return
    drawIntoCanvas { canvas ->
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        for (t in art.texts) {
            paint.textSize = max(6f, t.size * sy)
            // A light halo keeps a label readable on any picture.
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeWidth = paint.textSize / 6
            paint.color = android.graphics.Color.WHITE
            canvas.nativeCanvas.drawText(t.text, dst.left + t.x * sx, dst.top + t.y * sy, paint)
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = t.color
            canvas.nativeCanvas.drawText(t.text, dst.left + t.x * sx, dst.top + t.y * sy, paint)
        }
    }
}

/** What the zoom view shows: an image and what is drawn over it. */
data class ZoomTarget(val image: String, val art: VectorArt?)

/**
 * A picture on the whole screen, to read small labels: pinch or turn the bezel/crown to zoom,
 * drag to move around, double-tap to zoom in or back out. ✕ (or the side button) closes it.
 */
@Composable
fun ZoomViewer(target: ZoomTarget, onClose: () -> Unit) {
    val picture = rememberPicture(target.image)
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val focus = remember { FocusRequester() }
    fun clamp(o: Offset, s: Float): Offset {
        val maxX = size.width * (s - 1) / 2
        val maxY = size.height * (s - 1) / 2
        return Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { size = it }
            .onRotaryScrollEvent { e ->
                scale = (scale * (1f + e.verticalScrollPixels / 400f)).coerceIn(MIN_ZOOM, MAX_ZOOM)
                offset = clamp(offset, scale)
                true
            }
            .focusRequester(focus)
            .focusable()
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, _ ->
                    scale = (scale * zoom).coerceIn(MIN_ZOOM, MAX_ZOOM)
                    offset = clamp(offset + pan, scale)
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = {
                    scale = if (scale > 1.5f) 1f else 2.5f
                    offset = Offset.Zero
                })
            }
            .testTag(ImageTags.ZOOM)
    ) {
        if (picture !is Picture.Loading && picture !is Picture.Missing) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    }
            ) { drawPicture(picture, target.art) }
        } else if (picture is Picture.Missing) {
            Text("Image not on the watch yet", fontSize = 12.sp, modifier = Modifier.align(Alignment.Center))
        }
        CompactChip(
            onClick = onClose,
            colors = ChipDefaults.secondaryChipColors(),
            label = { Text("✕", fontSize = 12.sp) },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 6.dp)
                .background(Color(0x66000000), RoundedCornerShape(50))
                .testTag(ImageTags.ZOOM_CLOSE)
        )
    }
    LaunchedEffect(Unit) {
        try {
            focus.requestFocus()
        } catch (e: IllegalStateException) {
            // Not attached yet in some tests; the bezel then just doesn't zoom.
        }
    }
}

private const val MIN_ZOOM = 1f
private const val MAX_ZOOM = 6f
