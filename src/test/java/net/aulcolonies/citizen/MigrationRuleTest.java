package net.aulcolonies.citizen;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Переселение: кто принимает и кто отдаёт жителя. */
class MigrationRuleTest {
    @Test void acceptsWithTwoFreeBedsAndEnoughFood() {
        assertTrue(MigrationRule.accepts(2, 100, 100), "Food exactly at the norm is enough");
        assertTrue(MigrationRule.accepts(5, 200, 100));
        assertTrue(MigrationRule.accepts(2, 0, 0));
    }

    @Test void keepsOneBedForBreeding() {
        assertFalse(MigrationRule.accepts(1, 1000, 100));
        assertFalse(MigrationRule.accepts(0, 1000, 100));
        assertFalse(MigrationRule.accepts(-3, 1000, 100));
    }

    @Test void refusesWithoutFood() {
        assertFalse(MigrationRule.accepts(5, 99, 100));
        assertFalse(MigrationRule.accepts(5, 0, 1));
    }

    @Test void overcrowdedVillageWithEnoughAdultsDonates() {
        assertTrue(MigrationRule.donates(0, 5));
        assertTrue(MigrationRule.donates(-2, 10), "Fewer beds than residents");
        assertFalse(MigrationRule.donates(0, 4), "The core of four adults stays");
        assertFalse(MigrationRule.donates(0, 0));
        assertFalse(MigrationRule.donates(1, 10), "A free bed means no overcrowding");
    }

    @Test void aVillageDoesNotBothAcceptAndDonate() {
        for (int beds = -3; beds <= 6; beds++)
            for (int adults = 0; adults <= 10; adults++)
                assertFalse(MigrationRule.accepts(beds, 1000, 0) && MigrationRule.donates(beds, adults), beds + " beds, " + adults + " adults");
    }

    @Test void constants() {
        assertEquals(4, MigrationRule.DONOR_MIN_ADULTS);
        assertEquals(1, MigrationRule.PER_CHECK);
    }
}
