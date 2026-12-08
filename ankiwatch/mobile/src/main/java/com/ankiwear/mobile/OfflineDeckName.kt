package com.ankiwear.mobile

/**
 * The name an offline download of [deckId] goes by: AnkiDroid's own, from [decks] (id and
 * name), so a deck renamed since the watch listed it (or refreshed it) shows its new name;
 * [asked], the watch's, when AnkiDroid's deck list couldn't be read. Null when AnkiDroid no
 * longer has the deck: then there is nothing to download, rather than another deck's cards.
 */
internal fun offlineDeckName(decks: List<Pair<Long, String>>, deckId: Long, asked: String): String? {
    if (decks.isEmpty()) return asked
    return decks.firstOrNull { it.first == deckId }?.second
}
