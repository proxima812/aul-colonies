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
        assertEquals(UNLOADED, decide(false, true, false, 9, 0), "Beds of an unloaded territory are unknown");
        assertEquals(UNLOADED, decide(false, false, false, 9, 0), "Loading is checked before the builder");
        assertEquals(ENOUGH_BEDS, decide(false, false, true, 3, 4), "Enough beds need no builder");
        assertEquals(NO_BUILDER, decide(false, false, true, 3, 3), "A house is needed, the builder is not assigned yet");
    }

    @Test void housingNeedIgnoresBuilderAndOpenSite() {
        assertTrue(HousingRule.needsHousing(new HousingRule.Input(false, false, true, 3, 3)), "No builder yet: still a need");
        assertTrue(HousingRule.needsHousing(new HousingRule.Input(true, true, true, 5, 2)), "Open site: the need stays until beds appear");
        assertFalse(HousingRule.needsHousing(new HousingRule.Input(false, false, true, 3, 4)));
        assertFalse(HousingRule.needsHousing(new HousingRule.Input(false, true, false, 9, 0)), "Unloaded territory: no known need");
    }

    @Test void rejectsNegativeCounts() {
        assertThrows(IllegalArgumentException.class, () -> new HousingRule.Input(false, true, true, -1, 0));
        assertThrows(IllegalArgumentException.class, () -> new HousingRule.Input(false, true, true, 0, -1));
    }
}
