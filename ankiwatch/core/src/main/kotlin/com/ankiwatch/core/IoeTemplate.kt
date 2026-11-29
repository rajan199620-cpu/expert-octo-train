package com.ankiwatch.core

/**
 * Image Occlusion Enhanced cards found from their rendered template rather than their field
 * names, for note types whose fields were renamed (or translated). The add-on's templates
 * stack the mask over the image: `<div id="io-overlay">` holds the mask SVG and
 * `<div id="io-original">` the image. Shown as plain HTML the image would appear uncovered
 * next to the mask, giving the answer away, so such a card is turned into an occlusion card.
 */
object IoeTemplate {

    fun detect(question: String, answer: String): OcclusionCard? {
        val questionMask = imageIn(question, "io-overlay")?.takeIf { svg(it) } ?: return null
        val image = imageIn(question, "io-original") ?: return null
        // The last overlay on the answer side: a back template that repeats the front shows
        // the question's first.
        val answerMask = allInner(answer, "io-overlay").lastOrNull()?.let { MediaName.images(it).firstOrNull() }?.takeIf { svg(it) }
        val header = innerHtml(question, "io-header").orEmpty()
        val extras = listOf("Footer" to "io-footer", "Notes" to "io-extra").mapNotNull { (label, id) ->
            innerHtml(answer, id)?.takeIf { !HtmlSanitizer.isBlank(it) }?.let { label to it }
        }
        return OcclusionCard(image, "", 0, questionMask, answerMask, header, extras)
    }

    private fun svg(name: String) = MediaName.isSvg(MediaName.percentDecode(name) ?: name)

    private fun imageIn(html: String, id: String): String? = innerHtml(html, id)?.let { MediaName.images(it).firstOrNull() }

    /** The HTML inside every element whose id is [id], in order. */
    internal fun allInner(html: String, id: String): List<String> {
        val out = ArrayList<String>()
        var from = 0
        while (from < html.length && out.size < 100) {
            val (inner, end) = innerHtmlAt(html, id, from) ?: break
            out.add(inner)
            from = end
        }
        return out
    }

    /** The HTML inside the first element whose id is [id], up to its matching end tag (or the end). */
    internal fun innerHtml(html: String, id: String): String? = innerHtmlAt(html, id, 0)?.first

    private fun innerHtmlAt(html: String, id: String, from: Int): Pair<String, Int>? {
        var i = html.indexOf('<', from)
        var name: String? = null
        var start = -1
        var depth = 0
        while (i >= 0 && i < html.length) {
            val scan = TagScanner.scan(html, i)
            if (scan == null) {
                i = html.indexOf('<', i + 1)
                continue
            }
            if (scan is TagScanner.Scan.TagScan) {
                val tag = scan.tag
                if (name == null) {
                    if (!tag.isEnd && tag.attrs["id"] == id) {
                        if (tag.isSelfClosing) return "" to scan.end
                        name = tag.name
                        start = scan.end
                        depth = 1
                    }
                } else if (tag.name == name) {
                    if (tag.isEnd) {
                        depth--
                        if (depth == 0) return html.substring(start, i) to scan.end
                    } else if (!tag.isSelfClosing) {
                        depth++
                    }
                }
            }
            i = html.indexOf('<', scan.end)
        }
        return if (name != null) html.substring(start) to html.length else null
    }
}
