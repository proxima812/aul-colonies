package net.aulcolonies.persistence;

import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import net.aulcolonies.economy.NeedPlanner;
import net.aulcolonies.economy.Reservation;
import net.aulcolonies.economy.ReservationJournal;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.WarehouseJournal;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Схема 4: резервы задач и счётчик ID; резервы потребностей не сохраняются. */
class ReservationPersistenceTest {
    private static final UUID HOME = new UUID(1, 1);
    private static final UUID OTHER = new UUID(2, 2);
    private static final String LOG = "minecraft:oak_log";
    private static final String BREAD = "minecraft:bread";

    private static Village village(UUID id, int x) {
        return new Village(new VillageId(id), new VillageLocation("minecraft:overworld", x, 64, 0), 32, java.util.Set.of(), VillageState.ACTIVE, 0);
    }

    private static VillageManager villages() {
        var manager = new VillageManager();
        manager.register(village(HOME, 0)); manager.register(village(OTHER, 500));
        return manager;
    }

    private static JsonObject encode(VillageSnapshot snapshot) {
        return VillageSnapshot.CODEC.encodeStart(JsonOps.INSTANCE, snapshot).getOrThrow().getAsJsonObject();
    }

    /** Журнал с резервами двух задач и одной потребности; потребность не должна попасть в снимок. */
    private static ReservationJournal filled(Runnable onChange) {
        var journal = new ReservationJournal(onChange, true);
        var stock = Map.of(LOG, 20L, BREAD, 5L);
        var home = journal.ledger(HOME);
        home.reserve("task:build:7", 400, LOG, 6, stock);
        home.reserve(NeedPlanner.OWNER_PREFIX + "food", 300, BREAD, 5, stock);
        home.reserve("task:build:8", 100, LOG, 4, stock);
        journal.ledger(OTHER).reserve("task:farm:1", 50, BREAD, 2, stock);
        return journal;
    }

    @Test void taskReservationsRoundTripAndNeedReservationsAreNotSaved() {
        var journal = filled(() -> {});
        var snapshot = VillageSnapshot.of(villages(), new WarehouseJournal(), journal, new net.aulcolonies.construction.ConstructionJournal());
        var json = encode(snapshot);
        var parsed = VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, json).getOrThrow();
        assertEquals(snapshot, parsed);
        var home = parsed.reservations().getFirst();
        assertEquals(HOME, home.village());
        assertEquals(4, home.nextId(), "Counter includes the unsaved need reservation ID");
        assertEquals(List.of(new Reservation(1, "task:build:7", LOG, 6, 400), new Reservation(3, "task:build:8", LOG, 4, 100)),
                home.reservations(), "Only task reservations, in creation (ID) order");
        assertEquals(OTHER, parsed.reservations().get(1).village());

