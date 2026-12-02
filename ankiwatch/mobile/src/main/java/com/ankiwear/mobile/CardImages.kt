package com.ankiwear.mobile

import android.content.Context
import android.util.Log
import com.ankiwatch.core.HtmlSanitizer
import com.ankiwatch.core.ImageSources
import com.ankiwatch.core.MediaName
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Pictures that cards show without a file in AnkiDroid's media folder ([ImageSources]): a
 * picture written into the card is saved here as a file as the card is read; a web address is
 * noted and downloaded when the watch needs the picture. Either way the file is named as the
 * card's HTML names it ([ImageSources.nameFor]), so [MediaLibrary] finds it like any other.
 */
class CardImages(val dir: File) {

    /** [html] ready for the watch ([HtmlSanitizer.forWatch]), its web and written-in pictures noted first. */
    fun clean(html: String): String {
        register(html)
        return HtmlSanitizer.forWatch(html)
    }

    fun register(html: String) {
        val sources = try {
            ImageSources.sources(html)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't read the pictures of a card", e)
            return
        }
        for (source in sources) {
            try {
                when (source) {
                    is ImageSources.Source.Inline -> {
                        val file = File(dir, source.name)
                        if (!file.isFile && source.bytes.size <= MAX_BYTES) write(file, source.bytes)
                    }
                    is ImageSources.Source.Web -> {
                        val note = File(dir, source.name + URL_SUFFIX)
                        if (!note.isFile) write(note, source.url.toByteArray(Charsets.UTF_8))
                    }
                }
            } catch (e: IOException) {
                Log.w(TAG, "Couldn't save ${source.name}", e)
            }
        }
    }

    /** The saved file for [name], or null. */
    fun file(name: String): File? {
        if (!MediaName.isMediaFile(name)) return null
        return File(dir, name).takeIf { it.isFile }
    }

    /**
     * Downloads the web picture [name] stands for, unless it's here already, the download failed
     * a short while ago, or [deadline] (a [System.currentTimeMillis] time) has passed. Never throws.
     */
    fun download(name: String, deadline: Long): File? {
        file(name)?.let { return it }
        if (!ImageSources.isWebName(name) || !MediaName.isMediaFile(name)) return null
        val url = File(dir, name + URL_SUFFIX).takeIf { it.isFile }?.readText() ?: return null
        val now = System.currentTimeMillis()
        if (now >= deadline) return null
        failed[name]?.let { if (now - it < RETRY_AFTER_MS) return null }
        return try {
            synchronized(lockFor(name)) {
                file(name) ?: fetch(url, File(dir, name), deadline)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't download $url", e)
            failed[name] = System.currentTimeMillis()
            null
        }
    }

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
        failed.clear()
    }

    private fun fetch(address: String, target: File, deadline: Long): File {
        var url = URL(address)
        repeat(MAX_REDIRECTS) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) throw IOException("out of time")
            val connection = url.openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = left.coerceIn(1_000, 8_000).toInt()
                connection.readTimeout = left.coerceIn(1_000, 10_000).toInt()
                // Redirects followed below, across http and https too.
                connection.instanceFollowRedirects = false
                // Some sites refuse requests that don't say what is asking.
                connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) AnkiWatch")
                connection.setRequestProperty("Accept", "image/*,*/*;q=0.8")
                val code = connection.responseCode
                if (code in 300..399) {
                    val next = connection.getHeaderField("Location") ?: throw IOException("redirect without a place")
                    url = URL(url, next)
                    if (url.protocol != "http" && url.protocol != "https") throw IOException("redirect to ${url.protocol}")
                    return@repeat
                }
                if (code != 200) throw IOException("HTTP $code")
                if (connection.contentLengthLong > MAX_BYTES) throw IOException("too large")
                val bytes = connection.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (out.size() + n > MAX_BYTES) throw IOException("too large")
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
                // A login page or an error page served with 200 isn't a picture.
                if (!MediaName.looksLikeImage(bytes.copyOf(minOf(bytes.size, 32)))) throw IOException("not a picture")
                write(target, bytes)
                return target
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("too many redirects")
    }

    private fun write(target: File, bytes: ByteArray) {
        dir.mkdirs()
        val temp = File(dir, ".${target.name}.${System.nanoTime()}")
        temp.writeBytes(bytes)
        if (!temp.renameTo(target)) {
            temp.delete()
            if (!target.isFile) throw IOException("Can't save ${target.name}")
        }
    }

    companion object {
        private const val TAG = "CardImages"
        private const val URL_SUFFIX = ".url"
        const val MAX_BYTES = 15 * 1024 * 1024
        private const val MAX_REDIRECTS = 5
        /** A download that failed isn't tried again for this long. */
        const val RETRY_AFTER_MS = 10 * 60_000L

        private val failed = ConcurrentHashMap<String, Long>()
        private val locks = ConcurrentHashMap<String, Any>()
        private fun lockFor(name: String): Any = locks.getOrPut(name) { Any() }

        fun of(context: Context) = CardImages(File(context.applicationContext.filesDir, "card-images"))
    }
}
