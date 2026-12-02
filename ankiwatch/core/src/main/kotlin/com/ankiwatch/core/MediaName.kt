package com.ankiwatch.core

/**
 * Anki media file names as card HTML refers to them (`<img src="paste-123.jpg">`): what is a
 * file in the collection's media folder, and what isn't (web addresses, inline `data:` images,
 * paths that would climb out of the folder).
 */
object MediaName {

    const val MAX_LENGTH = 255

    internal val IMAGE_EXTENSIONS = setOf(
        "png", "jpg", "jpeg", "jpe", "jfif", "pjpeg", "pjp", "gif", "webp", "bmp", "dib", "svg", "avif", "heic", "heif",
        "ico", "tif", "tiff", "apng"
    )

    /** What an `<img>` never shows. A name with any other extension, or none, may be a picture. */
    private val NOT_IMAGE_EXTENSIONS = setOf(
        "mp3", "wav", "ogg", "oga", "opus", "m4a", "aac", "flac", "amr", "3gp", "mp4", "m4v", "webm", "mkv", "mov", "avi",
        "mpg", "mpeg", "pdf", "txt", "htm", "html", "css", "js", "json", "xml", "csv", "zip", "apkg", "colpkg", "ttf", "otf",
        "woff", "woff2", "doc", "docx", "ppt", "pptx", "xls", "xlsx"
    )

    /** Whether [src] names a file in the media folder: a bare file name, nothing else. */
    fun isMediaFile(src: String?): Boolean {
        if (src.isNullOrBlank() || src.length > MAX_LENGTH) return false
        if (src.startsWith('.') || src.trim() != src) return false
        for (c in src) {
            if (c == '/' || c == '\\' || c == ':' || c < ' ' || c == '\u007f') return false
        }
        return true
    }

    /** Whether [name] looks like an image by its extension. */
    fun isImage(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

    /**
     * Whether a file named [name] may be a picture: an image extension, or an unusual one (or
     * none) that isn't sound, video or a document. Its bytes decide ([looksLikeImage]).
     */
    fun mayBeImage(name: String): Boolean = isImage(name) || name.substringAfterLast('.', "").lowercase() !in NOT_IMAGE_EXTENSIONS

    /**
     * Whether [head] (a file's first bytes, 16 are enough) starts like a picture: JPEG, PNG,
     * GIF, WebP, BMP, TIFF, ICO, AVIF/HEIC or SVG.
     */
    fun looksLikeImage(head: ByteArray): Boolean {
        fun at(i: Int, vararg b: Int) = head.size >= i + b.size && b.indices.all { head[i + it] == b[it].toByte() }
        if (at(0, 0xFF, 0xD8, 0xFF)) return true // JPEG, JFIF
        if (at(0, 0x89, 'P'.code, 'N'.code, 'G'.code)) return true
        if (at(0, 'G'.code, 'I'.code, 'F'.code, '8'.code)) return true
        if (at(0, 'R'.code, 'I'.code, 'F'.code, 'F'.code) && at(8, 'W'.code, 'E'.code, 'B'.code, 'P'.code)) return true
        if (at(0, 'B'.code, 'M'.code)) return true
        if (at(0, 'I'.code, 'I'.code, 42, 0) || at(0, 'M'.code, 'M'.code, 0, 42)) return true
        if (at(0, 0, 0, 1, 0)) return true // ICO
        if (at(4, 'f'.code, 't'.code, 'y'.code, 'p'.code)) {
            val brand = String(head.copyOfRange(8, minOf(12, head.size)), Charsets.ISO_8859_1)
            return brand in setOf("avif", "avis", "heic", "heix", "mif1", "msf1", "hevc")
        }
        val text = String(head, Charsets.ISO_8859_1).trimStart('\uFEFF', ' ', '\t', '\r', '\n').lowercase()
        return text.startsWith("<svg") || text.startsWith("<?xml")
    }

    /**
     * The media file an `<img src>` value points at: the value itself when it is a bare file
     * name, or the last part of a local address to one (`file:///…/collection.media/x.png`,
     * `http://127.0.0.1:8080/x.png`, which some AnkiDroid versions write into rendered cards).
     * Null for anything else, such as a web address or an inline `data:` image.
     */
    fun fromSrc(src: String?): String? {
        if (src == null) return null
        if (isMediaFile(src)) return src
        val lower = src.lowercase()
        val path = when {
            lower.startsWith("file://") -> src.substring(7)
            LOCAL_SERVER.matches(lower) -> src.substringAfter("//").substringAfter('/', "")
            else -> return null
        }
        val last = path.substringBefore('?').substringBefore('#').substringAfterLast('/')
        return last.takeIf { isMediaFile(it) }
    }

    private val LOCAL_SERVER = Regex("""https?://(127\.0\.0\.1|localhost|\[::1\])(:\d{1,5})?/.*""", RegexOption.DOT_MATCHES_ALL)

    /**
     * Whether an `<img src>` value is a media image the watch can be sent: a file name that may
     * be a picture ([mayBeImage]; `.jfif`, or no extension, included).
     */
    fun isImageSrc(src: String?): Boolean {
        val name = fromSrc(src) ?: return false
        return mayBeImage(percentDecode(name) ?: name)
    }

    fun isSvg(name: String): Boolean = name.substringAfterLast('.', "").equals("svg", ignoreCase = true)

    /**
     * The file names [src] may stand for, most likely first. Anki writes names with unusual
     * characters percent-encoded ("my%20diagram.png" for "my diagram.png").
     */
    fun candidates(src: String): List<String> {
        if (!isMediaFile(src)) return emptyList()
        val decoded = percentDecode(src)
        return if (decoded != null && decoded != src && isMediaFile(decoded)) listOf(src, decoded) else listOf(src)
    }

    /** [s] with %XX escapes decoded as UTF-8, or null when it has none or they aren't valid. */
    fun percentDecode(s: String): String? {
        if ('%' !in s) return null
        val bytes = java.io.ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%') {
                if (i + 2 >= s.length) return null
                val hi = Character.digit(s[i + 1], 16)
                val lo = Character.digit(s[i + 2], 16)
                if (hi < 0 || lo < 0) return null
                bytes.write(hi * 16 + lo)
                i += 3
            } else {
                bytes.write(c.toString().toByteArray(Charsets.UTF_8))
                i++
            }
        }
        val raw = bytes.toByteArray()
        val decoder = Charsets.UTF_8.newDecoder()
        return try {
            decoder.decode(java.nio.ByteBuffer.wrap(raw)).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            null
        }
    }

    /**
     * The media images [html] shows, in order, each once: `<img src>` values that name a file.
     * Images inside scripts, styles and comments don't count, as they are never shown.
     */
    fun images(html: String): List<String> {
        val found = LinkedHashSet<String>()
        var i = html.indexOf('<')
        while (i >= 0 && i < html.length) {
            when (val scan = TagScanner.scan(html, i)) {
                null -> i = html.indexOf('<', i + 1)
                is TagScanner.Scan.TagScan -> {
                    val tag = scan.tag
                    if (tag.name == "img" && !tag.isEnd) {
                        val src = tag.attrs["src"]
                        if (isImageSrc(src)) found.add(fromSrc(src)!!)
                    }
                    i = html.indexOf('<', scan.end)
                }
                else -> i = html.indexOf('<', scan.end)
            }
        }
        return found.toList()
    }
}
