package net.aulcolonies.persistence;

import com.mojang.serialization.JsonOps;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.aulcolonies.warehouse.WarehousePlan;
import net.aulcolonies.worldgen.WarehousePlanner;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class WarehouseJournalTest {
    private WarehousePlan fixture() {
        var layout = new WarehousePlanner.Result(List.of(new WarehousePlanner.Site(0, 63, 0, 0, 0),
                new WarehousePlanner.Site(20, 64, 0, 1, 1), new WarehousePlanner.Site(40, 65, 0, 2, 2)),
                WarehousePlanner.Reason.READY, Map.of(WarehousePlanner.Reason.NO_SPACE, 4), 3, 165, 156);
        return new WarehousePlan(WarehousePlan.keyId("minecraft:overworld", "minecraft:village_plains", 0, 0),
                "minecraft:overworld", "minecraft:village_plains", 0, 0, 1, 2, 63, 2, layout,
                List.of(WarehousePlan.Inspection.UNCHECKED, WarehousePlan.Inspection.VERIFIED, WarehousePlan.Inspection.DAMAGED), Optional.empty());
    }
    @Test void roundTripIncludesIntentCountersInspectionsAndOptionalAssociation() {
        var plan = fixture();
        var encoded = WarehousePlanCodec.CODEC.encodeStart(JsonOps.INSTANCE, plan).getOrThrow();
        assertEquals(plan, WarehousePlanCodec.CODEC.parse(JsonOps.INSTANCE, encoded).getOrThrow());
        var linked = plan.withVillage(Optional.of(new UUID(1, 2)));
        assertEquals(linked, WarehousePlanCodec.CODEC.parse(JsonOps.INSTANCE,
                WarehousePlanCodec.CODEC.encodeStart(JsonOps.INSTANCE, linked).getOrThrow()).getOrThrow());
        var incomplete = new WarehousePlan(plan.id(), plan.dimension(), plan.structure(), 0, 0, 1, 2, 63, 2,
                new WarehousePlanner.Result(List.of(), WarehousePlanner.Reason.NO_SPACE, Map.of(), 0, 0, 0), List.of(), Optional.empty());
        assertEquals(incomplete, WarehousePlanCodec.CODEC.parse(JsonOps.INSTANCE,
                WarehousePlanCodec.CODEC.encodeStart(JsonOps.INSTANCE, incomplete).getOrThrow()).getOrThrow());
    }
    @Test void invalidIdentityVersionCountersAndSlotsAreRejectedWithoutPartialResults() {
        for (String key : List.of("id", "algorithmVersion", "dimension", "structure", "startX")) {
            var json = WarehousePlanCodec.CODEC.encodeStart(JsonOps.INSTANCE, fixture()).getOrThrow().getAsJsonObject();
            switch (key) {
                case "id" -> json.addProperty(key, new UUID(5, 6).toString());
                case "algorithmVersion" -> json.addProperty(key, 2);
                case "dimension" -> json.addProperty(key, "Bad Dimension");
                case "structure" -> json.addProperty(key, "example:village_plains");
                case "startX" -> json.addProperty(key, 0.5);
            }
            assertTrue(WarehousePlanCodec.CODEC.parse(JsonOps.INSTANCE, json).isError(), key);
        }
        for (String key : List.of("slot", "turns", "x", "floorY")) {
            var json = WarehousePlanCodec.CODEC.encodeStart(JsonOps.INSTANCE, fixture()).getOrThrow().getAsJsonObject();
            var site = json.getAsJsonObject("layout").getAsJsonArray("sites").get(0).getAsJsonObject();
            site.addProperty(key, key.equals("floorY") || key.equals("x") ? Integer.MAX_VALUE : -1);
            assertTrue(WarehousePlanCodec.CODEC.parse(JsonOps.INSTANCE, json).isError(), key);
        }
        for (String key : List.of("candidates", "heightQueries", "columnQueries")) {
            var json = WarehousePlanCodec.CODEC.encodeStart(JsonOps.INSTANCE, fixture()).getOrThrow().getAsJsonObject();
            json.getAsJsonObject("layout").addProperty(key, Integer.MAX_VALUE);
            assertTrue(WarehousePlanCodec.CODEC.parse(JsonOps.INSTANCE, json).isError(), key);
        }
    }
    @Test void missingInspectionPartialTripleAndReadyWithoutSitesAreRejected() {
        for (String kind : List.of("inspection", "partial", "empty-ready", "duplicate-slot", "overlap")) {
            var json = WarehousePlanCodec.CODEC.encodeStart(JsonOps.INSTANCE, fixture()).getOrThrow().getAsJsonObject();
            var sites = json.getAsJsonObject("layout").getAsJsonArray("sites");
            switch (kind) {
                case "inspection" -> json.getAsJsonArray("inspections").remove(0);
                case "partial" -> sites.remove(0);
                case "empty-ready" -> { sites.remove(2); sites.remove(1); sites.remove(0); }
                case "duplicate-slot" -> sites.get(1).getAsJsonObject().addProperty("slot", 0);
                case "overlap" -> sites.get(1).getAsJsonObject().addProperty("x", 0);
            }
            assertTrue(WarehousePlanCodec.CODEC.parse(JsonOps.INSTANCE, json).isError(), kind);
        }
    }
    @Test void rootRequiresPlansAndRejectsDuplicatesUnknownLinksAndFutureSchemas() {
        var snapshot = new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, List.of(), List.of(fixture()));
        var encoded = VillageSnapshot.CODEC.encodeStart(JsonOps.INSTANCE, snapshot).getOrThrow().getAsJsonObject();
        assertEquals(snapshot, VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, encoded).getOrThrow());
        var missing = encoded.deepCopy(); missing.remove("warehousePlans");
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, missing).isError());
        var duplicate = encoded.deepCopy(); duplicate.getAsJsonArray("warehousePlans").add(duplicate.getAsJsonArray("warehousePlans").get(0).deepCopy());
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, duplicate).isError());
        var linked = encoded.deepCopy(); linked.getAsJsonArray("warehousePlans").get(0).getAsJsonObject().addProperty("villageId", new UUID(8, 9).toString());
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, linked).isError());
        var future = encoded.deepCopy(); future.addProperty("schemaVersion", VillageSnapshot.SCHEMA_VERSION + 1);
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, future).isError());
        assertTrue(VillageSnapshot.LEGACY_CODEC.parse(JsonOps.INSTANCE, encoded).isError());
        var villageId = new UUID(9, 10);
        var village = new net.aulcolonies.village.Village(new net.aulcolonies.village.VillageId(villageId),
                new net.aulcolonies.village.VillageLocation("minecraft:overworld", 2, 63, 2), 32, java.util.Set.of(), net.aulcolonies.village.VillageState.ACTIVE, 0);
        var validAssociation = new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, List.of(village), List.of(fixture().withVillage(Optional.of(villageId))));
        var validJson = VillageSnapshot.CODEC.encodeStart(JsonOps.INSTANCE, validAssociation).getOrThrow().getAsJsonObject();
        assertEquals(validAssociation, VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, validJson).getOrThrow());
        validJson.getAsJsonArray("villages").get(0).getAsJsonObject().getAsJsonObject("center").addProperty("dimension", "minecraft:the_nether");
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, validJson).isError());
    }
    @Test void legacyFormatHasSeparateStrictReader() {
        var legacy = new VillageSnapshot(1, List.of());
        var json = VillageSnapshot.LEGACY_CODEC.encodeStart(JsonOps.INSTANCE, legacy).getOrThrow();
        assertEquals(legacy, VillageSnapshot.LEGACY_CODEC.parse(JsonOps.INSTANCE, json).getOrThrow());
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, json).isError());
        json.getAsJsonObject().addProperty("schemaVersion", 1.5);
        assertTrue(VillageSnapshot.LEGACY_CODEC.parse(JsonOps.INSTANCE, json).isError());
    }
    @Test void replayNoOpAndInspectionChangesHaveExactDirtyCounts() {
        var changes = new AtomicInteger();
        var journal = new WarehouseJournal(changes::incrementAndGet, true);
        assertTrue(journal.importPlan(fixture()));
        assertFalse(journal.importPlan(fixture().withInspection(0, WarehousePlan.Inspection.VERIFIED)));
        assertEquals(1, changes.get());
        journal.inspect(fixture().id(), 0, WarehousePlan.Inspection.UNCHECKED);
        assertEquals(1, changes.get());
        journal.inspect(fixture().id(), 0, WarehousePlan.Inspection.VERIFIED);
        assertEquals(2, changes.get());
        journal.linkVillage(fixture().id(), Optional.of(new UUID(9, 10)));
        journal.linkVillage(fixture().id(), Optional.of(new UUID(9, 10)));
        assertEquals(3, changes.get());
        var changed = new WarehousePlan(fixture().id(), fixture().dimension(), fixture().structure(), 0, 0, 1, 3, 63, 2,
                fixture().layout(), fixture().inspections(), Optional.empty());
        assertThrows(IllegalArgumentException.class, () -> journal.importPlan(changed));
        assertEquals(3, changes.get());
        var protectedJournal = new WarehouseJournal(changes::incrementAndGet, false);
        assertThrows(IllegalStateException.class, () -> protectedJournal.importPlan(fixture()));
        assertFalse(protectedJournal.writable());
    }
}
