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
}
