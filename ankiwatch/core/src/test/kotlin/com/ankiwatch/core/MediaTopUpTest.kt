package com.ankiwatch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class MediaTopUpTest {

    private fun card(question: String = "", cloze: String = "", extras: List<Pair<String, String>> = emptyList(), occlusion: OcclusionCard? = null) =
        PackCard(1, 0, 4, emptyList(), question, "", cloze, if (cloze.isEmpty()) 0 else 1, extras, occlusion = occlusion)

    @Test
    fun aDownloadedCardsPicturesAreAllFound() {
        val o = OcclusionCard(
            image = "heart.png", shapes = "", clozeNumber = 1, questionMask = "m-Q.svg", answerMask = "m-A.svg",
            header = "<img src=\"title.png\">", extras = listOf("Note" to "<img src=\"note.png\">")
        )
        assertEquals(listOf("heart.png", "m-Q.svg", "m-A.svg", "title.png", "note.png"), card(occlusion = o).images())
        val c = card(cloze = "Map <img src=\"india%20map.jpg\"> {{c1::<img src=\"answer.png\">}}", extras = listOf("Extra" to "<img src='x.webp'>"))
        assertEquals(listOf("india%20map.jpg", "answer.png", "x.webp"), c.images())
        assertEquals(listOf("web-0123456789abcdef.img"), card(question = "<img src=\"web-0123456789abcdef.img\"> <img src=\"https://x/y.png\">").images())
    }

    @Test
    fun theWatchAsksOnlyForWhatItLacksAndThePhoneMightHave() {
        val now = 1_000_000_000L
        val have = setOf("a.png")
        val said = mapOf("b.png" to now - 60_000, "c.png" to now - MediaTopUp.RETRY_MS - 1)
        val needed = listOf("a.png", "b.png", "c.png", "d.png", "d.png", "../evil.png", "")
        // a: here; b: the phone lacks it, said a minute ago; c: said long ago, asked again.
        assertEquals(listOf("c.png", "d.png"), MediaTopUp.batch(needed, have::contains, said, now))
        assertEquals(1, MediaTopUp.notOnPhone(needed, have::contains, said, now))
        // Once it's here, it isn't counted as missing any more.
        assertEquals(0, MediaTopUp.notOnPhone(needed, (have + "b.png")::contains, said, now))
    }

    @Test
    fun aBatchFitsAMessage() {
        val many = (1..1_000).map { "picture-$it.png" }
        val batch = MediaTopUp.batch(many, { false }, emptyMap(), 0)
        assertEquals(MediaTopUp.MAX_NAMES, batch.size)
        assertEquals(many.take(MediaTopUp.MAX_NAMES), batch)
        // Long names: as many as fit the byte cap, never one over.
        val long = (1..1_000).map { "x".repeat(240) + "$it.png" }
        val cut = MediaTopUp.batch(long, { false }, emptyMap(), 0)
        assertTrue(cut.sumOf { PayloadBudget.utf8Length(it) + 4 } <= MediaTopUp.MAX_NAME_BYTES)
        assertTrue(cut.size >= 100)
    }

    @Test
    fun repeatedRoundsEndWithEveryPictureHereOrKnownMissing() {
        // A model of the exchange: each round the phone sends what fits and names what it lacks.
        val rnd = Random(5)
        repeat(300) { seed ->
            val onPhone = HashSet<String>()
            val needed = List(rnd.nextInt(1, 900)) { "p${rnd.nextInt(600)}.png" }
            needed.forEach { if (rnd.nextInt(4) != 0) onPhone.add(it) }
            val here = HashSet<String>()
            val said = HashMap<String, Long>()
            var rounds = 0
            while (true) {
                val ask = MediaTopUp.batch(needed, here::contains, said, 0)
                if (ask.isEmpty()) break
                rounds++
                assertTrue("seed $seed: no end", rounds < 100)
                val room = rnd.nextInt(1, 60)
                ask.filter { it in onPhone }.take(room).forEach { here.add(it) }
                ask.filter { it !in onPhone }.forEach { said[it] = 0 }
            }
            for (n in needed) assertTrue("seed $seed: $n", n in here || n !in onPhone)
            assertEquals(needed.toSet().count { it !in onPhone }, MediaTopUp.notOnPhone(needed, here::contains, said, 0))
        }
    }
}
