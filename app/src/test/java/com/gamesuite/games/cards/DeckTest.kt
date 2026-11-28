package com.gamesuite.games.cards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeckTest {
    @Test fun freshDeckHas52UniqueCardsWithStableIds() {
        val deck = Deck.fresh52()
        assertEquals(52, deck.size)
        assertEquals((0..51).toList(), deck.map { it.id })
        assertEquals(52, deck.map { it.rank to it.suit }.toSet().size)
    }

    @Test fun everySuitHasThirteenRanks() {
        val bySuit = Deck.fresh52().groupBy { it.suit }
        assertEquals(Suit.entries.toSet(), bySuit.keys)
        bySuit.values.forEach { assertEquals(Rank.entries.toSet(), it.map { c -> c.rank }.toSet()) }
    }

    @Test fun freshDeckIsDeterministic() {
        assertEquals(Deck.fresh52(), Deck.fresh52())
    }

    @Test fun shuffledDeckKeepsTheSameCards() {
        val shuffled = Deck.shuffled52()
        assertEquals(52, shuffled.size)
        assertEquals(Deck.fresh52().toSet(), shuffled.toSet())
    }

    @Test fun rankValuesAreTwoThroughFourteenAscending() {
        assertEquals((2..14).toList(), Rank.entries.map { it.value })
        assertEquals(14, Rank.ACE.value)
    }

    @Test fun suitColours() {
        assertTrue(Suit.HEARTS.isRed && Suit.DIAMONDS.isRed)
        assertFalse(Suit.CLUBS.isRed || Suit.SPADES.isRed)
    }

    @Test fun labelCombinesRankAndSuitSymbol() {
        assertEquals("10♥", Card(Rank.TEN, Suit.HEARTS, 0).label)
        assertEquals("A♠", Card(Rank.ACE, Suit.SPADES, 0).label)
    }

    @Test fun toVisualHidesLabelWhenFaceDown() {
        val c = Card(Rank.KING, Suit.DIAMONDS, 7)
        val up = c.toVisual()
        assertEquals(7, up.id)
        assertEquals(c.label, up.label)
        assertFalse(up.faceDown)
        val down = c.toVisual(faceDown = true)
        assertEquals("", down.label)
        assertTrue(down.faceDown)
    }
}
