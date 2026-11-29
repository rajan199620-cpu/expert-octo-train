package com.ankiwatch.core

/**
 * Anki media file names as card HTML refers to them (`<img src="paste-123.jpg">`): what is a
 * file in the collection's media folder, and what isn't (web addresses, inline `data:` images,
 * paths that would climb out of the folder).
 */
object MediaName {

    const val MAX_LENGTH = 255

    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "avif", "heic", "heif", "ico", "tif", "tiff")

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

    /** Whether an `<img src>` value is a media image the watch can be sent: a file name with an image extension. */
    fun isImageSrc(src: String?): Boolean = src != null && isMediaFile(src) && isImage(percentDecode(src) ?: src)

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
                        if (isImageSrc(src)) found.add(src!!)
                    }
                    i = html.indexOf('<', scan.end)
                }
                else -> i = html.indexOf('<', scan.end)
            }
        }
        return found.toList()
    }
}
