package net.aulcolonies.village;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static net.aulcolonies.village.VillageTier.*;
import static org.junit.jupiter.api.Assertions.*;

/** Уровни поселения: пороги жителей и домов, следующий уровень, строка прогресса на двух языках. */
class VillageTierTest {
    @Test void thresholdsAreInclusiveAndBothConditionsMustHold() {
        assertEquals(HAMLET, VillageTier.of(0, 0));
        assertEquals(HAMLET, VillageTier.of(5, 1), "Not enough residents for a village");
        assertEquals(HAMLET, VillageTier.of(6, 0), "Residents without a house stay a hamlet");
        assertEquals(VILLAGE, VillageTier.of(6, 1));
        assertEquals(VILLAGE, VillageTier.of(11, 2));
        assertEquals(VILLAGE, VillageTier.of(12, 2), "Enough residents, too few houses");
        assertEquals(LARGE_VILLAGE, VillageTier.of(12, 3));
        assertEquals(LARGE_VILLAGE, VillageTier.of(24, 5));
        assertEquals(LARGE_VILLAGE, VillageTier.of(25, 5), "Town needs six houses");
        assertEquals(TOWN, VillageTier.of(25, 6));
        assertEquals(TOWN, VillageTier.of(1000, 1000));
        assertEquals(HAMLET, VillageTier.of(1000, 0), "Many residents without any house");
    }

    @Test void nextWalksTheLadderAndStopsAtTown() {
        assertEquals(Optional.of(VILLAGE), HAMLET.next());
        assertEquals(Optional.of(LARGE_VILLAGE), VILLAGE.next());
        assertEquals(Optional.of(TOWN), LARGE_VILLAGE.next());
        assertEquals(Optional.empty(), TOWN.next());
    }

    @Test void exposesThresholdsAndLabels() {
        assertEquals(6, VILLAGE.residents());
        assertEquals(1, VILLAGE.buildings());
        assertEquals(25, TOWN.residents());
        assertEquals(6, TOWN.buildings());
        assertEquals("хутор", HAMLET.label());
        assertEquals("хутор", HAMLET.label(true));
        assertEquals("hamlet", HAMLET.label(false));
        assertEquals("large village", LARGE_VILLAGE.label(false));
        assertEquals("город", TOWN.label(true));
    }

    @Test void progressSaysWhatIsLeftInRussianByDefault() {
        assertEquals("до уровня «деревня»: жителей 0/6, домов 0/1", VillageTier.progress(0, 0));
        assertEquals("до уровня «село»: жителей 8/12, домов 1/3", VillageTier.progress(8, 1));
        assertEquals("до уровня «город»: жителей 12/25, домов 3/6", VillageTier.progress(12, 3, true));
        assertEquals("высший уровень", VillageTier.progress(25, 6));
    }

    @Test void progressInEnglish() {
        assertEquals("to village: residents 2/6, houses 0/1", VillageTier.progress(2, 0, false));
        assertEquals("to large village: residents 8/12, houses 1/3", VillageTier.progress(8, 1, false));
        assertEquals("to town: residents 20/25, houses 4/6", VillageTier.progress(20, 4, false));
        assertEquals("highest tier", VillageTier.progress(30, 9, false));
    }

    @Test void progressFollowsTheCurrentTierNotTheResidentsAlone() {
        // 12 жителей, но 2 дома: это ещё деревня, следующая цель — село с теми же 12/3.
        assertEquals("до уровня «село»: жителей 12/12, домов 2/3", VillageTier.progress(12, 2));
    }
}
