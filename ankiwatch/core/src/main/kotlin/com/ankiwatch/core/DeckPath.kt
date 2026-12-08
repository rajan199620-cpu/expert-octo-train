package com.ankiwatch.core

/**
 * Deck names as a watch shows them. AnkiDroid names a subdeck by its whole path
 * ("UPSC::Geography::Landforms::00 Covered"); a watch has room for its own name and a
 * line of the decks above it, so that line names the nearest of them, as many as it takes
 * to tell apart subdecks that share a name ("00 Covered" under several topics).
 */
object DeckPath {

    private const val SEPARATOR = " › "
    private const val MORE = "…"

    /** The deck's own name: the last part of its path. */
    fun leaf(name: String): String = name.substringAfterLast("::").trim().ifEmpty { name.trim() }

    /** The decks above it, top first, empty for a top-level deck. */
    fun parents(name: String): List<String> = name.split("::").dropLast(1).map { it.trim() }.filter { it.isNotEmpty() }

    /** The nearest [levels] decks above [name], "… › " first when there are more; null at the top. */
    fun parentLabel(name: String, levels: Int): String? {
        val parents = parents(name)
        if (parents.isEmpty() || levels <= 0) return null
        val shown = parents.takeLast(levels).joinToString(SEPARATOR)
        return if (levels < parents.size) MORE + SEPARATOR + shown else shown
    }

    /** "Landforms › 00 Covered": the deck and the one just above it, for a line of text. */
    fun short(name: String): String = parents(name).lastOrNull()?.let { it + SEPARATOR + leaf(name) } ?: leaf(name)

    /**
     * Deck paths in the order a deck list shows them: parent by parent, ignoring case, with
     * numbers by value ("GS2" before "GS10", "Chapter 9" before "Chapter 10"), and a deck right
     * before its own subdecks.
     */
    val order: Comparator<String> = Comparator { a, b ->
        val x = a.split("::").map { it.trim() }
        val y = b.split("::").map { it.trim() }
        for (i in 0 until minOf(x.size, y.size)) {
            val c = naturalCompare(x[i], y[i])
            if (c != 0) return@Comparator c
        }
        x.size.compareTo(y.size).takeIf { it != 0 } ?: a.compareTo(b)
    }

    private fun naturalCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                val si = i
                val sj = j
                while (i < a.length && a[i].isDigit()) i++
                while (j < b.length && b[j].isDigit()) j++
                // By value, without overflow: fewer digits (leading zeros aside) is smaller.
                val na = a.substring(si, i).trimStart('0')
                val nb = b.substring(sj, j).trimStart('0')
                if (na.length != nb.length) return na.length.compareTo(nb.length)
                val c = na.compareTo(nb)
                if (c != 0) return c
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++
                j++
            }
        }
        // Alike but for case or leading zeros: equal here, so later parts decide; the whole
        // path breaks the tie last ([order]).
        return (a.length - i).compareTo(b.length - j)
    }

    /**
     * For each of [names], the line of decks above it ([parentLabel]): the nearest [levels], or
     * more where that leaves two decks of the same name looking alike, up to the whole path.
     */
    fun parentLabels(names: List<String>, levels: Int = 2): List<String?> {
        val depth = IntArray(names.size) { minOf(levels, parents(names[it]).size) }
        // Each round shows one more level for the decks still alike, so it ends within the deepest path.
        while (true) {
            val alike = names.indices.groupBy { leaf(names[it]) to parentLabel(names[it], depth[it]) }
                .values.filter { group -> group.map { names[it] }.distinct().size > 1 }
            var grew = false
            for (group in alike) for (i in group) {
                if (depth[i] < parents(names[i]).size) {
                    depth[i]++
                    grew = true
                }
            }
            if (!grew) break
        }
        return names.indices.map { parentLabel(names[it], depth[it]) }
    }
}