        var restored = new ReservationJournal(() -> fail("Restore must not mark data dirty"), true);
        parsed.reservations().forEach(restored::restore);
        assertEquals(journal.ledger(HOME).persistentReservations(), restored.ledger(HOME).persistentReservations());
        assertEquals(List.of(HOME, OTHER), List.copyOf(restored.unverified()), "Restored reservations wait for reconcile");
    }

    @Test void encodingIsDeterministicAcrossInsertionOrder() {
        var first = encode(VillageSnapshot.of(villages(), new WarehouseJournal(), filled(() -> {}), new net.aulcolonies.construction.ConstructionJournal()));
        var journal = new ReservationJournal(() -> {}, true);
        var stock = Map.of(LOG, 20L, BREAD, 5L);
        journal.ledger(OTHER).reserve("task:farm:1", 50, BREAD, 2, stock);
        var home = journal.ledger(HOME);
        home.reserve("task:build:7", 400, LOG, 6, stock);
        home.reserve(NeedPlanner.OWNER_PREFIX + "food", 300, BREAD, 5, stock);
        home.reserve("task:build:8", 100, LOG, 4, stock);
        assertEquals(first, encode(VillageSnapshot.of(villages(), new WarehouseJournal(), journal, new net.aulcolonies.construction.ConstructionJournal())));
        // Повторная запись того же состояния даёт те же данные.
        var parsed = VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, first).getOrThrow();
        assertEquals(first, encode(parsed));
    }

    @Test void idsNeverRepeatAfterRestart() {
        var journal = filled(() -> {});
        var saved = journal.saved();
        journal.ledger(HOME).releaseOwner("task:build:7");
        journal.ledger(HOME).releaseOwner("task:build:8");
        var used = new HashSet<Long>();
        for (var entry : saved.getFirst().reservations()) used.add(entry.id());
        used.add(2L); // ID резерва потребности из прошлой сессии
        var restored = new ReservationJournal(() -> {}, true);
        saved.forEach(restored::restore);
        var stock = Map.of(LOG, 100L, BREAD, 100L);
        restored.ledger(HOME).reserve("task:build:9", 1, LOG, 1, stock);
        restored.ledger(HOME).reserve("task:build:10", 1, BREAD, 1, stock);
        for (var entry : restored.ledger(HOME).reservations()) {
            if (entry.owner().startsWith("task:build:9") || entry.owner().equals("task:build:10")) assertFalse(used.contains(entry.id()), "Reused ID " + entry.id());
        }
        assertEquals(List.of(4L, 5L), restored.ledger(HOME).reservations().stream().map(Reservation::id).filter(id -> id > 3).toList());

        // Все задачи сняты: счётчик всё равно сохраняется.
        var empty = new ReservationJournal(() -> {}, true);
        var ledger = empty.ledger(HOME);
        ledger.reserve("task:a", 1, LOG, 1, stock);
        ledger.releaseOwner("task:a");
        assertEquals(List.of(new ReservationJournal.Saved(HOME, 2, List.of())), empty.saved());
        assertTrue(new ReservationJournal().saved().isEmpty(), "Untouched ledgers are not written");
    }

    @Test void dirtyOnlyForActualPersistentChanges() {
        var dirty = new AtomicInteger();
        var journal = new ReservationJournal(dirty::incrementAndGet, true);
        var ledger = journal.ledger(HOME);
        var stock = Map.of(LOG, 10L, BREAD, 10L);
        assertEquals(0, dirty.get(), "Creating an empty ledger is not a change");
        ledger.reserve(NeedPlanner.OWNER_PREFIX + "wood", 200, LOG, 3, stock);
        assertEquals(1, dirty.get(), "A new ID advances the saved counter, even for a need");
        ledger.reserve(NeedPlanner.OWNER_PREFIX + "wood", 200, LOG, 1, stock);
        ledger.reduce(ledger.find(NeedPlanner.OWNER_PREFIX + "wood", LOG).orElseThrow().id(), 1);
        ledger.reprioritize(NeedPlanner.OWNER_PREFIX + "wood", 250);
        ledger.releaseOwner(NeedPlanner.OWNER_PREFIX + "wood");
        assertEquals(1, dirty.get(), "Need amounts are derived and never mark SavedData dirty");
        assertEquals(0, ledger.reserve("task:a", 1, "minecraft:stone", 1, stock), "Nothing to reserve");
        assertEquals(1, dirty.get(), "Failed reservation is not a change");
        ledger.reserve("task:a", 1, LOG, 4, stock);
        assertEquals(2, dirty.get());
        ledger.reserve("task:a", 1, LOG, 1, stock);
        assertEquals(3, dirty.get(), "Growing a task reservation is a change");
        ledger.reprioritize("task:a", 1);
        assertEquals(3, dirty.get(), "Same priority is not a change");
        ledger.reprioritize("task:a", 2);
        assertEquals(4, dirty.get());
        assertTrue(ledger.reconcile(stock).isEmpty());
        assertEquals(4, dirty.get(), "Reconcile without discrepancy is not a change");
        ledger.reconcile(Map.of(LOG, 1L));
        assertEquals(5, dirty.get(), "Trim of a task reservation is a change");
        assertEquals(0, ledger.reduce(999, 1));
        assertFalse(ledger.release(999));
        assertEquals(0, ledger.releaseOwner("task:none"));
        assertEquals(5, dirty.get(), "Missing targets are not changes");
        assertEquals(1, ledger.releaseOwner("task:a"));
        assertEquals(6, dirty.get());
    }

    @Test void invalidReservationsRejectWholeSnapshot() {
        var json = encode(VillageSnapshot.of(villages(), new WarehouseJournal(), filled(() -> {}), new net.aulcolonies.construction.ConstructionJournal()));
        var cases = new ArrayList<JsonObject>();
        var missing = json.deepCopy(); missing.remove("reservations"); cases.add(missing);
        var unknownVillage = json.deepCopy(); ledger(unknownVillage, 0).addProperty("village", new UUID(9, 9).toString()); cases.add(unknownVillage);
        var duplicateVillage = json.deepCopy(); duplicateVillage.getAsJsonArray("reservations").add(ledger(duplicateVillage, 0).deepCopy()); cases.add(duplicateVillage);
        var counterBehind = json.deepCopy(); ledger(counterBehind, 0).addProperty("nextId", 3); cases.add(counterBehind);
        var zeroCounter = json.deepCopy(); ledger(zeroCounter, 0).addProperty("nextId", 0); cases.add(zeroCounter);
        var maxCounter = json.deepCopy(); ledger(maxCounter, 0).addProperty("nextId", Long.MAX_VALUE); cases.add(maxCounter);
        var duplicateId = json.deepCopy(); entry(duplicateId, 1).addProperty("id", 1); cases.add(duplicateId);
        var duplicatePair = json.deepCopy(); entry(duplicatePair, 1).addProperty("owner", "task:build:7"); cases.add(duplicatePair);
        var needOwner = json.deepCopy(); entry(needOwner, 0).addProperty("owner", "need:food"); cases.add(needOwner);
        var emptyOwner = json.deepCopy(); entry(emptyOwner, 0).addProperty("owner", ""); cases.add(emptyOwner);
        var longOwner = json.deepCopy(); entry(longOwner, 0).addProperty("owner", "t".repeat(ReservationJournal.MAX_OWNER_LENGTH + 1)); cases.add(longOwner);
        var badItem = json.deepCopy(); entry(badItem, 0).addProperty("item", "Oak Log"); cases.add(badItem);
        var zeroCount = json.deepCopy(); entry(zeroCount, 0).addProperty("count", 0); cases.add(zeroCount);
        var fractionalCount = json.deepCopy(); entry(fractionalCount, 0).addProperty("count", 1.5); cases.add(fractionalCount);
        var negativeId = json.deepCopy(); entry(negativeId, 0).addProperty("id", -1); cases.add(negativeId);
        var noPriority = json.deepCopy(); entry(noPriority, 0).remove("priority"); cases.add(noPriority);
        for (int i = 0; i < cases.size(); i++) assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, cases.get(i)).isError(), "case " + i);
    }

    @Test void schema3ReaderIsSeparateAndCannotCarryReservations() {
        var v3 = new VillageSnapshot(3, List.of(village(HOME, 0)), List.of(), List.of());
        var json = VillageSnapshot.V3_CODEC.encodeStart(JsonOps.INSTANCE, v3).getOrThrow().getAsJsonObject();
        assertFalse(json.has("reservations"));
        assertEquals(v3, VillageSnapshot.V3_CODEC.parse(JsonOps.INSTANCE, json).getOrThrow());
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, json).isError(), "current reader must not accept schema 3");
        var migrated = v3.upgradedTo(VillageSnapshot.SCHEMA_VERSION);
        assertEquals(VillageSnapshot.SCHEMA_VERSION, migrated.schemaVersion());
        assertEquals(v3.villages(), migrated.villages());
        assertTrue(migrated.reservations().isEmpty(), "3->4 adds an empty reservation list");
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, encode(migrated)).isSuccess());
        var current = encode(migrated);
        assertTrue(VillageSnapshot.V3_CODEC.parse(JsonOps.INSTANCE, current).isError(), "schema 3 reader must not accept schema 4");
    }

    @Test void restoreRequiresConsistentLedger() {
        var ok = new Reservation(1, "task:a", LOG, 2, 1);
        assertThrows(IllegalArgumentException.class, () -> ReservationLedger.restore(1, List.of(ok), () -> {}), "ID must be below counter");
        assertThrows(IllegalArgumentException.class, () -> ReservationLedger.restore(5, List.of(ok, new Reservation(2, "task:a", LOG, 1, 1)), () -> {}));
        assertThrows(IllegalArgumentException.class, () -> ReservationLedger.restore(5, List.of(new Reservation(1, "need:food", BREAD, 1, 1)), () -> {}));
        var ledger = ReservationLedger.restore(5, List.of(ok), () -> {});
        assertEquals(5, ledger.nextId());
        assertEquals(List.of(ok), ledger.reservations());
    }

    private static JsonObject ledger(JsonObject root, int index) {
        return root.getAsJsonArray("reservations").get(index).getAsJsonObject();
    }

    private static JsonObject entry(JsonObject root, int index) {
        return ledger(root, 0).getAsJsonArray("entries").get(index).getAsJsonObject();
    }
}
