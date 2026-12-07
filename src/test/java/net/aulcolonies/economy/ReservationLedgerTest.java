package net.aulcolonies.economy;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ReservationLedgerTest {
    private static final String BREAD = "minecraft:bread";

    @Test void reserveNeverExceedsAvailableStock() {
        var ledger = new ReservationLedger();
        var stock = Map.of(BREAD, 10L);
        assertEquals(6, ledger.reserve("task:a", 1, BREAD, 6, stock));
        assertEquals(4, ledger.reserve("task:b", 1, BREAD, 9, stock));
        assertEquals(0, ledger.reserve("task:c", 1, BREAD, 1, stock));
        assertEquals(0, ledger.reserve("task:c", 1, "minecraft:apple", 1, stock), "Missing item has nothing to reserve");
        assertEquals(10, ledger.reserved(BREAD));
        assertEquals(0, ledger.free(BREAD, stock));
        assertEquals(2, ledger.reservations().size());
    }

    @Test void sameOwnerAndItemMergeIntoOneReservation() {
        var ledger = new ReservationLedger();
        var stock = Map.of(BREAD, 10L);
        ledger.reserve("task:a", 1, BREAD, 3, stock);
        ledger.reserve("task:a", 5, BREAD, 2, stock);
        assertEquals(1, ledger.reservations().size());
        var only = ledger.reservations().getFirst();
        assertEquals(5, only.count());
        assertEquals(5, only.priority(), "Latest priority wins");
    }

    @Test void releaseReturnsItemsToFreeStock() {
        var ledger = new ReservationLedger();
        var stock = Map.of(BREAD, 8L, "minecraft:carrot", 4L);
        ledger.reserve("task:a", 1, BREAD, 5, stock);
        ledger.reserve("task:a", 1, "minecraft:carrot", 4, stock);
        ledger.reserve("task:b", 1, BREAD, 3, stock);
        long id = ledger.find("task:b", BREAD).orElseThrow().id();
        assertTrue(ledger.release(id));
        assertFalse(ledger.release(id), "Second release is a no-op");
        assertEquals(3, ledger.free(BREAD, stock));
        assertEquals(9, ledger.releaseOwner("task:a"));
        assertEquals(0, ledger.releaseOwner("task:a"));
        assertTrue(ledger.reservations().isEmpty());
        assertEquals(8, ledger.free(BREAD, stock));
    }

    @Test void reconcileTrimsLowestPriorityAndNewestFirstWithoutGoingNegative() {
        var ledger = new ReservationLedger();
        var stock = Map.of(BREAD, 10L);
        ledger.reserve("task:high", 9, BREAD, 4, stock);
        ledger.reserve("task:low-old", 1, BREAD, 3, stock);
        ledger.reserve("task:low-new", 1, BREAD, 3, stock);
        // Игрок забрал 6 хлеба: осталось 4.
        var trims = ledger.reconcile(Map.of(BREAD, 4L));
        assertEquals(2, trims.size());
        assertEquals("task:low-new", trims.get(0).before().owner());
        assertEquals(0, trims.get(0).after());
        assertEquals("task:low-old", trims.get(1).before().owner());
        assertEquals(0, trims.get(1).after());
        assertEquals(4, ledger.reservedBy("task:high"));
        assertEquals(4, ledger.reserved(BREAD));
        assertEquals(0, ledger.free(BREAD, Map.of(BREAD, 4L)));
    }

    @Test void reconcilePartiallyTrimsAndRemovesItemsThatVanished() {
        var ledger = new ReservationLedger();
        var stock = Map.of(BREAD, 10L, "minecraft:oak_log", 5L);
        ledger.reserve("task:a", 1, BREAD, 10, stock);
        ledger.reserve("task:a", 1, "minecraft:oak_log", 5, stock);
        var trims = ledger.reconcile(Map.of(BREAD, 7L));
        assertEquals(2, trims.size());
        assertEquals(7, trims.getFirst().after(), "Partial trim keeps the remainder");
        assertEquals(7, ledger.reserved(BREAD));
        assertEquals(0, ledger.reserved("minecraft:oak_log"), "Container destroyed: reservation removed, not negative");
        assertEquals(Map.of(BREAD, 7L), ledger.totals());
        assertTrue(ledger.reconcile(Map.of(BREAD, 7L)).isEmpty(), "Consistent ledger needs no trims");
    }

    @Test void discrepancyNeverProducesNegativeFreeStock() {
        var ledger = new ReservationLedger();
        ledger.reserve("task:a", 1, BREAD, 5, Map.of(BREAD, 5L));
        var shrunk = Map.of(BREAD, 2L);
        assertEquals(0, ledger.free(BREAD, shrunk));
        assertEquals(0, ledger.reserve("task:b", 1, BREAD, 1, shrunk));
        assertEquals(0, ledger.free(BREAD, Map.of(BREAD, -3L)), "Corrupt negative stock is treated as zero");
    }

    @Test void reduceIsBoundedAndRejectsInvalidInput() {
        var ledger = new ReservationLedger();
        ledger.reserve("task:a", 1, BREAD, 5, Map.of(BREAD, 5L));
        long id = ledger.reservations().getFirst().id();
        assertEquals(2, ledger.reduce(id, 2));
        assertEquals(3, ledger.reduce(id, 100));
        assertEquals(0, ledger.reduce(id, 1));
        assertThrows(IllegalArgumentException.class, () -> ledger.reduce(id, -1));
        assertThrows(IllegalArgumentException.class, () -> ledger.reserve("task:a", 1, BREAD, 0, Map.of()));
        assertThrows(UnsupportedOperationException.class, () -> ledger.reservations().clear());
    }
}
