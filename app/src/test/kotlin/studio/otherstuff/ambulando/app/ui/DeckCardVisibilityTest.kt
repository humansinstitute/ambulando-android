package studio.otherstuff.ambulando.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.app.ui.deck.DeckCard
import studio.otherstuff.ambulando.app.ui.deck.GoalsOnDeckAndHome

class DeckCardVisibilityTest {
    @Test fun canvasIsAbsentUntilTheWorkspaceFlagIsOn() {
        assertFalse(DeckCard.CANVAS in DeckCard.visible(hasPins = true))
        assertFalse(DeckCard.CANVAS in DeckCard.visible(hasPins = false, canvasEnabled = false))
        assertTrue(DeckCard.CANVAS in DeckCard.visible(hasPins = false, canvasEnabled = true))
    }

    @Test fun theFlagKeepsTheWebOrderAndTheOtherCards() {
        val on = DeckCard.visible(hasPins = true, canvasEnabled = true)
        assertEquals(DeckCard.entries.toList(), on)
        assertEquals(on - DeckCard.CANVAS, DeckCard.visible(hasPins = true, canvasEnabled = false))
        assertEquals(on - DeckCard.CANVAS - DeckCard.PINNED, DeckCard.visible(hasPins = false))
    }

    @Test fun aSavedCanvasChoiceFallsBackToInboxWhenTheCardGoesAway() {
        val cards = DeckCard.visible(hasPins = false, canvasEnabled = false)
        val stored = DeckCard.CANVAS.key
        val target = cards.indexOf(DeckCard.fromKey(stored)).takeIf { it >= 0 } ?: cards.indexOf(DeckCard.INBOX)
        assertEquals(DeckCard.INBOX, cards[target])
    }

    @Test fun goalsAreHiddenFromDeckAndHome() {
        assertFalse(GoalsOnDeckAndHome)
    }
}
