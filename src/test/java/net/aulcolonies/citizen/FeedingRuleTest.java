package net.aulcolonies.citizen;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/** Правило кормления: свободные кровати, пары, хлеб раньше овощей и не больше нужного до порога 12. */
class FeedingRuleTest {
    private static final String BREAD = "minecraft:bread";
    private static final String CARROT = "minecraft:carrot";
    private static final String POTATO = "minecraft:potato";

    @Test
    void feedsAHungryPairWithBreadWhenABedIsFree() {
        var plan = FeedingRule.plan(new FeedingRule.Input(List.of(hungry("a"), hungry("b")), 1, Map.of(BREAD, 10L)));
        assertEquals("", plan.reason());
        assertEquals(1, plan.batches().size());
        var batch = plan.batches().getFirst();
        assertEquals(List.of(gift("a", BREAD, 3), gift("b", BREAD, 3)), batch.gifts());
        assertEquals(Map.of(BREAD, 6L), batch.items());
        for (var gift : batch.gifts()) assertEquals(FeedingRule.THRESHOLD, gift.points());
    }

    @Test
    void withoutFreeBedsNobodyIsFed() {
        var residents = List.of(hungry("a"), hungry("b"), hungry("c"));
        for (int beds : new int[]{0, -2}) {
            var plan = FeedingRule.plan(new FeedingRule.Input(residents, beds, Map.of(BREAD, 64L)));
            assertTrue(plan.batches().isEmpty(), "beds=" + beds);
            assertEquals("нет свободных кроватей", plan.reason());
            assertEquals(0, FeedingRule.breadDemand(residents, beds));
        }
    }

    @Test
    void readyPairsTakeFreeBedsFirst() {
        // Две готовые пары и две кровати: кормить некому — обе кровати займут уже готовые.
        var ready = List.of(ready("r1"), ready("r2"), ready("r3"), ready("r4"), hungry("a"), hungry("b"));
        var full = FeedingRule.plan(new FeedingRule.Input(ready, 2, Map.of(BREAD, 64L)));
        assertTrue(full.batches().isEmpty());
        assertEquals("свободные кровати займут уже готовые пары", full.reason());
        // Третья кровать — ещё одна пара.
        var third = FeedingRule.plan(new FeedingRule.Input(ready, 3, Map.of(BREAD, 64L)));
        assertEquals(1, third.batches().size());
        assertEquals(2, third.batches().getFirst().gifts().size());
    }

    @Test
    void aReadyCitizenWithoutPartnerIsCompletedByOne() {
        var residents = List.of(ready("r"), hungry("b"), hungry("a"));
        var plan = FeedingRule.plan(new FeedingRule.Input(residents, 2, Map.of(BREAD, 9L)));
        // Сначала дополняется готовый «r» одним жителем; для второй пары остался один голодный «b» — пары нет.
        assertEquals(List.of(new FeedingRule.Batch(List.of(gift("a", BREAD, 3)))), plan.batches());
        assertEquals(3L, FeedingRule.breadDemand(residents, 2), "Only the completion needs bread");
    }

    @Test
    void cheaperResidentsFirstAndDeterministicOrder() {
        var residents = new ArrayList<FeedingRule.Resident>();
        residents.add(resident("d", 0, Map.of(), 8));
        residents.add(resident("c", 0, Map.of(CARROT, 4), 7));   // нужно 8 очков
        residents.add(resident("b", 0, Map.of(BREAD, 1), 7));    // нужно 8 очков
        residents.add(resident("a", 0, Map.of(), 8));
        var expected = FeedingRule.plan(new FeedingRule.Input(residents, 2, Map.of(BREAD, 64L)));
        assertEquals(2, expected.batches().size());
        assertEquals(List.of(gift("b", BREAD, 2), gift("c", BREAD, 2)), expected.batches().get(0).gifts());
        assertEquals(List.of(gift("a", BREAD, 3), gift("d", BREAD, 3)), expected.batches().get(1).gifts());
        var random = new Random(42);
        for (int attempt = 0; attempt < 20; attempt++) {
            Collections.shuffle(residents, random);
            assertEquals(expected, FeedingRule.plan(new FeedingRule.Input(residents, 2, Map.of(BREAD, 64L))));
        }
    }

