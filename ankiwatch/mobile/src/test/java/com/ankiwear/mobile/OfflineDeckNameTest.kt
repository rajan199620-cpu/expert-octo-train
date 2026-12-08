package com.ankiwear.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OfflineDeckNameTest {

    private val decks = listOf(1L to "UPSC::GS1::Geography::00 Covered", 2L to "Law::BNS")

    @Test
    fun aDownloadGoesByAnkiDroidsCurrentName() {
        // Renamed on the phone since the watch listed it: the new name.
        assertEquals("UPSC::GS1::Geography::00 Covered", offlineDeckName(decks, 1, "UPSC::Geography::00 Covered"))
        assertEquals("Law::BNS", offlineDeckName(decks, 2, "Law::BNS"))
    }

    @Test
    fun aDeletedDeckIsNotDownloaded() {
        assertNull(offlineDeckName(decks, 3, "Old::Deck"))
    }

    @Test
    fun withoutAnkiDroidsListTheWatchsNameIsKept() {
        assertEquals("Old::Deck", offlineDeckName(emptyList(), 3, "Old::Deck"))
    }
}
