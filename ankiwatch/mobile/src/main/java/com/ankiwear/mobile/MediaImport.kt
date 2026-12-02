package com.ankiwear.mobile

import com.ankiwatch.core.MediaName
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Takes the images out of an Anki export (.apkg or .colpkg) into a folder the phone app owns.
 *
 * AnkiDroid keeps its media where other apps can't read it (Android/data), so this is how the
 * images reach the watch: export from AnkiDroid with media, then import here. Exports in the
 * older layout ("Support older Anki versions" ticked) store each file as a plain zip entry
 * named by number, with a JSON "media" map from numbers to file names; that is what is read.
 * The newer layout compresses media with zstd, which is reported so the user can re-export.
 *
 * The zip is read twice from [open] (once for the map, once for the files) so a large export
 * is streamed rather than held in memory. Untrusted input: names are checked to be plain
 * file names, so nothing lands outside [into], and sizes are capped.
 */
class MediaImport(private val into: File, private val maxFileBytes: Long = MAX_FILE_BYTES) {

    data class Report(val images: Int, val skipped: Int, val bytes: Long)

    class Unsupported(message: String) : IOException(message)

    fun run(open: () -> InputStream): Report {
        val map = readMap(open)
        if (!into.isDirectory && !into.mkdirs()) throw IOException("Can't create ${into.path}")
        // Left over from an import that was cut off (the app closed mid-way).
        into.listFiles { f -> f.name.startsWith(".import-") }?.forEach { it.delete() }
        var images = 0
        var skipped = 0
        var bytes = 0L
        ZipInputStream(open().buffered()).use { zip ->
            while (true) {
                val entry = nextEntry(zip) ?: break
                val name = map[entry.name] ?: continue
                if (entry.isDirectory) continue
                if (!MediaName.isMediaFile(name) || !MediaName.mayBeImage(name)) {
                    skipped++
                    continue
                }
                // A name without a picture's extension (".jfif", none at all) counts when its
                // first bytes are a picture's.
                val head = readHead(zip)
                if (!MediaName.isImage(name) && !MediaName.looksLikeImage(head)) {
                    skipped++
                    continue
                }
                val target = File(into, name)
                // Belt and braces: the name has no separators, but never write outside [into].
                if (target.canonicalFile.parentFile != into.canonicalFile) {
                    skipped++
                    continue
                }
                val temp = File(into, ".import-${System.nanoTime()}")
                val written = try {
                    temp.outputStream().use { out ->
                        out.write(head)
                        head.size + copyCapped(zip, out, maxFileBytes - head.size)
                    }
                } catch (e: TooLarge) {
                    temp.delete()
                    skipped++
                    continue
                } catch (e: IOException) {
                    temp.delete()
                    throw IOException("The export is damaged: ${e.message}")
                }
                if (!temp.renameTo(target)) {
                    target.delete()
                    if (!temp.renameTo(target)) {
                        temp.delete()
                        throw IOException("Can't save $name")
                    }
                }
                images++
                bytes += written
            }
        }
        return Report(images, skipped, bytes)
    }

    /** The export's "media" map: zip entry name → media file name. */
    private fun readMap(open: () -> InputStream): Map<String, String> {
        var mapBytes: ByteArray? = null
        var modern = false
        var entries = 0
        ZipInputStream(open().buffered()).use { zip ->
            while (true) {
                val entry = try {
                    nextEntry(zip)
                } catch (e: IOException) {
                    throw IOException("This isn't an Anki export: ${e.message}")
                } ?: break
                entries++
                when (entry.name) {
                    "media" -> mapBytes = readAll(zip, MAX_MAP_BYTES)
                    // The newer layout's version record; its media is zstd-compressed.
                    "meta" -> modern = isModernMeta(readAll(zip, 1024))
                    else -> Unit
                }
            }
        }
        if (entries == 0) throw IOException("This isn't an Anki export (no files in it).")
        val raw = mapBytes ?: throw IOException("This export has no media. Export again with \"Include media\" ticked.")
        if (modern || isZstd(raw)) {
            throw Unsupported("This export uses Anki's newer format. Export again with \"Support older Anki versions\" ticked.")
        }
        val json = try {
            JSONObject(String(raw, Charsets.UTF_8))
        } catch (e: Exception) {
            throw IOException("This export's media list can't be read.")
        }
        val map = HashMap<String, String>()
        for (key in json.keys()) {
            val value = json.opt(key)
            if (value is String) map[key] = value
        }
        return map
    }

    private class TooLarge : IOException()

    /** The next entry; a damaged one (Java reports a bad name as IllegalArgumentException) is an IOException. */
    private fun nextEntry(zip: ZipInputStream): java.util.zip.ZipEntry? = try {
        zip.nextEntry
    } catch (e: IllegalArgumentException) {
        throw IOException("The export is damaged: ${e.message}")
    }

    /** Up to [HEAD_BYTES] bytes from the start of the current entry. */
    private fun readHead(input: InputStream): ByteArray {
        val buf = ByteArray(HEAD_BYTES)
        var n = 0
        try {
            while (n < buf.size) {
                val r = input.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
        } catch (e: IOException) {
            throw IOException("The export is damaged: ${e.message}")
        }
        return buf.copyOf(n)
    }

    private fun copyCapped(input: InputStream, out: java.io.OutputStream, max: Long): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw TooLarge()
            out.write(buf, 0, n)
        }
        return total
    }

    private fun readAll(input: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > max) throw IOException("This export's media list is too large.")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    companion object {
        const val MAX_FILE_BYTES = 50L * 1024 * 1024
        const val MAX_MAP_BYTES = 64 * 1024 * 1024
        private const val HEAD_BYTES = 32

        /** zstd's frame magic number, little-endian. */
        internal fun isZstd(b: ByteArray) = b.size >= 4 &&
            b[0] == 0x28.toByte() && b[1] == 0xB5.toByte() && b[2] == 0x2F.toByte() && b[3] == 0xFD.toByte()

        /** The "meta" record (a protobuf: field 1 = version) says version 3 or later. */
        internal fun isModernMeta(b: ByteArray) = b.size >= 2 && b[0] == 0x08.toByte() && (b[1].toInt() and 0xFF) >= 3
    }
}