    @Test
    void breadBeforeVegetablesAndNoMoreThanNeeded() {
        // Хлеба хватает — овощи не берутся.
        assertEquals(items(BREAD, 3), FeedingRule.gift(12, Map.of(BREAD, 10L, CARROT, 20L), 8, Set.of()).orElseThrow());
        // Хлеба мало — остаток овощами, ровно до порога.
        assertEquals(items(BREAD, 1, CARROT, 8), FeedingRule.gift(12, Map.of(BREAD, 1L, CARROT, 20L), 8, Set.of()).orElseThrow());
        // Остаток 2 очка: две моркови точнее, чем второй хлеб.
        assertEquals(items(BREAD, 1, CARROT, 2), FeedingRule.gift(6, Map.of(BREAD, 5L, CARROT, 5L), 8, Set.of()).orElseThrow());
        // Без овощей — хлеб с наименьшим перебором (3 хлеба на 9 очков, перебор 3).
        assertEquals(items(BREAD, 3), FeedingRule.gift(9, Map.of(BREAD, 5L), 8, Set.of()).orElseThrow());
        // Один хлеб с перебором 1 лучше, чем морковь и хлеб с перебором 2.
        assertEquals(items(BREAD, 1), FeedingRule.gift(3, Map.of(BREAD, 5L, CARROT, 1L), 8, Set.of()).orElseThrow());
        // Только овощи.
        assertEquals(items(CARROT, 3, POTATO, 2), FeedingRule.gift(5, Map.of(CARROT, 3L, POTATO, 10L), 8, Set.of()).orElseThrow());
        // Еды не хватает — набора нет.
        assertTrue(FeedingRule.gift(12, Map.of(BREAD, 2L, CARROT, 2L), 8, Set.of()).isEmpty());
        assertTrue(FeedingRule.gift(0, Map.of(BREAD, 2L), 8, Set.of()).isEmpty());
    }

    @Test
    void foodLevelAndInventoryReduceTheNeed() {
        // foodLevel 2 и одна морковь: не хватает 9 очков → два хлеба и одна морковь.
        var fed = resident("x", 2, Map.of(CARROT, 1), 6);
        assertEquals(9, fed.deficit());
        assertEquals(items(BREAD, 2, CARROT, 1), FeedingRule.gift(fed, Map.of(BREAD, 5L, CARROT, 5L)).orElseThrow().items());
        // Прерванное рождение оставило foodLevel −4: нужно 16 очков.
        assertEquals(16, resident("y", -4, Map.of(), 8).deficit());
        assertEquals(0, resident("z", 0, Map.of(BREAD, 3), 7).deficit());
        assertEquals(0, resident("w", 15, Map.of(), 8).deficit());
    }

    @Test
    void childrenCooldownAndFullInventoriesAreNotFed() {
        var child = new FeedingRule.Resident("child", false, false, 0, Map.of(), 8);
        var waiting = new FeedingRule.Resident("waiting", true, true, 0, Map.of(), 8);
        var full = resident("full", 0, Map.of(), 0);
        var plan = FeedingRule.plan(new FeedingRule.Input(List.of(child, waiting, full, hungry("a")), 3, Map.of(BREAD, 64L)));
        assertTrue(plan.batches().isEmpty());
        assertEquals("некого кормить", plan.reason());
        // Полный инвентарь со стопкой хлеба принимает хлеб в ту же стопку.
        var stacked = resident("stacked", 0, Map.of(BREAD, 1), 0);
        assertEquals(items(BREAD, 2), FeedingRule.gift(stacked, Map.of(BREAD, 5L, CARROT, 5L)).orElseThrow().items());
        // Одна свободная клетка: смешанный набор не помещается, берётся только хлеб.
        assertEquals(items(BREAD, 2), FeedingRule.gift(6, Map.of(BREAD, 5L, CARROT, 5L), 1, Set.of()).orElseThrow());
    }

    @Test
    void aPairIsFedOnlyWhenFoodCoversBoth() {
        var residents = List.of(hungry("a"), hungry("b"));
        var plan = FeedingRule.plan(new FeedingRule.Input(residents, 1, Map.of(BREAD, 5L)));
        assertTrue(plan.batches().isEmpty(), "Food for one of the pair would wait in an inventory");
        assertEquals("не хватает еды на складе", plan.reason());
        var mixed = FeedingRule.plan(new FeedingRule.Input(residents, 1, Map.of(BREAD, 5L, POTATO, 4L)));
        assertEquals(List.of(gift("a", BREAD, 3), new FeedingRule.Gift("b", items(BREAD, 2, POTATO, 4))), mixed.batches().getFirst().gifts());
        var alone = FeedingRule.plan(new FeedingRule.Input(List.of(hungry("a")), 1, Map.of(BREAD, 64L)));
        assertTrue(alone.batches().isEmpty());
        assertEquals("некого кормить", alone.reason());
    }

