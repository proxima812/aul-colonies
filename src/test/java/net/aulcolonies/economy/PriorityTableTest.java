package net.aulcolonies.economy;

import net.aulcolonies.village.VillageId;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PriorityTableTest {
    private static final VillageId VILLAGE = new VillageId(UUID.fromString("00000000-0000-0000-0000-000000000001"));

    @Test void defaultsCoverEveryKindAndMatchNeedPolicy() {
        for (var kind : NeedKind.values()) assertTrue(PriorityTable.DEFAULTS.values().containsKey(kind));
        assertEquals(NeedPolicy.FOOD_PRIORITY, PriorityTable.DEFAULTS.priority(NeedKind.FOOD));
        assertEquals(NeedPolicy.CONSTRUCTION_PRIORITY, PriorityTable.DEFAULTS.priority(NeedKind.CONSTRUCTION));
    }

    @Test void tableValidatesRangeAndCompleteness() {
        assertThrows(IllegalArgumentException.class, () -> PriorityTable.DEFAULTS.with(NeedKind.FOOD, PriorityTable.MAX + 1));
        assertThrows(IllegalArgumentException.class, () -> PriorityTable.DEFAULTS.with(NeedKind.FOOD, -1));
        assertThrows(IllegalArgumentException.class, () -> new PriorityTable(Map.of(NeedKind.FOOD, 1)));
        assertEquals(700, PriorityTable.DEFAULTS.with(NeedKind.CONSTRUCTION, 700).priority(NeedKind.CONSTRUCTION));
    }

    @Test void villageOverridesStoreOnlyDifferencesAndReportChanges() {
        var changes = new AtomicInteger();
        var priorities = new VillagePriorities(changes::incrementAndGet);
        assertEquals(PriorityTable.DEFAULTS, priorities.table(VILLAGE));
        assertTrue(priorities.set(VILLAGE, NeedKind.CONSTRUCTION, 900));
        assertFalse(priorities.set(VILLAGE, NeedKind.CONSTRUCTION, 900), "Same value is not a change");
        assertEquals(900, priorities.table(VILLAGE).priority(NeedKind.CONSTRUCTION));
        assertEquals(Map.of(VILLAGE.value(), Map.of(NeedKind.CONSTRUCTION, 900)), priorities.overrides());
        assertTrue(priorities.set(VILLAGE, NeedKind.CONSTRUCTION, NeedPolicy.CONSTRUCTION_PRIORITY));
        assertTrue(priorities.overrides().isEmpty(), "Default value removes the override");
        assertTrue(priorities.set(VILLAGE, NeedKind.FOOD, 10));
        assertTrue(priorities.reset(VILLAGE));
        assertFalse(priorities.reset(VILLAGE));
        assertEquals(4, changes.get());
    }

    @Test void restoreDoesNotNotifyAndRejectsInvalidData() {
        var changes = new AtomicInteger();
        var priorities = new VillagePriorities(changes::incrementAndGet);
        priorities.restore(VILLAGE.value(), Map.of(NeedKind.WOOD, 50));
        assertEquals(50, priorities.table(VILLAGE).priority(NeedKind.WOOD));
        assertEquals(0, changes.get());
        assertThrows(IllegalArgumentException.class, () -> priorities.restore(VILLAGE.value(), Map.of(NeedKind.FOOD, 1)));
        var fresh = new VillagePriorities();
        var other = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class, () -> fresh.restore(other, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> fresh.restore(other, Map.of(NeedKind.FOOD, NeedPolicy.FOOD_PRIORITY)));
        assertThrows(IllegalArgumentException.class, () -> fresh.restore(other, Map.of(NeedKind.FOOD, 5000)));
    }
}
