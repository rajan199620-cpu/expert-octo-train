package com.ankiwatch.core

/**
 * A parsed note field: HTML text, tags and cloze deletions as a tree.
 *
 * Cloze markers are found in text only (never inside a tag), the way Anki and the Enhanced
 * Cloze template read `{{cN::answer::hint}}`. Unlike the template's regex, nesting is
 * supported, so a cloze inside another cloze still gets its own number.
 */
sealed class Node {
    /** Entity-decoded text. */
    class Text(val text: String) : Node()

    class Tag(
        val name: String,
        val isEnd: Boolean,
        val isSelfClosing: Boolean,
        val attrs: Map<String, String>
    ) : Node()

    /**
     * One cloze span. [id] is unique within the field (document order of the opening
     * marker) and is what the UI uses to toggle a single span.
     *
     * [isAnchor] mirrors the template's `#` rule: an answer that starts with `#` stays
     * visible as context on sibling cards. The `#` itself is already stripped from [content].
     *
     * [sidenoteFor], on a collapsed section only: the cloze number it explains, 0 for none.
     */
    class Cloze(
        val id: Int,
        val ord: Int,
        val content: List<Node>,
        val hint: String?,
        val isAnchor: Boolean,
        val sidenoteFor: Int = 0,
        /**
         * Every cloze number this span belongs to: Anki also writes `{{c1,3::answer}}`, a span
         * asked on both card 1 and card 3. [ord] is the first of them.
         */
        val ords: List<Int> = listOf(ord)
    ) : Node() {
        /** Whether card [cardOrd] (a cloze number) asks for this span. */
        fun asks(cardOrd: Int): Boolean = cardOrd == ord || (ords.size > 1 && cardOrd in ords)
    }
}

class ParsedField(val nodes: List<Node>, val clozeCount: Int) {
    /** Cloze numbers present in the field, ascending (collapsed sections aren't clozes). */
    fun clozeNumbers(): List<Int> {
        val found = java.util.TreeSet<Int>()
        val stack = ArrayList<List<Node>>()
        stack.add(nodes)
        while (stack.isNotEmpty()) {
            for (node in stack.removeAt(stack.size - 1)) {
                if (node is Node.Cloze) {
                    if (node.ord != Collapsibles.SIDENOTE_ORD) found.addAll(node.ords)
                    stack.add(node.content)
                }
            }
        }
        return found.toList()
    }
}

object ClozeParser {

    private val SOUND_TAG = Regex("""\[(?:sound:[^\]]*|anki:[^\]]*)]""")

    /** Longest cloze number list read after `{{c`: "1" or "1,3,12". */
    private const val MAX_ORD_CHARS = 40

    fun parse(html: String): ParsedField = Collapsibles.fold(buildTree(tokenize(html)))

    // ── Tokenizer ────────────────────────────────────────────────────────────────────────

    private sealed class Tok {
        class Text(val raw: String) : Tok()
        class Tag(val tag: Node.Tag) : Tok()
        class Open(val ords: List<Int>) : Tok()
        object Sep : Tok()
        object Close : Tok()
    }

    private fun tokenize(s: String): List<Tok> {
        val out = ArrayList<Tok>()
        val text = StringBuilder()
        var depth = 0
        var i = 0
        val n = s.length

        fun flushText() {
            if (text.isNotEmpty()) {
                out.add(Tok.Text(text.toString()))
                text.setLength(0)
            }
        }

        while (i < n) {
            val c = s[i]
            if (c == '<') {
                val scan = TagScanner.scan(s, i)
                if (scan != null) {
                    flushText()
                    if (scan is TagScanner.Scan.TagScan) out.add(Tok.Tag(scan.tag))
                    i = scan.end
                    continue
                }
            } else if (c == '{' && s.startsWith("{{c", i)) {
                // "{{c" then cloze numbers, comma-separated as Anki allows ({{c1,3::…}}),
                // then "::". A list that reads as no number isn't a cloze, as in Anki.
                var j = i + 3
                while (j < n && j - (i + 3) < MAX_ORD_CHARS && (s[j] in '0'..'9' || s[j] == ',')) j++
                val ords = if (s.startsWith("::", j)) clozeNumbers(s.substring(i + 3, j)) else emptyList()
                if (ords.isNotEmpty()) {
                    flushText()
                    out.add(Tok.Open(ords))
                    depth++
                    i = j + 2
                    continue
                }
            } else if (depth > 0 && c == ':' && s.startsWith("::", i)) {
                flushText()
                out.add(Tok.Sep)
                i += 2
                continue
            } else if (depth > 0 && c == '}' && s.startsWith("}}", i)) {
                flushText()
                out.add(Tok.Close)
                depth--
                i += 2
                continue
            }
            text.append(c)
            i++
        }
        flushText()
        return out
    }

