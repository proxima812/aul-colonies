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
        @Override public boolean inTag(String tagId, String itemId) { return tagId.equals("minecraft:logs") && itemId.endsWith("_log"); }
    };
    private static final String LOG = "minecraft:oak_log";

    @Test void policyScalesWithPopulationAndOrdersByPriority() {
        var needs = NeedPolicy.needs(3, CATALOG, List.of(new MaterialRequest("house/planks", "minecraft:oak_planks", 20, 100)));
        assertEquals(List.of("food", "wood", "construction/house/planks"), needs.stream().map(Need::id).toList());
        assertEquals(3 * NeedPolicy.FOOD_PER_CITIZEN, needs.get(0).count());
        assertEquals(NeedPolicy.WOOD_BASE + 3 * NeedPolicy.WOOD_PER_CITIZEN, needs.get(1).count());
        assertTrue(needs.get(0).filter().test("minecraft:bread"));
        assertFalse(needs.get(0).filter().test(LOG));
        assertTrue(needs.get(1).filter().test(LOG));
        var empty = NeedPolicy.needs(0, CATALOG, List.of());
        assertEquals(List.of("wood"), empty.stream().map(Need::id).toList(), "No residents, no food need");
        assertThrows(IllegalArgumentException.class, () -> NeedPolicy.needs(-1, CATALOG, List.of()));
        assertThrows(IllegalArgumentException.class, () -> NeedPolicy.needs(1, CATALOG, List.of(
                new MaterialRequest("a", "minecraft:stone", 1, 1), new MaterialRequest("a", "minecraft:dirt", 1, 1))));
        assertThrows(IllegalArgumentException.class, () -> new MaterialRequest("a", "minecraft:stone", 0, 1));
    }

    @Test void prioritiesComeFromTheVillageTable() {
        var table = PriorityTable.DEFAULTS.with(NeedKind.CONSTRUCTION, 500).with(NeedKind.FOOD, 50);
        var needs = NeedPolicy.needs(1, CATALOG, List.of(new MaterialRequest("x", "minecraft:stone", 3, 7)), table);
        assertEquals(List.of("construction/x=500", "wood=200", "food=50"),
                needs.stream().map(need -> need.id() + "=" + need.priority()).toList(), "The request's own priority is ignored");
        var norms = NeedPolicy.norms(2, table);
        assertEquals(List.of(Request.stockNorm(NeedPolicy.FOOD_OWNER, NeedKind.FOOD, NeedPolicy.FOOD_ITEMS, 8, 50),
                Request.stockNorm(NeedPolicy.WOOD_OWNER, NeedKind.WOOD, NeedPolicy.WOOD_ITEMS, 24, 200)), norms);
        assertEquals(List.of("need:wood/#minecraft:logs"), NeedPolicy.norms(0, table).stream().map(Request::id).toList());
        var request = NeedPolicy.request(new MaterialRequest("build/a/minecraft:stone", "minecraft:stone", 3, 7), "task:build:a", table);
        assertEquals(Request.consume("task:build:a", NeedKind.CONSTRUCTION, ItemSpec.item("minecraft:stone"), 3, 500), request);
    }

    @Test void reportsStockWithoutReserving() {
        var ledger = new ReservationLedger();
        var stock = Map.of("minecraft:bread", 5L, "minecraft:carrot", 4L, LOG, 7L, "minecraft:dirt", 64L);
        var result = NeedPlanner.plan(NeedPolicy.needs(3, CATALOG, List.of()), stock, ledger);
        var food = result.needs().get(0);
        assertEquals(9, food.inStock(), "12 food wanted, 9 exist");
        assertEquals(3, food.missing());
        var wood = result.needs().get(1);
        assertEquals(7, wood.inStock());
        assertEquals(21, wood.missing());
        assertTrue(ledger.reservations().isEmpty(), "Needs never reserve");
        assertTrue(result.trims().isEmpty());
    }

    @Test void woodNormDoesNotBlockTheBuilder() {
        var ledger = new ReservationLedger();
        var stock = Map.of(LOG, 20L);
        var needs = NeedPolicy.needs(2, CATALOG, List.of());
        NeedPlanner.plan(needs, stock, ledger);
        // Раньше need:wood (приоритет 200) удерживал брёвна, и стройка (100) их не получала.
        assertEquals(16, ledger.reserve("task:build:1", NeedPolicy.CONSTRUCTION_PRIORITY, LOG, 16, stock));
        assertEquals(0, TaskReservations.reservedByOthers(ledger, "task:build:1", "need:construction/build/1/" + LOG, LOG));
        assertEquals(16, TaskReservations.withdrawable(16, 20, 20, 0));
        var after = NeedPlanner.plan(needs, stock, ledger);
        assertEquals(4, after.needs().get(1).inStock(), "The norm counts only stock left free by tasks");
        assertEquals(20, after.needs().get(1).missing());
        assertEquals(16, ledger.reservedBy("task:build:1"), "Planning never touches task reservations that fit the stock");
    }

    @Test void constructionIsCoveredBeforeNorms() {
        var ledger = new ReservationLedger();
        var build = new MaterialRequest("house/logs", LOG, 15, NeedPolicy.CONSTRUCTION_PRIORITY);
        var result = NeedPlanner.plan(NeedPolicy.needs(0, CATALOG, List.of(build)), Map.of(LOG, 20L), ledger);
        assertEquals("wood", result.needs().get(0).need().id(), "Report order is by priority");
        assertEquals(5, result.needs().get(0).inStock(), "The norm sees what construction leaves");
        assertEquals(11, result.needs().get(0).missing());
        assertEquals(15, result.needs().get(1).inStock());
        assertEquals(0, result.needs().get(1).missing());
    }

    @Test void equalPriorityIsBrokenById() {
        var ledger = new ReservationLedger();
        var a = new MaterialRequest("a", "minecraft:stone", 10, 100);
        var b = new MaterialRequest("b", "minecraft:stone", 10, 100);
        var result = NeedPlanner.plan(List.of(b.toNeed(), a.toNeed()), Map.of("minecraft:stone", 10L), ledger);
        assertEquals("construction/a", result.needs().get(0).need().id(), "Ties are broken by ID");
        assertEquals(10, result.needs().get(0).inStock());
        assertEquals(0, result.needs().get(1).inStock());
    }

    @Test void completeStockTrimsTaskReservationsAndIncompleteNever() {
        var ledger = new ReservationLedger();
        ledger.reserve("task:build:1", 100, LOG, 15, Map.of(LOG, 20L));
        var needs = NeedPolicy.needs(1, CATALOG, List.of());
        // Склад с брёвнами выгружен: известна только часть остатков.
        var partial = NeedPlanner.plan(needs, Map.of("minecraft:bread", 10L), ledger, false);
        assertTrue(partial.trims().isEmpty(), "Unknown stock must not trim");
        assertEquals(15, ledger.reservedBy("task:build:1"));
        // Склады загружены, игрок забрал часть брёвен: резерв задачи урезается до остатка.
        var full = NeedPlanner.plan(needs, Map.of(LOG, 8L), ledger, true);
        assertEquals(1, full.trims().size());
        assertEquals("task:build:1", full.trims().getFirst().before().owner());
        assertEquals(8, full.trims().getFirst().after());
        assertEquals(8, ledger.reservedBy("task:build:1"));
        assertEquals(0, full.needs().get(1).inStock(), "All remaining logs belong to the task");
    }

    @Test void leftoverNeedReservationsAreReleased() {
        var ledger = new ReservationLedger();
        var stock = Map.of("minecraft:bread", 40L, LOG, 40L);
        ledger.reserve(NeedPolicy.WOOD_OWNER, 200, LOG, 24, stock);
        ledger.reserve("need:construction/x", 100, LOG, 4, stock);
        ledger.reserve("task:keep", 1, "minecraft:bread", 2, stock);
        var result = NeedPlanner.plan(NeedPolicy.needs(2, CATALOG, List.of()), stock, ledger);
        assertEquals(List.of("task:keep"), ledger.reservations().stream().map(Reservation::owner).toList(), "Only task reservations stay");
        assertEquals(24, result.needs().get(1).inStock(), "Released logs are free again");
    }

    @Test void repeatedPlanningIsIdempotent() {
        var ledger = new ReservationLedger();
        var stock = Map.of("minecraft:bread", 50L, LOG, 50L);
        ledger.reserve("task:x", 100, LOG, 30, stock);
        var needs = NeedPolicy.needs(2, CATALOG, List.of());
        var first = NeedPlanner.plan(needs, stock, ledger);
        var reservations = ledger.reservations();
        assertEquals(summary(first), summary(NeedPlanner.plan(needs, stock, ledger)));
        assertEquals(reservations, ledger.reservations());
    }

    @Test void resultDoesNotDependOnInputOrder() {
        var requests = new ArrayList<MaterialRequest>();
        for (int i = 0; i < 12; i++) {
            requests.add(new MaterialRequest("r" + i, i % 2 == 0 ? LOG : "minecraft:stone", 3 + i, i % 3 * 50));
        }
        var stock = Map.of(LOG, 30L, "minecraft:stone", 25L, "minecraft:bread", 5L);
        var expected = NeedPlanner.plan(NeedPolicy.needs(4, CATALOG, requests), stock, new ReservationLedger());
        var random = new Random(42);
        for (int round = 0; round < 50; round++) {
            var shuffled = new ArrayList<>(NeedPolicy.needs(4, CATALOG, requests));
            Collections.shuffle(shuffled, random);
            assertEquals(summary(expected), summary(NeedPlanner.plan(shuffled, new HashMap<>(stock), new ReservationLedger())));
        }
    }

    @Test void invariantsHoldUnderRandomChanges() {
        var random = new Random(7);
        var ledger = new ReservationLedger();
        var items = List.of("minecraft:bread", "minecraft:carrot", LOG, "minecraft:birch_log", "minecraft:stone");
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
            long covered = 0;
            for (var status : result.needs()) {
                assertEquals(status.need().count(), status.inStock() + status.missing());
                assertTrue(status.inStock() >= 0 && status.inStock() <= status.need().count());
                covered += status.inStock();
            }
            long free = 0;
            for (var item : items) free += ledger.free(item, stock);
            assertTrue(covered <= free, "Needs never count the same free item twice");
            assertTrue(ledger.reservations().stream().noneMatch(entry -> entry.owner().startsWith(NeedPlanner.OWNER_PREFIX)));
        }
    }

    @Test void duplicateNeedIdsAreRejected() {
        var need = new Need("x", NeedKind.WOOD, ItemFilter.exact(LOG), 1, 1);
        assertThrows(IllegalArgumentException.class, () -> NeedPlanner.plan(List.of(need, need), Map.of(), new ReservationLedger()));
        assertThrows(IllegalArgumentException.class, () -> new Need(" ", NeedKind.WOOD, need.filter(), 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Need("y", NeedKind.WOOD, need.filter(), -1, 1));
    }

    private static List<String> summary(NeedPlanner.Result result) {
        return result.needs().stream().map(status -> status.need().id() + "=" + status.inStock() + "/" + status.missing()).toList();
    }
}
