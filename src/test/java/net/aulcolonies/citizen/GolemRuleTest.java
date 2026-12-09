package net.aulcolonies.citizen;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Сколько железных големов нужно деревне. */
class GolemRuleTest {
    @Test void smallVillagesWantNoGolem() {
        for (int residents = 0; residents < GolemRule.MIN_RESIDENTS; residents++) assertEquals(0, GolemRule.wanted(residents), "residents " + residents);
    }

    @Test void atLeastOneGolemFromTheThreshold() {
        assertEquals(1, GolemRule.wanted(6));
        assertEquals(1, GolemRule.wanted(9));
        assertEquals(1, GolemRule.wanted(10));
        assertEquals(1, GolemRule.wanted(19));
    }

    @Test void oneGolemPerTenResidentsAfterThat() {
        assertEquals(2, GolemRule.wanted(20));
        assertEquals(2, GolemRule.wanted(29));
        assertEquals(3, GolemRule.wanted(30));
        assertEquals(10, GolemRule.wanted(100));
    }

    @Test void negativeResidentsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> GolemRule.wanted(-1));
        assertThrows(IllegalArgumentException.class, () -> GolemRule.shortfall(-1, 0));
    }

    @Test void shortfallIsWantedMinusExisting() {
        assertEquals(0, GolemRule.shortfall(5, 0), "Below the threshold");
        assertEquals(1, GolemRule.shortfall(6, 0));
        assertEquals(0, GolemRule.shortfall(6, 1));
        assertEquals(0, GolemRule.shortfall(6, 3), "More golems than wanted is not a shortfall");
        assertEquals(1, GolemRule.shortfall(20, 1));
        assertEquals(2, GolemRule.shortfall(30, 1));
        assertEquals(0, GolemRule.shortfall(20, 2));
        assertEquals(1, GolemRule.shortfall(6, -3), "A negative count is treated as none");
    }

    @Test void constantsDescribeTheVanillaRecipe() {
        assertEquals(4, GolemRule.IRON_BLOCKS);
        assertEquals(10, GolemRule.RESIDENTS_PER_GOLEM);
        assertEquals(6, GolemRule.MIN_RESIDENTS);
    }
}
