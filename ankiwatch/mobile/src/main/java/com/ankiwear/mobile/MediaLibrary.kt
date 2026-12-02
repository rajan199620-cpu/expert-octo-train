package com.ankiwear.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.Log
import com.ankiwatch.core.MediaFile
import com.ankiwatch.core.MediaName
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.MessageDigest

/**
 * Where the phone finds the images cards show, and how they are made ready for the watch.
 *
 * Three places, in this order:
 * - images imported from an Anki export ([MediaImport]) into the app's own folder;
 * - a folder the user linked once with the system picker: AnkiDroid's folder when it lives
 *   in shared storage (`/storage/emulated/0/AnkiDroid`), read live from its collection.media;
 * - pictures written into a card or given as a web address ([CardImages]), downloaded then.
 *
 * AnkiDroid's own content provider can't hand out media, and its default folder
 * (Android/data/com.ichi2.anki) can't be read by any other app, hence these two.
 *
 * For the watch, raster images are shrunk to [MAX_SIDE] px on the long side and sent as WebP;
 * SVG files go as they are (the watch draws them). Results are cached by name and source size.
 */
class MediaLibrary(private val context: Context) {

    private val prefs = context.getSharedPreferences("media", Context.MODE_PRIVATE)
    val importedDir: File = File(context.filesDir, "media")
    private val cacheDir = File(context.cacheDir, "watch-media")
    val cardImages = CardImages.of(context)

    var linkedFolder: Uri?
        get() = prefs.getString(KEY_TREE, null)?.let { Uri.parse(it) }
        set(value) {
            prefs.edit().apply { if (value == null) remove(KEY_TREE) else putString(KEY_TREE, value.toString()) }.apply()
        }

    /** How many images have been imported. */
    fun importedCount(): Int = importedDir.listFiles()?.count { it.isFile && !it.name.startsWith(".") } ?: 0

    /** Forgets every imported image and every prepared copy. */
    fun clearImported() {
        importedDir.listFiles()?.forEach { it.delete() }
        cardImages.clear()
        clearPrepared()
    }

    fun clearPrepared() {
        cacheDir.listFiles()?.forEach { it.delete() }
    }

    /**
     * The file [src] (an `<img src>` value) names, ready for the watch, or null when it can't
     * be found or read. A picture from the web is downloaded until [deadline]. Never throws.
     */
    fun forWatch(src: String, deadline: Long = 0L): MediaFile? = try {
        prepare(src, deadline)
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't prepare $src for the watch", e)
        null
    } catch (e: OutOfMemoryError) {
        Log.w(TAG, "Out of memory preparing $src", e)
        null
    }

    /**
     * The images [cards] need, card by card, within [budget] bytes: each card's files together
     * or not at all ([MediaBudget]). Pictures from the web are downloaded for up to
     * [downloadMs] in all; those not downloaded by then come with a later request.
     */
    fun forWatch(cards: List<CardData>, budget: Long, downloadMs: Long = 0L): List<MediaFile> {
        val deadline = System.currentTimeMillis() + downloadMs
        return MediaBudget.pick(cards.map { it.media() }, budget, MIN_ROOM) { forWatch(it, deadline) }
    }

    /**
     * [card] with its occlusion image's original size filled in when its shapes are in that
     * image's pixels (notes from the first Anki versions); the watch only gets a smaller copy.
     */
    fun sized(card: CardData): CardData {
        val o = card.occlusion ?: return card
        if (o.imageWidth > 0 || !o.usesPixels) return card
        val (w, h) = dimensions(o.image) ?: return card
        return card.copy(occlusion = o.copy(imageWidth = w, imageHeight = h))
    }

    /** The original pixel size of the image [src] names, as shown (turned upright), or null. */
    fun dimensions(src: String): Pair<Int, Int>? = try {
        MediaName.candidates(src).firstNotNullOfOrNull { name ->
            val source = openSource(name) ?: return@firstNotNullOfOrNull null
            val raw = source.read().use { readCapped(it, MAX_SOURCE_BYTES) } ?: return@firstNotNullOfOrNull null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@firstNotNullOfOrNull null
            if (turnsSideways(orientation(raw))) bounds.outHeight to bounds.outWidth else bounds.outWidth to bounds.outHeight
        }
    } catch (e: Exception) {
        null
    }

    private fun prepare(src: String, deadline: Long): MediaFile? {
        for (name in MediaName.candidates(src)) {
            val source = openSource(name, deadline) ?: continue
            val key = sha1(name)
            val cached = File(cacheDir, key)
            val meta = File(cacheDir, "$key.meta")
            // A prepared copy counts only for the very file it was made from.
            val stamp = "$CACHE_VERSION:${source.length}:${source.modified}"
            if (cached.isFile && meta.isFile && meta.readText() == stamp) {
                return MediaFile(src, cached.readBytes())
            }
            val raw = source.read().use { readCapped(it, MAX_SOURCE_BYTES) } ?: return null
            val bytes = if (MediaName.isSvg(name)) {
                raw.takeIf { it.size <= MAX_SVG_BYTES }
            } else {
                shrink(raw)
            } ?: return null
            cacheDir.mkdirs()
            // Written whole or not at all: two requests may prepare the same image at once.
            writeAtomically(cached, bytes)
            writeAtomically(meta, stamp.toByteArray())
            // Keyed by the name the card uses, so the watch finds it under the same name.
            return MediaFile(src, bytes)
        }
        return null
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val temp = File(target.parentFile, ".${target.name}.${System.nanoTime()}")
        temp.writeBytes(bytes)
        if (!temp.renameTo(target)) {
            target.delete()
            if (!temp.renameTo(target)) temp.delete()
        }
    }

