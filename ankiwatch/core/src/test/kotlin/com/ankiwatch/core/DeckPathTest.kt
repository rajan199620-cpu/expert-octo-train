package com.ankiwatch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

class DeckPathTest {

    @Test
    fun aDecksOwnNameAndTheDecksAboveIt() {
        val name = "UPSC::GS1::Geography::Landforms::00 Covered"
        assertEquals("00 Covered", DeckPath.leaf(name))
        assertEquals("… › Geography › Landforms", DeckPath.parentLabel(name, 2))
        assertEquals("UPSC › GS1 › Geography › Landforms", DeckPath.parentLabel(name, 9))
        assertEquals("Landforms › 00 Covered", DeckPath.short(name))
        assertNull(DeckPath.parentLabel("Law", 2))
        assertEquals("Law", DeckPath.short("Law"))
        assertEquals("Polity › DPSP", DeckPath.short("Polity :: DPSP"))
    }

    @Test
    fun subdecksOfTheSameNameAreToldApart() {
        val names = listOf(
            "UPSC::GS1::Geography::00 Covered",
            "UPSC::GS2::Polity::00 Covered",
            "UPSC::GS1::History::Modern::00 Covered",
            "UPSC::GS3::History::Modern::00 Covered",
            "Law::BNS",
            "00 Covered"
        )
        assertEquals(
            listOf(
                "… › GS1 › Geography",
                "… › GS2 › Polity",
                "… › GS1 › History › Modern",
                "… › GS3 › History › Modern",
                "Law",
                null
            ),
            DeckPath.parentLabels(names)
        )
    }

    @Test
    fun oneLevelMoreOnlyWhereTwoLevelsLookAlike() {
        val names = listOf("A::X::Geo::00 Covered", "B::X::Geo::00 Covered", "A::Polity::00 Covered")
        assertEquals(listOf("A › X › Geo", "B › X › Geo", "A › Polity"), DeckPath.parentLabels(names))
    }

    @Test
    fun asManyLevelsAsItTakes() {
        // Alike for three levels up: shown from where they part, whatever the depth.
        val names = listOf("A::Q::X::Geo::00 Covered", "B::Q::X::Geo::00 Covered", "C::00 Covered")
        assertEquals(listOf("A › Q › X › Geo", "B › Q › X › Geo", "C"), DeckPath.parentLabels(names))
        // Thirty levels deep, apart only at the top: the whole path, quickly.
        val middle = (2..30).joinToString("::") { "L$it" }
        val labels = DeckPath.parentLabels(listOf("R1::$middle::00", "R2::$middle::00"))
        assertEquals("R1 › " + middle.replace("::", " › "), labels[0])
        assertEquals("R2 › " + middle.replace("::", " › "), labels[1])
    }

    @Test
    fun decksAreListedParentByParentWithNumbersByValue() {
        val names = listOf(
            "UPSC::GS10::00 Covered", "upsc::GS2::Polity::00 Covered", "UPSC::GS2::00 Covered", "Law::BNS::Chapter 10",
            "Law::BNS::Chapter 9", "Law", "UPSC::GS2", "law::bns::chapter 9", "UPSC::GS 2::x", "A::007", "A::7", "A::99999999999999999999"
        )
        assertEquals(
            listOf(
                "A::007", "A::7", "A::99999999999999999999", "Law", "Law::BNS::Chapter 9", "law::bns::chapter 9", "Law::BNS::Chapter 10",
                "UPSC::GS 2::x", "UPSC::GS2", "UPSC::GS2::00 Covered", "upsc::GS2::Polity::00 Covered", "UPSC::GS10::00 Covered"
            ),
            names.sortedWith(DeckPath.order)
        )
    }

    @Test
    fun theOrderIsATrueOrderOnRandomNames() {
        val rnd = Random(11)
        val parts = listOf("a", "A", "b", "1", "01", "10", "2", "x9", "X10", "", " ", "GS 2", "gs2")
        val names = List(300) { List(1 + rnd.nextInt(4)) { parts[rnd.nextInt(parts.size)] }.joinToString("::") }
        for (a in names) for (b in names) {
            val ab = DeckPath.order.compare(a, b)
            assertEquals("$a vs $b", -Integer.signum(DeckPath.order.compare(b, a)), Integer.signum(ab))
            if (ab == 0) assertEquals(a, b)
        }
        // Sorting twice, or from another start, gives the same list (a consistent order).
        assertEquals(names.sortedWith(DeckPath.order), names.shuffled(rnd).sortedWith(DeckPath.order))
    }

    @Test
    fun randomCollectionsAlwaysEndWithEveryDeckToldApart() {
        val rnd = Random(7)
        repeat(2_000) { seed ->
            val parts = listOf("UPSC", "GS1", "GS2", "Geo", "Modern", "00 Covered", "PYQ")
            val names = List(1 + rnd.nextInt(8)) { List(1 + rnd.nextInt(5)) { parts[rnd.nextInt(parts.size)] }.joinToString("::") }.distinct()
            val labels = DeckPath.parentLabels(names)
            val shown = names.indices.map { DeckPath.leaf(names[it]) to labels[it] }
            assertEquals("seed $seed: $names → $labels", names.size, shown.distinct().size)
        }
    }
}
