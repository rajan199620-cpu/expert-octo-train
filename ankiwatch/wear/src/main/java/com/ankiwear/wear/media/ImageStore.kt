package com.ankiwear.wear.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import com.ankiwatch.core.MediaName
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.security.MessageDigest

/**
 * The images cards show, as the phone sent them (WebP, or SVG text), kept as files on the
 * watch so a card's image is there next time and offline. Files are named by a hash of the
 * media name, so no name can reach outside [dir]. When the store grows past [capBytes], the
 * least recently used files go.
 */
class ImageStore(private val dir: File, private val capBytes: Long = DEFAULT_CAP) {

    init {
        dir.mkdirs()
        dir.listFiles { f -> f.name.endsWith(TMP) }?.forEach { it.delete() }
    }

    private val _version = MutableStateFlow(0)

    /** Changes whenever an image is added, so screens waiting for one look again. */
    val version: StateFlow<Int> = _version.asStateFlow()

    private val bitmaps = object : LruCache<String, Bitmap>(MEMORY_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val texts = LruCache<String, String>(64)

    private fun fileFor(name: String): File = File(dir, hash(name))

    /** Stores [bytes] as [name], replacing any older copy. */
    @Synchronized
    fun put(name: String, bytes: ByteArray) {
        if (!MediaName.isMediaFile(name) || bytes.isEmpty()) return
        val target = fileFor(name)
        if (target.isFile && target.length() == bytes.size.toLong() && target.readBytes().contentEquals(bytes)) {
            target.setLastModified(System.currentTimeMillis())
            return
        }
        val temp = File(dir, target.name + TMP)
        temp.writeBytes(bytes)
        if (!temp.renameTo(target)) {
            target.delete()
            if (!temp.renameTo(target)) {
                temp.delete()
                return
            }
        }
        bitmaps.snapshot().keys.filter { it.startsWith("$name\u0000") }.forEach { bitmaps.remove(it) }
        texts.remove(name)
        trim()
        _version.value = _version.value + 1
    }

    fun has(name: String): Boolean = MediaName.isMediaFile(name) && fileFor(name).isFile

    /** An SVG file's text, or null. */
    fun text(name: String): String? {
        texts.get(name)?.let { return it }
        val file = fileFor(name).takeIf { MediaName.isMediaFile(name) && it.isFile } ?: return null
        if (file.length() > MAX_SVG_BYTES) return null
        return try {
            file.readText().also { texts.put(name, it); file.setLastModified(System.currentTimeMillis()) }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * The image [name], decoded to at most [maxSide] px on its long side (to save memory), or
     * null when it isn't here or isn't a picture. Call off the main thread.
     */
    fun bitmap(name: String, maxSide: Int): Bitmap? {
        val key = "$name\u0000$maxSide"
        bitmaps.get(key)?.let { return it }
        val file = fileFor(name).takeIf { MediaName.isMediaFile(name) && it.isFile } ?: return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
            val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            file.setLastModified(System.currentTimeMillis())
            bitmaps.put(key, bitmap)
            bitmap
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't decode $name", e)
            null
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Out of memory decoding $name", e)
            null
        }
    }

    /** Total bytes stored. */
    fun bytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    @Synchronized
    private fun trim() {
        val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(TMP) } ?: return
        var total = files.sumOf { it.length() }
        if (total <= capBytes) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= capBytes * 9 / 10) break
            total -= f.length()
            f.delete()
        }
        bitmaps.evictAll()
        texts.evictAll()
    }

    companion object {
        private const val TAG = "ImageStore"
        private const val TMP = ".tmp"
        const val DEFAULT_CAP = 200L * 1024 * 1024
        private const val MEMORY_CACHE_BYTES = 24 * 1024 * 1024
        private const val MAX_SVG_BYTES = 2L * 1024 * 1024

        @Volatile
        private var shared: ImageStore? = null

        /** The app's store. */
        fun get(context: Context): ImageStore = shared ?: synchronized(this) {
            shared ?: ImageStore(File(context.applicationContext.filesDir, "media")).also { shared = it }
        }

        private fun hash(name: String): String =
            MessageDigest.getInstance("SHA-256").digest(name.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
