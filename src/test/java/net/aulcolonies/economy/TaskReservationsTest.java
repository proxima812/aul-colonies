package net.aulcolonies.economy;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class TaskReservationsTest {
    private static final String PLANKS = "minecraft:oak_planks";
    private static final String COBBLE = "minecraft:cobblestone";
    private static final String OWNER = "task:build:a";
    private static final Function<String, String> PLACEHOLDER = item -> "need:construction/a/" + item;

    @Test void syncReservesUpToFreeStockAndReportsMissing() {
        var ledger = new ReservationLedger();
        var stock = Map.of(PLANKS, 10L, COBBLE, 30L);
        ledger.reserve("task:other", 1, COBBLE, 15, stock);
        var missing = TaskReservations.sync(ledger, OWNER, 100, Map.of(PLANKS, 12L, COBBLE, 20L), stock, PLACEHOLDER);
        assertEquals(Map.of(PLANKS, 2L, COBBLE, 5L), missing);
        assertEquals(10, ledger.find(OWNER, PLANKS).orElseThrow().count());
        assertEquals(15, ledger.find(OWNER, COBBLE).orElseThrow().count());
        assertEquals(15, ledger.find("task:other", COBBLE).orElseThrow().count(), "Foreign reservation is untouched");
    }

    @Test void syncShrinksAndDropsReservationsNoLongerWanted() {
        var ledger = new ReservationLedger();
        var stock = Map.of(PLANKS, 10L, COBBLE, 30L);
        TaskReservations.sync(ledger, OWNER, 100, Map.of(PLANKS, 8L, COBBLE, 4L), stock, PLACEHOLDER);
        var missing = TaskReservations.sync(ledger, OWNER, 100, Map.of(PLANKS, 3L), stock, PLACEHOLDER);
        assertTrue(missing.isEmpty());
        assertEquals(3, ledger.find(OWNER, PLANKS).orElseThrow().count());
        assertTrue(ledger.find(OWNER, COBBLE).isEmpty());
        assertTrue(TaskReservations.sync(ledger, OWNER, 100, Map.of(), stock, PLACEHOLDER).isEmpty());
        assertEquals(0, ledger.reservedBy(OWNER));
    }

    @Test void syncIsIdempotent() {
        var ledger = new ReservationLedger();
        var stock = Map.of(PLANKS, 10L);
        var want = Map.of(PLANKS, 6L);
        TaskReservations.sync(ledger, OWNER, 100, want, stock, PLACEHOLDER);
        var before = ledger.reservations();
        TaskReservations.sync(ledger, OWNER, 100, want, stock, PLACEHOLDER);
        assertEquals(before, ledger.reservations());
    }

    @Test void placeholderNeedReservationMovesToTheTask() {
        var ledger = new ReservationLedger();
        var stock = Map.of(PLANKS, 5L);
        ledger.reserve(PLACEHOLDER.apply(PLANKS), 100, PLANKS, 5, stock);
        var missing = TaskReservations.sync(ledger, OWNER, 100, Map.of(PLANKS, 5L), stock, PLACEHOLDER);
        assertTrue(missing.isEmpty());
        assertEquals(5, ledger.reservedBy(OWNER));
        assertEquals(5, ledger.reserved(PLANKS), "Placeholder must be released, not doubled");
    }

    @Test void withdrawalNeverTouchesForeignReservations() {
        var ledger = new ReservationLedger();
        var stock = Map.of(COBBLE, 30L);
        ledger.reserve("task:other", 1, COBBLE, 10, stock);
        ledger.reserve(OWNER, 100, COBBLE, 20, stock);
        long others = TaskReservations.reservedByOthers(ledger, OWNER, PLACEHOLDER.apply(COBBLE), COBBLE);
        assertEquals(10, others);
        assertEquals(20, TaskReservations.withdrawable(64, 30, 30, others));
        assertEquals(12, TaskReservations.withdrawable(64, 12, 30, others), "Limited by the container");
        assertEquals(5, TaskReservations.withdrawable(5, 30, 30, others), "Limited by the want");
        assertEquals(0, TaskReservations.withdrawable(64, 30, 8, others), "Stock below foreign reservations gives nothing");
        assertEquals(20, TaskReservations.consume(ledger, OWNER, COBBLE, 25));
        assertTrue(ledger.find(OWNER, COBBLE).isEmpty());
        assertEquals(0, TaskReservations.consume(ledger, OWNER, COBBLE, 3));
    }
}
