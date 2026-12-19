package com.ankiwear.mobile

import com.ankiwatch.core.MediaFile

/**
 * Picks which images go to the watch within a byte budget, a card's at a time: a card's files
 * (an occlusion card's image and its masks) go together or not at all, since a mask without
 * its image, or an image without the mask that hides its answer, is no use on the watch.
 * Files already picked for an earlier card aren't counted again. Once less than [minRoom] is
 * left, nothing more is prepared.
 */
internal object MediaBudget {

    fun pick(groups: List<List<String>>, budget: Long, minRoom: Long = 8L * 1024, prepare: (String) -> MediaFile?): List<MediaFile> {
        val picked = LinkedHashMap<String, MediaFile>()
        var total = 0L
        for (group in groups) {
            if (budget - total < minRoom) break
            val needed = group.distinct().filter { it !in picked }
            if (needed.isEmpty()) continue
            // A file the phone doesn't have doesn't hold the others back.
            val files = needed.mapNotNull(prepare)
            val size = files.sumOf { it.bytes.size.toLong() }
            if (total + size > budget) continue
            for (file in files) picked[file.name] = file
            total += size
        }
        return picked.values.toList()
    }

    /** What the phone sends back for the pictures the watch asked for ([com.ankiwatch.core.MediaTopUp]). */
    class Reply(val files: List<MediaFile>, val missing: List<String>)

    /**
     * The files of [names] that fit [budget], and the names the phone hasn't got at all. Names
     * neither sent nor missing didn't fit this time: the watch asks for them again.
     */
    fun reply(names: List<String>, budget: Long, minRoom: Long = 8L * 1024, prepare: (String) -> MediaFile?): Reply {
        val missing = ArrayList<String>()
        val files = pick(names.distinct().map { listOf(it) }, budget, minRoom) { name ->
            prepare(name).also { if (it == null) missing.add(name) }
        }
        return Reply(files, missing)
    }
}