    // ── Tree builder ─────────────────────────────────────────────────────────────────────

    private object SepMarker

    private class Frame(val ords: List<Int>, val id: Int) {
        val children = ArrayList<Any>() // Node or SepMarker
    }

    private fun buildTree(tokens: List<Tok>): ParsedField {
        val root = ArrayList<Node>()
        val stack = ArrayList<Frame>()
        var nextId = 0

        fun add(item: Any) {
            if (stack.isEmpty()) {
                root.add(item as? Node ?: Node.Text("::"))
            } else {
                stack[stack.size - 1].children.add(item)
            }
        }

        for (tok in tokens) {
            when (tok) {
                is Tok.Text -> add(Node.Text(cleanText(tok.raw)))
                is Tok.Tag -> add(tok.tag)
                is Tok.Open -> stack.add(Frame(tok.ords, nextId++))
                is Tok.Sep -> add(SepMarker)
                is Tok.Close -> {
                    if (stack.isEmpty()) {
                        add(Node.Text("}}"))
                    } else {
                        add(finishCloze(stack.removeAt(stack.size - 1)))
                    }
                }
            }
        }
        // An unclosed cloze is closed at the end of the field. Anki would print it as
        // literal text, which on a review card would show the answer; hiding the rest of
        // the field is the safer reading of a typo.
        while (stack.isNotEmpty()) {
            add(finishCloze(stack.removeAt(stack.size - 1)))
        }
        return ParsedField(root, nextId)
    }

    private fun finishCloze(frame: Frame): Node.Cloze {
        val items = frame.children
        // Hint rule: the first `::` after the last nested cloze. For a cloze without nesting
        // this is the first `::`, which is exactly what the template's non-greedy regex does.
        var lastNested = -1
        for (k in items.indices) if (items[k] is Node.Cloze) lastNested = k
        var sepIndex = -1
        for (k in lastNested + 1 until items.size) {
            if (items[k] === SepMarker) {
                sepIndex = k
                break
            }
        }
        val contentItems = if (sepIndex >= 0) items.subList(0, sepIndex) else items
        val hintItems = if (sepIndex >= 0) items.subList(sepIndex + 1, items.size) else null

        val content = ArrayList<Node>(contentItems.size)
        for (item in contentItems) content.add(if (item === SepMarker) Node.Text("::") else item as Node)
        var isAnchor = false
        val firstNode = content.firstOrNull()
        if (firstNode is Node.Text && firstNode.text.startsWith("#")) {
            isAnchor = true
            content[0] = Node.Text(firstNode.text.substring(1))
        }
        val hint = hintItems?.let { flattenHint(it) }
        return Node.Cloze(frame.id, frame.ords[0], content, hint, isAnchor, ords = frame.ords)
    }

    /**
     * The cloze numbers in "1", "1,3" or "3,1,3": each once, ascending, as Anki reads them.
     * Zero and numbers too large to be a card are dropped; none left means not a cloze.
     */
    internal fun clozeNumbers(list: String): List<Int> =
        list.split(',').mapNotNull { part -> part.toIntOrNull()?.takeIf { it in 1..MAX_CLOZE_NUMBER } }.distinct().sorted()

    /** Anki's cloze numbers fit in 16 bits. */
    private const val MAX_CLOZE_NUMBER = 65_535

    private fun flattenHint(items: List<Any>): String {
        val sb = StringBuilder()
        val pending = ArrayDeque<Any>()
        pending.addAll(items)
        while (pending.isNotEmpty()) {
            when (val item = pending.removeFirst()) {
                SepMarker -> sb.append("::")
                is Node.Text -> sb.append(item.text)
                is Node.Tag -> if (item.name == "br") sb.append(' ')
                is Node.Cloze -> {
                    for (k in item.content.indices.reversed()) pending.addFirst(item.content[k])
                }
            }
        }
        return sb.toString().collapseWhitespace().trim()
    }

    private fun cleanText(raw: String): String {
        val withoutSound = if (raw.indexOf('[') >= 0) SOUND_TAG.replace(raw, "") else raw
        return Entities.decode(withoutSound)
    }
}

internal fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

internal fun Char.isHtmlSpace(): Boolean =
    this == ' ' || this == '\t' || this == '\n' || this == '\r' || this == '\u000C'

internal fun String.collapseWhitespace(): String {
    if (none { it.isHtmlSpace() }) return this
    val sb = StringBuilder(length)
    var inSpace = false
    for (c in this) {
        if (c.isHtmlSpace()) {
            if (!inSpace) sb.append(' ')
            inSpace = true
        } else {
            sb.append(c)
            inSpace = false
        }
    }
    return sb.toString()
}
