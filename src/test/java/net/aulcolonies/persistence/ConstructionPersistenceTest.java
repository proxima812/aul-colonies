package net.aulcolonies.persistence;

import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import net.aulcolonies.construction.ConstructionJournal;
import net.aulcolonies.economy.ReservationJournal;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.WarehouseJournal;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Схема 5: задания открытых строек, по одной на поселение; миграция 4→5. */
class ConstructionPersistenceTest {
    private static final UUID HOME = new UUID(1, 1);
    private static final UUID OTHER = new UUID(2, 2);
    private static final String COTTAGE = "aul_colonies:small_cottage";

    private static Village village(UUID id, String dimension, int x) {
        return new Village(new VillageId(id), new VillageLocation(dimension, x, 64, 0), 32, java.util.Set.of(), VillageState.ACTIVE, 0);
    }

    private static VillageManager villages() {
        var manager = new VillageManager();
        manager.register(village(HOME, "minecraft:overworld", 0));
        manager.register(village(OTHER, "minecraft:the_nether", 500));
        return manager;
    }

    private static ConstructionJournal.Saved home() { return new ConstructionJournal.Saved(HOME, "minecraft:overworld", COTTAGE, -5, 63, 12, 1, true); }
    private static ConstructionJournal.Saved other() { return new ConstructionJournal.Saved(OTHER, "minecraft:the_nether", COTTAGE, 490, 70, -3, 0, false); }

    private static JsonObject encode(VillageSnapshot snapshot) {
        return VillageSnapshot.CODEC.encodeStart(JsonOps.INSTANCE, snapshot).getOrThrow().getAsJsonObject();
    }

    private static VillageSnapshot snapshot(ConstructionJournal journal) {
        return VillageSnapshot.of(villages(), new WarehouseJournal(), new ReservationJournal(), journal);
    }

    @Test void roundTripIsExactAndDeterministic() {
        var forward = new ConstructionJournal(() -> {}, true);
        forward.put(home()); forward.put(other());
        var backward = new ConstructionJournal(() -> {}, true);
        backward.put(other()); backward.put(home());
        var json = encode(snapshot(forward));
        assertEquals(json, encode(snapshot(backward)), "Order of starts must not change the file");
        var parsed = VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, json).getOrThrow();
        assertEquals(List.of(home(), other()), parsed.constructions());
        assertEquals(VillageSnapshot.SCHEMA_VERSION, json.get("schemaVersion").getAsInt());
    }

    @Test void dirtyOnlyForActualChanges() {
        var dirty = new AtomicInteger();
        var journal = new ConstructionJournal(dirty::incrementAndGet, true);
        journal.restore(home());
        assertEquals(0, dirty.get(), "Loading is not a change");
        journal.put(home());
        assertEquals(0, dirty.get(), "Same site again is not a change");
        journal.put(new ConstructionJournal.Saved(HOME, "minecraft:overworld", COTTAGE, -5, 63, 12, 2, true));
        assertEquals(1, dirty.get(), "Another site of the village is added (R5: several sites per village)");
        assertEquals(2, journal.saved().size());
        assertFalse(journal.removeVillage(OTHER));
        assertEquals(1, dirty.get(), "Removing nothing is not a change");
        assertTrue(journal.removeVillage(HOME));
        assertEquals(2, dirty.get());
        assertTrue(journal.saved().isEmpty());
    }

    @Test void invalidConstructionsRejectWholeSnapshot() {
        var journal = new ConstructionJournal();
        journal.put(home());
        var json = encode(snapshot(journal));
        var cases = new ArrayList<JsonObject>();
        var missing = json.deepCopy(); missing.remove("constructions"); cases.add(missing);
        var unknownVillage = json.deepCopy(); site(unknownVillage).addProperty("village", new UUID(9, 9).toString()); cases.add(unknownVillage);
        var wrongDimension = json.deepCopy(); site(wrongDimension).addProperty("dimension", "minecraft:the_end"); cases.add(wrongDimension);
        var duplicate = json.deepCopy(); duplicate.getAsJsonArray("constructions").add(site(duplicate).deepCopy()); cases.add(duplicate);
        var badRotation = json.deepCopy(); site(badRotation).addProperty("turns", 4); cases.add(badRotation);
        var negativeRotation = json.deepCopy(); site(negativeRotation).addProperty("turns", -1); cases.add(negativeRotation);
        var badBlueprint = json.deepCopy(); site(badBlueprint).addProperty("blueprint", "Small Cottage"); cases.add(badBlueprint);
        var fractional = json.deepCopy(); site(fractional).addProperty("x", 1.5); cases.add(fractional);
        var noMirror = json.deepCopy(); site(noMirror).remove("mirror"); cases.add(noMirror);
        for (int i = 0; i < cases.size(); i++) assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, cases.get(i)).isError(), "case " + i);
    }

    @Test void schema4ReaderIsSeparateAndMigrationAddsNoSites() {
        var v4 = new VillageSnapshot(4, List.of(village(HOME, "minecraft:overworld", 0)), List.of(), List.of(), List.of());
        var json = VillageSnapshot.V4_CODEC.encodeStart(JsonOps.INSTANCE, v4).getOrThrow().getAsJsonObject();
        assertFalse(json.has("constructions"));
        assertEquals(v4, VillageSnapshot.V4_CODEC.parse(JsonOps.INSTANCE, json).getOrThrow());
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, json).isError(), "current reader must not accept schema 4");
        var migrated = v4.upgradedTo(VillageSnapshot.SCHEMA_VERSION);
        assertEquals(v4.villages(), migrated.villages());
        assertTrue(migrated.constructions().isEmpty(), "4->5 adds an empty construction list");
        assertTrue(VillageSnapshot.V4_CODEC.parse(JsonOps.INSTANCE, encode(migrated)).isError(), "schema 4 reader must not accept schema 5");
        var invalid = new VillageSnapshot(4, v4.villages(), List.of(), List.of(), List.of(), List.of(home()));
        assertTrue(VillageSnapshot.V4_CODEC.encodeStart(JsonOps.INSTANCE, invalid).isError(), "Schema 4 cannot carry constructions");
    }

    @Test void savedRejectsInvalidValues() {
        assertThrows(IllegalArgumentException.class, () -> new ConstructionJournal.Saved(HOME, "overworld", COTTAGE, 0, 0, 0, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new ConstructionJournal.Saved(HOME, "minecraft:overworld", COTTAGE, 0, 0, 0, 4, false));
        var journal = new ConstructionJournal();
        journal.restore(home());
        assertThrows(IllegalArgumentException.class, () -> journal.restore(home()), "One site per village");
    }

    private static JsonObject site(JsonObject json) { return json.getAsJsonArray("constructions").get(0).getAsJsonObject(); }
}
