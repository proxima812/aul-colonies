package net.aulcolonies.construction;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Запас кроватей, нехватка и порядок жилых чертежей (план роста R1 и R6). */
class HousingOrderTest {
    private static HousingRule.Input input(int residents, int beds) {
        return new HousingRule.Input(false, true, true, residents, beds);
    }

    private static HousingRule.House house(String id, int beds) {
        return new HousingRule.House(id, beds);
    }

    @Test void spareBedsGrowWithPopulation() {
        assertEquals(1, HousingRule.spareBeds(0));
        assertEquals(1, HousingRule.spareBeds(1));
        assertEquals(1, HousingRule.spareBeds(4));
        assertEquals(2, HousingRule.spareBeds(5));
        assertEquals(2, HousingRule.spareBeds(8));
        assertEquals(3, HousingRule.spareBeds(9));
        assertEquals(3, HousingRule.spareBeds(12));
        assertEquals(4, HousingRule.spareBeds(13));
        assertThrows(IllegalArgumentException.class, () -> HousingRule.spareBeds(-1));
    }

    @Test void shortageIsSpareMinusFreeBedsNotBelowZero() {
        assertEquals(2, HousingRule.shortage(input(1, 0)), "One resident, no beds: the resident's bed and the spare one");
        assertEquals(1, HousingRule.shortage(input(3, 3)), "No free bed, one is needed");
        assertEquals(0, HousingRule.shortage(input(3, 4)));
        assertEquals(0, HousingRule.shortage(input(0, 10)), "Plenty of beds");
        assertEquals(2, HousingRule.shortage(input(8, 8)));
        assertEquals(5, HousingRule.shortage(input(12, 10)));
        assertEquals(6, HousingRule.shortage(input(12, 9)));
        assertEquals(0, HousingRule.shortage(input(12, 15)));
    }

    @Test void shortageAgreesWithNeedsHousing() {
        for (int residents = 0; residents <= 20; residents++)
            for (int beds = 0; beds <= 25; beds++) {
                var in = input(residents, beds);
                assertEquals(HousingRule.needsHousing(in), HousingRule.shortage(in) > 0, residents + " residents, " + beds + " beds");
            }
    }

    @Test void shortageOfOneStartsWithTwoBedHousesById() {
        var houses = List.of(house("aul:big", 6), house("aul:small", 1), house("aul:pair_b", 2), house("aul:pair_a", 2), house("aul:mid", 4));
        assertEquals(List.of("aul:pair_a", "aul:pair_b", "aul:small", "aul:mid", "aul:big"), HousingRule.housingOrder(houses, 1, 0));
    }

    @Test void shortageOfZeroBehavesLikeOne() {
        var houses = List.of(house("a", 1), house("b", 2), house("c", 3));
        assertEquals(HousingRule.housingOrder(houses, 1, 0), HousingRule.housingOrder(houses, 0, 0));
        assertEquals(List.of("b", "a", "c"), HousingRule.housingOrder(houses, 0, 0));
    }

    @Test void shortageOfSixPrefersTheSixBedHouse() {
        var houses = List.of(house("pair", 2), house("six", 6), house("four", 4), house("single", 1), house("eight", 8));
        assertEquals(List.of("six", "four", "pair", "single", "eight"), HousingRule.housingOrder(houses, 6, 0));
    }

    @Test void biggerThanNeededHousesComeLastAscending() {
        var houses = List.of(house("eight", 8), house("four", 4), house("three", 3), house("one", 1));
        // нехватка 1 → wanted=2: подходит только «one», остальные по возрастанию кроватей
        assertEquals(List.of("one", "three", "four", "eight"), HousingRule.housingOrder(houses, 1, 0));
        // нехватка 3 → wanted=3: «three» первым, затем «one», затем большие
        assertEquals(List.of("three", "one", "four", "eight"), HousingRule.housingOrder(houses, 3, 0));
    }

    @Test void equalHousesAlternateByBuiltCount() {
        var houses = List.of(house("c", 2), house("a", 2), house("b", 2));
        assertEquals(List.of("a", "b", "c"), HousingRule.housingOrder(houses, 1, 0));
        assertEquals(List.of("b", "c", "a"), HousingRule.housingOrder(houses, 1, 1));
        assertEquals(List.of("c", "a", "b"), HousingRule.housingOrder(houses, 1, 2));
        assertEquals(List.of("a", "b", "c"), HousingRule.housingOrder(houses, 1, 3));
        assertEquals(List.of("b", "c", "a"), HousingRule.housingOrder(houses, 1, 4));
        assertEquals(List.of("c", "a", "b"), HousingRule.housingOrder(houses, 1, -1), "Negative counts wrap around");
    }

    @Test void alternationIsPerBedGroup() {
        var houses = List.of(house("p1", 2), house("p2", 2), house("q1", 4), house("q2", 4));
        assertEquals(List.of("q2", "q1", "p2", "p1"), HousingRule.housingOrder(houses, 6, 1), "Each group rotates on its own, bigger fitting group first");
        assertEquals(List.of("q1", "q2", "p1", "p2"), HousingRule.housingOrder(houses, 6, 0));
    }

    @Test void housesWithoutBedsAreSkippedAndEmptyInputIsEmpty() {
        assertEquals(List.of("home"), HousingRule.housingOrder(List.of(house("warehouse", 0), house("home", 2), house("bad", -1)), 1, 0));
        assertEquals(List.of(), HousingRule.housingOrder(List.of(), 3, 5));
        assertEquals(List.of(), HousingRule.housingOrder(List.of(house("shed", 0)), 3, 5));
    }

    @Test void everyHouseAppearsExactlyOnce() {
        var houses = List.of(house("a", 1), house("b", 2), house("c", 2), house("d", 4), house("e", 6), house("f", 6), house("g", 9));
        for (int shortage = 0; shortage <= 10; shortage++)
            for (int built = 0; built < 5; built++) {
                var order = HousingRule.housingOrder(houses, shortage, built);
                assertEquals(houses.size(), order.size());
                assertEquals(houses.stream().map(HousingRule.House::id).sorted().toList(), order.stream().sorted().toList());
            }
    }
}