    /** A source file: its size and when it last changed, and a way to read it. */
    private class Source(val length: Long, val modified: Long, val read: () -> InputStream)

    /** Where [name] is (downloading a web picture until [deadline]), or null when no place has it. */
    private fun openSource(name: String, deadline: Long = 0L): Source? {
        val imported = File(importedDir, name)
        if (imported.isFile && imported.canonicalFile.parentFile == importedDir.canonicalFile) {
            return Source(imported.length(), imported.lastModified()) { imported.inputStream() }
        }
        (cardImages.file(name) ?: cardImages.download(name, deadline))?.let { file ->
            return Source(file.length(), file.lastModified()) { file.inputStream() }
        }
        val tree = linkedFolder ?: return null
        val treeId = try {
            DocumentsContract.getTreeDocumentId(tree)
        } catch (e: Exception) {
            return null
        }
        val resolver = context.contentResolver
        for (docId in listOf("$treeId/collection.media/$name", "$treeId/$name")) {
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
            val found = try {
                resolver.query(
                    uri,
                    arrayOf(DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                    null, null, null
                )?.use { c -> if (c.moveToFirst()) c.getLong(0) to (if (c.isNull(1)) 0L else c.getLong(1)) else null }
            } catch (e: Exception) {
                null
            } ?: continue
            return Source(found.first, found.second) { resolver.openInputStream(uri) ?: throw FileNotFoundException(docId) }
        }
        return null
    }

    companion object {
        private const val TAG = "MediaLibrary"
        private const val KEY_TREE = "tree"

        /** Long side of an image as the watch gets it: twice a watch screen, for zooming in. */
        const val MAX_SIDE = 960
        const val QUALITY = 82
        const val MAX_SOURCE_BYTES = 40L * 1024 * 1024
        const val MAX_SVG_BYTES = 1024 * 1024
        /** Largest image (in pixels) decoded at once, after sampling down. */
        private const val MAX_DECODE_PIXELS = 16_000_000L
        /** Changes whenever the way images are prepared does, so older copies are made again. */
        private const val CACHE_VERSION = 2
        /** Below this much room left in a budget, no more images are prepared for it. */
        private const val MIN_ROOM = 8L * 1024

        /** The EXIF orientation recorded in [raw] (a phone photo's), or normal when there is none. */
        fun orientation(raw: ByteArray): Int = try {
            ExifInterface(ByteArrayInputStream(raw)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        } catch (e: OutOfMemoryError) {
            ExifInterface.ORIENTATION_NORMAL
        }

        /** Whether [orientation] turns the picture a quarter turn, swapping its width and height. */
        fun turnsSideways(orientation: Int) = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270 || orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE

        /**
         * [bitmap] turned upright as [orientation] says, the way a browser (and so Anki, which
         * draws occlusion masks on the upright picture) shows it.
         */
        private fun upright(bitmap: Bitmap, orientation: Int): Bitmap {
            val m = android.graphics.Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.setScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { m.setRotate(90f); m.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(-90f)
                else -> return bitmap
            }
            val turned = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
            if (turned !== bitmap) bitmap.recycle()
            return turned
        }

        /** [raw] (any format Android decodes) as WebP, at most [MAX_SIDE] px on the long side; null if it isn't an image. */
        fun shrink(raw: ByteArray, maxSide: Int = MAX_SIDE): ByteArray? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return null
            var sample = 1
            while (maxOf(w, h) / (sample * 2) >= maxSide || (w.toLong() / sample) * (h.toLong() / sample) > MAX_DECODE_PIXELS) sample *= 2
            val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return null
            val long = maxOf(decoded.width, decoded.height)
            val scaled = if (long > maxSide) {
                val f = maxSide.toFloat() / long
                Bitmap.createScaledBitmap(decoded, maxOf(1, (decoded.width * f).toInt()), maxOf(1, (decoded.height * f).toInt()), true)
                    .also { if (it !== decoded) decoded.recycle() }
            } else decoded
            val upright = upright(scaled, orientation(raw))
            val out = ByteArrayOutputStream()
            @Suppress("DEPRECATION")
            val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
            upright.compress(format, QUALITY, out)
            upright.recycle()
            return out.toByteArray().takeIf { it.isNotEmpty() }
        }

        private fun readCapped(input: InputStream, max: Long): ByteArray? {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > max) return null
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }

        private fun sha1(s: String): String =
            MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
