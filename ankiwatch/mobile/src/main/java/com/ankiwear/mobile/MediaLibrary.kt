package com.ankiwear.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.Log
import com.ankiwatch.core.MediaFile
import com.ankiwatch.core.MediaName
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.MessageDigest

/**
 * Where the phone finds the images cards show, and how they are made ready for the watch.
 *
 * Two places, in this order:
 * - images imported from an Anki export ([MediaImport]) into the app's own folder;
 * - a folder the user linked once with the system picker: AnkiDroid's folder when it lives
 *   in shared storage (`/storage/emulated/0/AnkiDroid`), read live from its collection.media.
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
        clearPrepared()
    }

    fun clearPrepared() {
        cacheDir.listFiles()?.forEach { it.delete() }
    }

    /**
     * The file [src] (an `<img src>` value) names, ready for the watch, or null when it can't
     * be found or read. Never throws.
     */
    fun forWatch(src: String): MediaFile? = try {
        prepare(src)
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't prepare $src for the watch", e)
        null
    } catch (e: OutOfMemoryError) {
        Log.w(TAG, "Out of memory preparing $src", e)
        null
    }

    /** Several at once, each once, within [budget] bytes in order; what doesn't fit is left out. */
    fun forWatch(srcs: List<String>, budget: Long): List<MediaFile> {
        val out = ArrayList<MediaFile>()
        var total = 0L
        for (src in srcs.distinct()) {
            val file = forWatch(src) ?: continue
            if (total + file.bytes.size > budget) continue
            total += file.bytes.size
            out.add(file)
        }
        return out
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

    /** The original pixel size of the image [src] names, or null. */
    fun dimensions(src: String): Pair<Int, Int>? = try {
        MediaName.candidates(src).firstNotNullOfOrNull { name ->
            val (_, read) = openSource(name) ?: return@firstNotNullOfOrNull null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            read().use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth > 0 && bounds.outHeight > 0) bounds.outWidth to bounds.outHeight else null
        }
    } catch (e: Exception) {
        null
    }

    private fun prepare(src: String): MediaFile? {
        for (name in MediaName.candidates(src)) {
            val source = openSource(name) ?: continue
            val (length, read) = source
            val key = sha1(name)
            val cached = File(cacheDir, key)
            val meta = File(cacheDir, "$key.len")
            if (cached.isFile && meta.isFile && meta.readText() == length.toString()) {
                return MediaFile(src, cached.readBytes())
            }
            val raw = read().use { readCapped(it, MAX_SOURCE_BYTES) } ?: return null
            val bytes = if (MediaName.isSvg(name)) {
                raw.takeIf { it.size <= MAX_SVG_BYTES }
            } else {
                shrink(raw)
            } ?: return null
            cacheDir.mkdirs()
            cached.writeBytes(bytes)
            meta.writeText(length.toString())
            // Keyed by the name the card uses, so the watch finds it under the same name.
            return MediaFile(src, bytes)
        }
        return null
    }

    /** The source's size and a way to read it, or null when no place has [name]. */
    private fun openSource(name: String): Pair<Long, () -> InputStream>? {
        val imported = File(importedDir, name)
        if (imported.isFile && imported.canonicalFile.parentFile == importedDir.canonicalFile) {
            return imported.length() to { imported.inputStream() }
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
            val size = try {
                resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getLong(0) else null
                }
            } catch (e: FileNotFoundException) {
                null
            } catch (e: Exception) {
                null
            } ?: continue
            return size to { resolver.openInputStream(uri) ?: throw FileNotFoundException(docId) }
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
            val out = ByteArrayOutputStream()
            @Suppress("DEPRECATION")
            val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
            scaled.compress(format, QUALITY, out)
            scaled.recycle()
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