    @Test
    void breadDemandCountsPairsAllowedByBeds() {
        var residents = List.of(hungry("a"), hungry("b"), hungry("c"), hungry("d"), resident("e", 0, Map.of(BREAD, 2), 7));
        // Одна кровать — одна пара: у «e» не хватает 4 очков (1 хлеб), у следующего — 12 (3 хлеба).
        assertEquals(4, FeedingRule.breadDemand(residents, 1));
        assertEquals(10, FeedingRule.breadDemand(residents, 2));
        assertEquals(10, FeedingRule.breadDemand(residents, 5), "Five residents make two pairs");
        assertEquals(0, FeedingRule.breadDemand(List.of(ready("r1"), ready("r2")), 1), "A ready pair needs no food");
    }

    @Test
    void bedLeftCountsReadyPairsOutsideTheTrip() {
        var trip = Set.of("a", "b");
        // Пара «a», «b» ещё голодна, готовых вне поездки нет: одна свободная кровать — их.
        assertTrue(FeedingRule.bedLeft(List.of(hungry("a"), hungry("b")), 1, trip));
        // Первому из пары еда уже отдана: он в поездке и кровать не занимает.
        assertTrue(FeedingRule.bedLeft(List.of(ready("a"), hungry("b")), 1, trip));
        // Пока курьер шёл, готовой стала пара «r1», «r2» вне поездки: единственная кровать — её.
        assertFalse(FeedingRule.bedLeft(List.of(ready("r1"), ready("r2"), ready("a"), hungry("b")), 1, trip));
        assertTrue(FeedingRule.bedLeft(List.of(ready("r1"), ready("r2"), ready("a"), hungry("b")), 2, trip));
        // Один готовой без пары кровать не занимает; дети и ждущие после рождения не считаются.
        var child = new FeedingRule.Resident("child", false, false, 12, Map.of(), 8);
        var waiting = new FeedingRule.Resident("waiting", true, true, 12, Map.of(), 8);
        assertTrue(FeedingRule.bedLeft(List.of(ready("r1"), child, waiting, hungry("a")), 1, Set.of("a")));
        for (int beds : new int[]{0, -3}) assertFalse(FeedingRule.bedLeft(List.of(hungry("a"), hungry("b")), beds, trip));
    }

    @Test
    void partialGiveNeverExceedsTheNeedByAWholeLoaf() {
        assertEquals(items(BREAD, 3), FeedingRule.partial(16, Map.of(BREAD, 3L)));
        assertEquals(items(BREAD, 1, CARROT, 2), FeedingRule.partial(6, Map.of(BREAD, 4L, CARROT, 2L)));
        assertEquals(items(BREAD, 2), FeedingRule.partial(7, Map.of(BREAD, 4L)));
        assertTrue(FeedingRule.partial(0, Map.of(BREAD, 4L)).isEmpty());
    }

    @Test
    void invalidInputIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> resident("a", 0, Map.of("minecraft:cooked_beef", 1), 8));
        assertThrows(IllegalArgumentException.class, () -> resident("a", 0, Map.of(BREAD, -1), 8));
        assertThrows(IllegalArgumentException.class, () -> resident("a", 0, Map.of(), -1));
        assertThrows(IllegalArgumentException.class, () -> resident(" ", 0, Map.of(), 1));
        assertThrows(IllegalArgumentException.class, () -> new FeedingRule.Input(List.of(hungry("a"), hungry("a")), 1, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new FeedingRule.Input(List.of(), 1, Map.of(BREAD, -1L)));
        // Посторонняя еда склада правилу не видна.
        assertEquals(Map.of(BREAD, 2L), new FeedingRule.Input(List.of(), 1, Map.of(BREAD, 2L, "minecraft:apple", 9L)).available());
        assertEquals(List.of(BREAD, "minecraft:beetroot", CARROT, POTATO), List.copyOf(FeedingRule.FOOD_POINTS.keySet()));
    }

    private static FeedingRule.Resident hungry(String id) { return resident(id, 0, Map.of(), 8); }

    private static FeedingRule.Resident ready(String id) { return resident(id, 0, Map.of(BREAD, 3), 7); }

    private static FeedingRule.Resident resident(String id, int foodLevel, Map<String, Integer> food, int freeSlots) {
        return new FeedingRule.Resident(id, true, false, foodLevel, food, freeSlots);
    }

    private static FeedingRule.Gift gift(String resident, String item, int count) {
        return new FeedingRule.Gift(resident, items(item, count));
    }

    private static TreeMap<String, Integer> items(Object... pairs) {
        var result = new TreeMap<String, Integer>();
        for (int index = 0; index < pairs.length; index += 2) result.put((String) pairs[index], (Integer) pairs[index + 1]);
        return result;
    }
}
