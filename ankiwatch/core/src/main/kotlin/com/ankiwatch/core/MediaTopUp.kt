package com.ankiwatch.core

/** The media images a downloaded card shows: what the watch must have to show it whole. */
fun PackCard.images(): List<String> {
    val out = LinkedHashSet<String>()
    occlusion?.let { o ->
        out.addAll(o.media)
        out.addAll(MediaName.images(o.header))
        o.extras.forEach { out.addAll(MediaName.images(it.second)) }
    }
    out.addAll(MediaName.images(clozeContent))
    extras.forEach { out.addAll(MediaName.images(it.second)) }
    out.addAll(MediaName.images(question))
    out.addAll(MediaName.images(answer))
    return out.toList()
}

/**
 * Pictures a download's cards show but the watch hasn't got: the download ran out of room for
 * them (24 MB a download), the phone hadn't got them yet when it made the download (images
 * imported after), or the watch lost them. The watch asks the phone for them a batch at a
 * time ([batch]); those the phone hasn't got either aren't asked for again for a while.
 */
object MediaTopUp {
    /** Names asked for at once; their text stays well inside a Data Layer message. */
    const val MAX_NAMES = 200
    const val MAX_NAME_BYTES = 40_000

    /** A picture the phone said it hasn't got isn't asked for again for this long. */
    const val RETRY_MS = 30 * 60_000L

    /**
     * The next names to ask the phone for: those in [needed] the watch hasn't got ([has]) and
     * the phone hasn't lately said it lacks ([notOnPhone]: name → when it said so), each once,
     * in order, as many as fit [MAX_NAMES] and [MAX_NAME_BYTES].
     */
    fun batch(needed: Collection<String>, has: (String) -> Boolean, notOnPhone: Map<String, Long>, now: Long): List<String> {
        val out = LinkedHashSet<String>()
        var bytes = 0
        for (name in needed) {
            if (out.size >= MAX_NAMES) break
            if (name in out || !MediaName.isMediaFile(name)) continue
            val said = notOnPhone[name]
            if (said != null && now - said < RETRY_MS) continue
            if (has(name)) continue
            val size = PayloadBudget.utf8Length(name) + 4
            if (bytes + size > MAX_NAME_BYTES) break
            bytes += size
            out.add(name)
        }
        return out.toList()
    }

    /** How many of [needed] the phone lately said it hasn't got and the watch still lacks. */
    fun notOnPhone(needed: Collection<String>, has: (String) -> Boolean, notOnPhone: Map<String, Long>, now: Long): Int =
        needed.toSet().count { name -> notOnPhone[name]?.let { now - it < RETRY_MS } == true && !has(name) }
}
