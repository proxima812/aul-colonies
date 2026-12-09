package net.aulcolonies.village;

import org.junit.jupiter.api.Test;

import static net.aulcolonies.village.Reputation.Standing.*;
import static org.junit.jupiter.api.Assertions.*;

/** Репутация игрока: границы, уровни, торговля, множитель продажи и расчёт окна возврата. */
class ReputationTest {
    @Test void clampKeepsScoreInsideBounds() {
        assertEquals(0, Reputation.clamp(0));
        assertEquals(100, Reputation.clamp(100));
        assertEquals(100, Reputation.clamp(101));
        assertEquals(-100, Reputation.clamp(-101));
        assertEquals(100, Reputation.clamp(Long.MAX_VALUE));
        assertEquals(-100, Reputation.clamp(Long.MIN_VALUE));
        assertEquals(-37, Reputation.clamp(-37));
    }

    @Test void standingBoundaries() {
        assertEquals(OUTCAST, Reputation.standing(-100));
        assertEquals(OUTCAST, Reputation.standing(-50));
        assertEquals(SUSPECT, Reputation.standing(-49));
        assertEquals(SUSPECT, Reputation.standing(-11));
        assertEquals(NEUTRAL, Reputation.standing(-10));
        assertEquals(NEUTRAL, Reputation.standing(0));
        assertEquals(NEUTRAL, Reputation.standing(19));
        assertEquals(FRIEND, Reputation.standing(20));
        assertEquals(FRIEND, Reputation.standing(49));
        assertEquals(HONORED, Reputation.standing(50));
        assertEquals(HONORED, Reputation.standing(100));
    }

    @Test void standingLabels() {
        assertEquals("изгой", OUTCAST.label());
        assertEquals("изгой", OUTCAST.label(true));
        assertEquals("outcast", OUTCAST.label(false));
        assertEquals("друг деревни", FRIEND.label(true));
        assertEquals("honored guest", HONORED.label(false));
    }

    @Test void villageTradesWithEveryoneButOutcasts() {
        assertFalse(Reputation.trades(-100));
        assertFalse(Reputation.trades(-50));
        assertTrue(Reputation.trades(-49));
        assertTrue(Reputation.trades(0));
        assertTrue(Reputation.trades(100));
    }

    @Test void sellMultiplierGrowsWithStanding() {
        assertEquals(1.0, Reputation.sellMultiplier(-100));
        assertEquals(1.0, Reputation.sellMultiplier(-49));
        assertEquals(1.0, Reputation.sellMultiplier(0));
        assertEquals(1.0, Reputation.sellMultiplier(19));
        assertEquals(1.5, Reputation.sellMultiplier(20));
        assertEquals(1.5, Reputation.sellMultiplier(49));
        assertEquals(2.0, Reputation.sellMultiplier(50));
        assertEquals(2.0, Reputation.sellMultiplier(100));
    }

    @Test void settleRoundsTowardsZeroInEmeralds() {
        assertEquals(3, Reputation.settle(3.7), "Gift: whole emeralds only");
        assertEquals(1, Reputation.settle(1.0));
        assertEquals(0, Reputation.settle(0.99), "Less than an emerald is not counted");
        assertEquals(0, Reputation.settle(0));
        assertEquals(0, Reputation.settle(-0.5));
        assertEquals(0, Reputation.settle(-0.99));
        assertEquals(-2, Reputation.settle(-1.0), "Theft costs two per emerald");
        assertEquals(-2, Reputation.settle(-1.5), "One whole emerald stolen");
        assertEquals(-4, Reputation.settle(-2.99));
        assertEquals(-20, Reputation.settle(-10));
    }

    @Test void valueCountsAQuarterOfAStackAsOneEmerald() {
        assertEquals(1.0, Reputation.value(16, 64));
        assertEquals(4.0, Reputation.value(64, 64));
        assertEquals(0.5, Reputation.value(8, 64));
        assertEquals(2.0, Reputation.value(8, 16), "Stack of 16: batch is 4");
        assertEquals(3.0, Reputation.value(3, 1), "Unstackable items: one emerald each");
        assertEquals(5.0, Reputation.value(5, 2), "Tiny stacks never divide by zero");
        assertEquals(0.0, Reputation.value(0, 64));
    }

    @Test void settleOfValueEndToEnd() {
        assertEquals(4, Reputation.settle(Reputation.value(64, 64)));
        assertEquals(0, Reputation.settle(Reputation.value(15, 64)), "Fifteen items are below one emerald");
    }

    @Test void constantsAreConsistent() {
        assertEquals(OUTCAST, Reputation.standing(Reputation.clamp(Reputation.KILL_VILLAGER)), "Killing a villager makes an outcast");
        assertTrue(Reputation.THEFT_PER_EMERALD < 0 && Reputation.GIFT_PER_EMERALD > 0);
        assertTrue(Reputation.MIN < Reputation.MAX);
    }
}
