package com.ankiwatch.core

import java.security.MessageDigest
import java.util.Base64

/**
 * Pictures a card shows that aren't files in the media folder: a web address
 * (`<img src="https://…/map.png">`, common in text pasted from websites) or the picture
 * itself written into the card (`<img src="data:image/png;base64,…">`).
 *
 * The watch can't fetch the one or receive the other inside the card's text, so each is given
 * a media file name of its own ([nameFor]): the phone downloads or decodes it under that name
 * ([sources]) and sends it to the watch like any other image. The name is worked out from the
 * address alone, so the card's HTML and the phone's copy always agree.
 */
object ImageSources {

    sealed class Source(val name: String) {
        /** A picture to download from [url]. */
        class Web(name: String, val url: String) : Source(name)

        /** A picture written into the card; [bytes] are the file. */
        class Inline(name: String, val bytes: ByteArray) : Source(name)
    }

    const val WEB_PREFIX = "web-"
    const val INLINE_PREFIX = "inline-"

    /** Longer `data:` addresses (about 22 MB of picture) are left out. */
    const val MAX_DATA_LENGTH = 30_000_000
    private const val MAX_URL_LENGTH = 4_000

    /**
     * The media file name standing for [src] when it is a web address or a written-in picture,
     * else null (a media file, a local address, or anything else).
     */
    fun nameFor(src: String?): String? {
        val s = src?.trim() ?: return null
        val ext = dataExtension(s)
        if (ext != null) return INLINE_PREFIX + hash(s) + "." + ext
        val url = webUrl(s) ?: return null
        return WEB_PREFIX + hash(url) + "." + webExtension(url)
    }

    fun isWebName(name: String) = name.startsWith(WEB_PREFIX)

    /**
     * Every web address and written-in picture [html]'s images use, each once, by name. A
     * written-in picture that can't be decoded is left out (its name then finds no file).
     */
    fun sources(html: String): List<Source> {
        if (!html.contains("data:", ignoreCase = true) && !html.contains("//")) return emptyList()
        val found = LinkedHashMap<String, Source>()
        var i = html.indexOf('<')
        while (i >= 0 && i < html.length) {
            when (val scan = TagScanner.scan(html, i)) {
                null -> i = html.indexOf('<', i + 1)
                is TagScanner.Scan.TagScan -> {
                    val tag = scan.tag
                    if (tag.name == "img" && !tag.isEnd) {
                        val src = tag.attrs["src"]
                        val name = nameFor(src)
                        if (src != null && name != null && name !in found) source(name, src.trim())?.let { found[name] = it }
                    }
                    i = html.indexOf('<', scan.end)
                }
                else -> i = html.indexOf('<', scan.end)
            }
        }
        return found.values.toList()
    }

    private fun source(name: String, src: String): Source? {
        if (name.startsWith(WEB_PREFIX)) return Source.Web(name, webUrl(src) ?: return null)
        val comma = src.indexOf(',')
        val meta = src.substring(5, comma).lowercase()
        val payload = src.substring(comma + 1)
        val bytes = try {
            if (meta.endsWith(";base64")) Base64.getMimeDecoder().decode(payload)
            else (MediaName.percentDecode(payload) ?: payload).toByteArray(Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            return null
        }
        return if (bytes.isEmpty()) null else Source.Inline(name, bytes)
    }

    /** For a `data:image/…` address, its file extension; else null. */
    private fun dataExtension(src: String): String? {
        if (!src.startsWith("data:", ignoreCase = true) || src.length > MAX_DATA_LENGTH) return null
        val comma = src.indexOf(',')
        if (comma < 0) return null
        val mime = src.substring(5, comma).substringBefore(';').trim().lowercase()
        if (!mime.startsWith("image/")) return null
        val ext = when (val sub = mime.removePrefix("image/")) {
            "jpeg", "jpg", "pjpeg" -> "jpg"
            "svg+xml", "svg" -> "svg"
            "x-icon", "vnd.microsoft.icon" -> "ico"
            else -> sub.filter { it.isLetterOrDigit() }.take(5).ifEmpty { "img" }
        }
        return ext
    }

    /** [src] as an http(s) address on another computer, or null. */
    private fun webUrl(src: String): String? {
        if (src.length > MAX_URL_LENGTH || src.any { it < ' ' }) return null
        val url = if (src.startsWith("//")) "https:$src" else src
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
        // AnkiDroid's own local server names a media file: that is MediaName's.
        if (MediaName.fromSrc(url) != null) return null
        val host = url.substringAfter("//").substringBefore('/').substringBefore('?').substringBefore('#')
        val bare = host.substringBeforeLast(':').lowercase()
        if (host.isEmpty() || host.contains('@') || bare == "localhost" || bare == "127.0.0.1" || bare == "[::1]") return null
        return url
    }

    private fun webExtension(url: String): String {
        val last = url.substringAfter("//").substringAfter('/', "").substringBefore('?').substringBefore('#').substringAfterLast('/')
        val ext = last.substringAfterLast('.', "").lowercase()
        return if (ext in MediaName.IMAGE_EXTENSIONS) ext else "img"
    }

    private fun hash(s: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
        return d.take(8).joinToString("") { "%02x".format(it) }
    }
}
