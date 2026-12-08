package net.aulcolonies.construction;

import org.junit.jupiter.api.Test;

import static net.aulcolonies.construction.HousingRule.Decision.*;
import static org.junit.jupiter.api.Assertions.*;

class HousingRuleTest {
    private static HousingRule.Decision decide(boolean siteOpen, boolean builder, boolean loaded, int residents, int beds) {
        return HousingRule.decide(new HousingRule.Input(siteOpen, builder, loaded, residents, beds));
    }

    @Test void buildsWhenNoFreeBedIsLeft() {
        assertEquals(BUILD, decide(false, true, true, 1, 0));
        assertEquals(BUILD, decide(false, true, true, 3, 3), "Population cannot grow without a free bed");
        assertEquals(BUILD, decide(false, true, true, 5, 2), "More residents than beds");
        assertEquals(ENOUGH_BEDS, decide(false, true, true, 3, 4));
        assertEquals(ENOUGH_BEDS, decide(false, true, true, 0, 1));
    }

    @Test void waitsInFixedOrder() {
        assertEquals(SITE_OPEN, decide(true, false, false, 9, 0), "Open site wins over everything");
        assertEquals(NO_BUILDER, decide(false, false, false, 9, 0), "Builder is checked before loading");
        assertEquals(UNLOADED, decide(false, true, false, 9, 0), "Beds of an unloaded territory are unknown");
    }

    @Test void rejectsNegativeCounts() {
        assertThrows(IllegalArgumentException.class, () -> new HousingRule.Input(false, true, true, -1, 0));
        assertThrows(IllegalArgumentException.class, () -> new HousingRule.Input(false, true, true, 0, -1));
    }
}
