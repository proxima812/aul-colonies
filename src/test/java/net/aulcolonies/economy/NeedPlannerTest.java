package net.aulcolonies.economy;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class NeedPlannerTest {
    private static final ItemCatalog CATALOG = new ItemCatalog() {
        @Override public boolean isFood(String itemId) { return itemId.equals("minecraft:bread") || itemId.equals("minecraft:carrot"); }
        @Override public boolean isWood(String itemId) { return itemId.endsWith("_log"); }
    };

    @Test void policyScalesWithPopulationAndOrdersByPriority() {
        var needs = NeedPolicy.needs(3, CATALOG, List.of(new MaterialRequest("house/planks", "minecraft:oak_planks", 20, 100)));
        assertEquals(List.of("food", "wood", "construction/house/planks"), needs.stream().map(Need::id).toList());
        assertEquals(3 * NeedPolicy.FOOD_PER_CITIZEN, needs.get(0).count());
        assertEquals(NeedPolicy.WOOD_BASE + 3 * NeedPolicy.WOOD_PER_CITIZEN, needs.get(1).count());
        assertTrue(needs.get(0).filter().test("minecraft:bread"));
        assertFalse(needs.get(0).filter().test("minecraft:oak_log"));
        var empty = NeedPolicy.needs(0, CATALOG, List.of());
        assertEquals(List.of("wood"), empty.stream().map(Need::id).toList(), "No residents, no food need");
        assertThrows(IllegalArgumentException.class, () -> NeedPolicy.needs(-1, CATALOG, List.of()));
        assertThrows(IllegalArgumentException.class, () -> NeedPolicy.needs(1, CATALOG, List.of(
                new MaterialRequest("a", "minecraft:stone", 1, 1), new MaterialRequest("a", "minecraft:dirt", 1, 1))));
        assertThrows(IllegalArgumentException.class, () -> new MaterialRequest("a", "minecraft:stone", 0, 1));
    }

    @Test void allocatesFreeStockAndReportsMissing() {
        var ledger = new ReservationLedger();
        var stock = Map.of("minecraft:bread", 5L, "minecraft:carrot", 4L, "minecraft:oak_log", 7L, "minecraft:dirt", 64L);
        var result = NeedPlanner.plan(NeedPolicy.needs(3, CATALOG, List.of()), stock, ledger);
        var food = result.needs().get(0);
        assertEquals(9, food.reserved(), "12 food wanted, 9 exist");
        assertEquals(3, food.missing());
        var wood = result.needs().get(1);
        assertEquals(7, wood.reserved());
        assertEquals(21, wood.missing());
        assertEquals(0, ledger.reserved("minecraft:dirt"));
        assertTrue(result.trims().isEmpty());
    }

    @Test void incompleteStockNeverTrimsOrPreempts() {
        var ledger = new ReservationLedger();
        var full = Map.of("minecraft:bread", 10L, "minecraft:oak_log", 20L);
        ledger.reserve("task:build:1", 400, "minecraft:oak_log", 15, full);
        NeedPlanner.plan(NeedPolicy.needs(1, CATALOG, List.of()), full, ledger);
        assertEquals(4, ledger.reservedBy("need:food"));
        var before = ledger.reservations();
        // Склад с брёвнами выгружен: известна только часть остатков.
        var partial = Map.of("minecraft:bread", 10L);
        var construction = NeedPolicy.needs(1, CATALOG, List.of(new MaterialRequest("x", "minecraft:bread", 9, 500)));
        var result = NeedPlanner.plan(construction, partial, ledger, false);
        assertTrue(result.trims().isEmpty(), "Unknown stock must not trim");
        assertEquals(15, ledger.reservedBy("task:build:1"), "Task reservation survives incomplete stock");
        assertEquals(4, ledger.reservedBy("need:food"), "No preemption without complete stock");
        assertEquals(6, ledger.reservedBy("need:construction/x"), "Only free known stock is taken");
        assertTrue(ledger.reservations().containsAll(before));
        // Склады снова загружены: обычная сверка и вытеснение.
        NeedPlanner.plan(construction, full, ledger, true);
        assertEquals(9, ledger.reservedBy("need:construction/x"));
        assertEquals(1, ledger.reservedBy("need:food"));
        assertEquals(15, ledger.reservedBy("task:build:1"));
    }

    @Test void repeatedPlanningIsIdempotent() {
        var ledger = new ReservationLedger();
        var stock = Map.of("minecraft:bread", 50L, "minecraft:oak_log", 50L);
        var needs = NeedPolicy.needs(2, CATALOG, List.of());
        NeedPlanner.plan(needs, stock, ledger);
        var first = ledger.reservations();
        NeedPlanner.plan(needs, stock, ledger);
        assertEquals(first, ledger.reservations());
        assertEquals(8, ledger.reserved("minecraft:bread"));
        assertEquals(24, ledger.reserved("minecraft:oak_log"));
    }

    @Test void higherPriorityPreemptsLowerPriorityNeedButNotTasks() {
        var ledger = new ReservationLedger();
        var stock = Map.of("minecraft:oak_log", 20L);
        var build = new MaterialRequest("house/logs", "minecraft:oak_log", 15, NeedPolicy.CONSTRUCTION_PRIORITY);
        // Сначала только стройка: она берёт 15 из 20.
        NeedPlanner.plan(List.of(build.toNeed()), stock, ledger);
        assertEquals(15, ledger.reservedBy("need:construction/house/logs"));
        // Задача уже везёт 3 бревна — их планировщик не трогает.
        assertEquals(3, ledger.reserve("task:carry", 500, "minecraft:oak_log", 3, stock));
        var result = NeedPlanner.plan(NeedPolicy.needs(0, CATALOG, List.of(build)), stock, ledger);
        assertEquals(16, result.needs().get(0).need().count());
        assertEquals(16, result.needs().get(0).reserved(), "Wood takes 2 free + 14 from construction");
        assertEquals(0, result.needs().get(0).missing());
        assertEquals(1, result.needs().get(1).reserved());
        assertEquals(14, result.needs().get(1).missing(), "Construction cannot take back from higher priority");
        assertEquals(1, ledger.reservedBy("need:construction/house/logs"));
        assertEquals(3, ledger.reservedBy("task:carry"));
        assertEquals(20, ledger.reserved("minecraft:oak_log"));
    }

    @Test void equalPriorityDoesNotPreempt() {
        var ledger = new ReservationLedger();
        var stock = Map.of("minecraft:stone", 10L);
        var a = new MaterialRequest("a", "minecraft:stone", 10, 100);
        var b = new MaterialRequest("b", "minecraft:stone", 10, 100);
        var result = NeedPlanner.plan(List.of(b.toNeed(), a.toNeed()), stock, ledger);
        assertEquals("construction/a", result.needs().get(0).need().id(), "Ties are broken by ID");
        assertEquals(10, result.needs().get(0).reserved());
        assertEquals(0, result.needs().get(1).reserved());
    }

    @Test void stockLossTrimsLowerPriorityFirstAndThenRefills() {
        var ledger = new ReservationLedger();
        var build = new MaterialRequest("house/logs", "minecraft:oak_log", 10, NeedPolicy.CONSTRUCTION_PRIORITY);
        var needs = NeedPolicy.needs(0, CATALOG, List.of(build));
        NeedPlanner.plan(needs, Map.of("minecraft:oak_log", 26L), ledger);
        assertEquals(16, ledger.reservedBy("need:wood"));
        assertEquals(10, ledger.reservedBy("need:construction/house/logs"));
        // Игрок забрал 8 брёвен.
        var result = NeedPlanner.plan(needs, Map.of("minecraft:oak_log", 18L), ledger);
        assertEquals(1, result.trims().size());
        assertEquals("need:construction/house/logs", result.trims().getFirst().before().owner());
        assertEquals(2, result.trims().getFirst().after());
        assertEquals(16, ledger.reservedBy("need:wood"));
        assertEquals(2, ledger.reservedBy("need:construction/house/logs"));
        assertEquals(8, result.needs().get(1).missing());
        // Склад пополнили — резерв восстанавливается.
        NeedPlanner.plan(needs, Map.of("minecraft:oak_log", 40L), ledger);
        assertEquals(10, ledger.reservedBy("need:construction/house/logs"));
    }

    @Test void vanishedOrSmallerNeedsReleaseTheirReservations() {
        var ledger = new ReservationLedger();
        var stock = Map.of("minecraft:bread", 40L, "minecraft:oak_log", 40L);
        NeedPlanner.plan(NeedPolicy.needs(5, CATALOG, List.of(new MaterialRequest("x", "minecraft:oak_log", 4, 1))), stock, ledger);
        assertEquals(20, ledger.reservedBy("need:food"));
        assertEquals(4, ledger.reservedBy("need:construction/x"));
        ledger.reserve("task:keep", 1, "minecraft:bread", 2, stock);
        NeedPlanner.plan(NeedPolicy.needs(2, CATALOG, List.of()), stock, ledger);
        assertEquals(8, ledger.reservedBy("need:food"), "Fewer residents shrink the food reservation");
        assertEquals(0, ledger.reservedBy("need:construction/x"), "Finished request releases materials");
        assertEquals(2, ledger.reservedBy("task:keep"), "Foreign owners are untouched");
        NeedPlanner.plan(NeedPolicy.needs(0, CATALOG, List.of()), stock, ledger);
        assertEquals(0, ledger.reservedBy("need:food"));
    }

    @Test void resultDoesNotDependOnInputOrder() {
        var requests = new ArrayList<MaterialRequest>();
        for (int i = 0; i < 12; i++) {
            requests.add(new MaterialRequest("r" + i, i % 2 == 0 ? "minecraft:oak_log" : "minecraft:stone", 3 + i, i % 3 * 50));
        }
        var stock = Map.of("minecraft:oak_log", 30L, "minecraft:stone", 25L, "minecraft:bread", 5L);
        var reference = new ReservationLedger();
        var expected = NeedPlanner.plan(NeedPolicy.needs(4, CATALOG, requests), stock, reference);
        var random = new Random(42);
        for (int round = 0; round < 50; round++) {
            var shuffled = new ArrayList<>(NeedPolicy.needs(4, CATALOG, requests));
            Collections.shuffle(shuffled, random);
            var ledger = new ReservationLedger();
            var result = NeedPlanner.plan(shuffled, new HashMap<>(stock), ledger);
            assertEquals(summary(expected), summary(result));
            assertEquals(reference.totals(), ledger.totals());
        }
    }

    @Test void invariantReservedNeverExceedsStockUnderRandomChanges() {
        var random = new Random(7);
        var ledger = new ReservationLedger();
        var items = List.of("minecraft:bread", "minecraft:carrot", "minecraft:oak_log", "minecraft:birch_log", "minecraft:stone");
        for (int step = 0; step < 300; step++) {
            var stock = new HashMap<String, Long>();
            for (var item : items) if (random.nextInt(4) > 0) stock.put(item, (long) random.nextInt(40));
            if (random.nextInt(3) == 0) {
                var item = items.get(random.nextInt(items.size()));
                ledger.reserve("task:" + random.nextInt(3), random.nextInt(400), item, 1 + random.nextInt(10), stock);
            }
            var requests = new ArrayList<MaterialRequest>();
            int count = random.nextInt(4);
            for (int i = 0; i < count; i++) {
                requests.add(new MaterialRequest("m" + i, items.get(random.nextInt(items.size())), 1 + random.nextInt(30), random.nextInt(250)));
            }
            var result = NeedPlanner.plan(NeedPolicy.needs(random.nextInt(6), CATALOG, requests), stock, ledger);
            for (var item : items) {
                assertTrue(ledger.reserved(item) <= stock.getOrDefault(item, 0L), "Step " + step + " item " + item);
            }
            for (var status : result.needs()) {
                assertEquals(status.need().count(), status.reserved() + status.missing());
                assertTrue(status.reserved() <= status.need().count());
            }
            for (var reservation : ledger.reservations()) assertTrue(reservation.count() > 0);
        }
    }

    @Test void duplicateNeedIdsAreRejected() {
        var need = new Need("x", NeedKind.WOOD, ItemFilter.exact("minecraft:oak_log"), 1, 1);
        assertThrows(IllegalArgumentException.class, () -> NeedPlanner.plan(List.of(need, need), Map.of(), new ReservationLedger()));
        assertThrows(IllegalArgumentException.class, () -> new Need(" ", NeedKind.WOOD, need.filter(), 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Need("y", NeedKind.WOOD, need.filter(), -1, 1));
    }

    private static List<String> summary(NeedPlanner.Result result) {
        return result.needs().stream().map(status -> status.need().id() + "=" + status.reserved() + "/" + status.missing()).toList();
    }
}
