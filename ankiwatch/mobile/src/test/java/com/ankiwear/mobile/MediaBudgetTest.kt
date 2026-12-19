package com.ankiwear.mobile

import com.ankiwatch.core.MediaFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** A card's images go to the watch together or not at all, within the budget. */
class MediaBudgetTest {

    private fun file(name: String, size: Int) = MediaFile(name, ByteArray(size))

    @Test
    fun aCardsImageAndMasksGoTogether() {
        val sizes = mapOf("a.png" to 6_000, "a-Q.svg" to 500, "a-A.svg" to 500, "b.png" to 3_000, "c.png" to 1_000)
        val prepare = { name: String -> sizes[name]?.let { file(name, it) } }
        // 8,000 bytes: card A's three files (7,000) fit; card B's then doesn't, card C's does.
        val picked = MediaBudget.pick(listOf(listOf("a.png", "a-Q.svg", "a-A.svg"), listOf("b.png"), listOf("c.png")), 8_000, minRoom = 0, prepare = prepare)
        assertEquals(listOf("a.png", "a-Q.svg", "a-A.svg", "c.png"), picked.map { it.name })
        // 6,500: card A's three don't fit together, so none of them goes, not the image alone.
        val tight = MediaBudget.pick(listOf(listOf("a.png", "a-Q.svg", "a-A.svg"), listOf("b.png")), 6_500, minRoom = 0, prepare = prepare)
        assertEquals(listOf("b.png"), tight.map { it.name })
        // A file shared with an earlier card isn't counted twice; one the phone lacks doesn't block.
        val shared = MediaBudget.pick(listOf(listOf("b.png"), listOf("b.png", "missing.png", "c.png")), 4_000, minRoom = 0, prepare = prepare)
        assertEquals(listOf("b.png", "c.png"), shared.map { it.name })
    }

    @Test
    fun randomBudgetsNeverOverflowOrSplitACard() {
        val rnd = Random(5)
        repeat(2_000) { run ->
            val sizes = (0 until 30).associate { "f$it" to rnd.nextInt(0, 5_000) }
            val groups = List(rnd.nextInt(0, 20)) { List(rnd.nextInt(1, 4)) { "f${rnd.nextInt(30)}" } }
            val budget = rnd.nextLong(0, 40_000)
            var prepared = 0
            val picked = MediaBudget.pick(groups, budget) { name -> prepared++; file(name, sizes.getValue(name)) }
            assertTrue("run $run", picked.sumOf { it.bytes.size.toLong() } <= budget)
            assertEquals("run $run: a file twice", picked.size, picked.map { it.name }.toSet().size)
            val names = picked.map { it.name }.toSet()
            // No card is split: when some of a card's files are missing, each of its files that
            // did go came with another card that went whole.
            for ((g, group) in groups.withIndex()) {
                if (group.all { it in names }) continue
                for (f in group.filter { it in names }) {
                    val broughtBy = groups.withIndex().any { (h, other) -> h != g && f in other && other.all { it in names } }
                    assertTrue("run $run: $group split, $f went alone ($names)", broughtBy)
                }
            }
            assertTrue(prepared <= groups.sumOf { it.size })
        }
    }

    @Test
    fun aReplySendsWhatFitsAndNamesWhatThePhoneHasNot() {
        val sizes = mapOf("a.png" to 400, "b.png" to 500, "c.png" to 300)
        val reply = MediaBudget.reply(listOf("a.png", "gone.png", "b.png", "a.png", "c.png"), budget = 1_000, minRoom = 1) { name ->
            sizes[name]?.let { file(name, it) }
        }
        // a and b fill 900 of 1000; c (300) waits for the next round; gone isn't on the phone.
        assertEquals(listOf("a.png", "b.png"), reply.files.map { it.name })
        assertEquals(listOf("gone.png"), reply.missing)
        val next = MediaBudget.reply(listOf("c.png"), budget = 1_000, minRoom = 1) { name -> sizes[name]?.let { file(name, it) } }
        assertEquals(listOf("c.png"), next.files.map { it.name })
        assertEquals(emptyList<String>(), next.missing)
    }
}
