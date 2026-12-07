package net.aulcolonies.persistence;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.ContainerRegistry;
import net.aulcolonies.warehouse.ContainerRegistry.Change;
import net.aulcolonies.warehouse.SettlementContainer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ContainerRegistryTest {
    private static final String OVERWORLD = "minecraft:overworld";
    private static final UUID HOME = new UUID(1, 1);
    private static final UUID OTHER = new UUID(2, 2);

    private static VillageLocation at(int x, int z) { return new VillageLocation(OVERWORLD, x, 64, z); }
    private static SettlementContainer single(UUID owner, int x, int z) { return new SettlementContainer(owner, List.of(at(x, z))); }
    private static SettlementContainer pair(UUID owner, int x, int z) { return new SettlementContainer(owner, List.of(at(x, z), at(x + 1, z))); }
    private static Village village(UUID id, String dimension) {
        int offset = id.equals(HOME) ? 0 : 8;
        return new Village(new VillageId(id), new VillageLocation(dimension, offset, 64, offset), 32, Set.of(), VillageState.ACTIVE, 0);
    }

    @Test void containerShapeIsValidated() {
        assertThrows(IllegalArgumentException.class, () -> new SettlementContainer(HOME, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new SettlementContainer(HOME, List.of(at(0, 0), at(1, 0), at(2, 0))));
        assertThrows(IllegalArgumentException.class, () -> new SettlementContainer(HOME, List.of(at(0, 0), at(2, 0))));
        assertThrows(IllegalArgumentException.class, () -> new SettlementContainer(HOME, List.of(at(0, 0), at(1, 1))));
        assertThrows(IllegalArgumentException.class, () -> new SettlementContainer(HOME,
                List.of(at(0, 0), new VillageLocation(OVERWORLD, 1, 65, 0))));
        assertThrows(IllegalArgumentException.class, () -> new SettlementContainer(HOME,
                List.of(at(0, 0), new VillageLocation("minecraft:the_nether", 1, 64, 0))));
        assertThrows(IllegalArgumentException.class, () -> new SettlementContainer(HOME,
                List.of(new VillageLocation(OVERWORLD, 0, 5000, 0))));
    }

    @Test void foreignOwnershipIsRejectedForEitherHalfWithoutChanges() {
        var changes = new AtomicInteger();
        var registry = new ContainerRegistry(changes::incrementAndGet, true);
        assertEquals(Change.ADDED, registry.register(single(OTHER, 1, 0)));
        assertEquals(Change.FOREIGN_OWNER, registry.register(single(HOME, 1, 0)));
        assertEquals(Change.FOREIGN_OWNER, registry.register(pair(HOME, 0, 0)));
        assertEquals(1, changes.get());
        assertEquals(List.of(single(OTHER, 1, 0)), registry.containers());
        assertTrue(registry.forVillage(HOME).isEmpty());
    }

    @Test void sameVillageRegistrationIsIdempotentAndReplacesOverlaps() {
        var changes = new AtomicInteger();
        var registry = new ContainerRegistry(changes::incrementAndGet, true);
        assertEquals(Change.ADDED, registry.register(single(HOME, 0, 0)));
        assertEquals(Change.UNCHANGED, registry.register(single(HOME, 0, 0)));
        assertEquals(1, changes.get());
        // Одиночный сундук стал двойным: старая запись заменяется новой.
        assertEquals(Change.REPLACED, registry.register(pair(HOME, 0, 0)));
        assertEquals(List.of(pair(HOME, 0, 0)), registry.containers());
        assertEquals(Optional.of(pair(HOME, 0, 0)), registry.at(at(1, 0)));
        assertEquals(2, changes.get());
        assertEquals(Change.UNCHANGED, registry.register(pair(HOME, 0, 0)));
        assertEquals(2, changes.get());
    }

    @Test void removeTakesWholeContainerAndDetachKeepsSurvivingHalf() {
        var changes = new AtomicInteger();
        var registry = new ContainerRegistry(changes::incrementAndGet, true);
        registry.register(pair(HOME, 0, 0));
        registry.register(single(HOME, 5, 5));
        assertEquals(Optional.of(pair(HOME, 0, 0)), registry.remove(at(1, 0)));
        assertTrue(registry.at(at(0, 0)).isEmpty());
        assertTrue(registry.remove(at(1, 0)).isEmpty());
        assertEquals(3, changes.get());

        registry.register(pair(HOME, 0, 0));
        assertTrue(registry.detach(at(0, 0)));
        assertEquals(Optional.of(single(HOME, 1, 0)), registry.at(at(1, 0)));
        assertTrue(registry.at(at(0, 0)).isEmpty());
        assertTrue(registry.detach(at(1, 0)));
        assertFalse(registry.detach(at(1, 0)));
        assertEquals(List.of(single(HOME, 5, 5)), registry.containers());
        assertEquals(6, changes.get());
    }

    @Test void perVillageLimitAndProtectedModeAreEnforced() {
        var registry = new ContainerRegistry();
        for (int i = 0; i < ContainerRegistry.MAX_PER_VILLAGE; i++) assertEquals(Change.ADDED, registry.register(single(HOME, i * 2, 0)));
        assertEquals(Change.LIMIT, registry.register(single(HOME, 1, 9)));
        assertEquals(Change.REPLACED, registry.register(pair(HOME, 0, 0)), "Replacing an existing entry stays within the limit");
        assertEquals(Change.ADDED, registry.register(single(OTHER, 1, 9)), "The limit is per village");
        var protectedRegistry = new ContainerRegistry(() -> {}, false);
        assertThrows(IllegalStateException.class, () -> protectedRegistry.register(single(HOME, 0, 0)));
        assertThrows(IllegalStateException.class, () -> protectedRegistry.remove(at(0, 0)));
        assertThrows(IllegalStateException.class, () -> protectedRegistry.detach(at(0, 0)));
    }

    private static JsonObject encoded(VillageSnapshot snapshot) {
        return VillageSnapshot.CODEC.encodeStart(JsonOps.INSTANCE, snapshot).getOrThrow().getAsJsonObject();
    }

    @Test void schema3RoundTripsContainersAndRejectsInvalidEntries() {
        var snapshot = new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, List.of(village(HOME, OVERWORLD), village(OTHER, OVERWORLD)), List.of(),
                List.of(pair(HOME, 0, 0), single(OTHER, 4, 4)));
        var json = encoded(snapshot);
        assertEquals(snapshot, VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, json).getOrThrow());
        assertEquals(OVERWORLD, json.getAsJsonArray("containers").get(0).getAsJsonObject().get("dimension").getAsString());

        var missing = json.deepCopy(); missing.remove("containers");
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, missing).isError(), "containers is required in schema 3");
        var unknown = json.deepCopy(); container(unknown, 0).addProperty("village", new UUID(9, 9).toString());
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, unknown).isError(), "unknown village");
        var foreignBlock = json.deepCopy(); container(foreignBlock, 1).getAsJsonArray("blocks").get(0).getAsJsonObject().addProperty("x", 1);
        container(foreignBlock, 1).getAsJsonArray("blocks").get(0).getAsJsonObject().addProperty("z", 0);
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, foreignBlock).isError(), "one block cannot belong to two villages");
        var dimension = json.deepCopy(); container(dimension, 0).addProperty("dimension", "minecraft:the_nether");
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, dimension).isError(), "dimension must match the village");
        var badDimension = json.deepCopy(); container(badDimension, 0).addProperty("dimension", "Not Valid");
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, badDimension).isError(), "invalid dimension id");
        var apart = json.deepCopy(); container(apart, 0).getAsJsonArray("blocks").get(1).getAsJsonObject().addProperty("x", 5);
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, apart).isError(), "halves must be neighbours");
        var empty = json.deepCopy(); container(empty, 0).add("blocks", new JsonArray());
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, empty).isError(), "empty container");
        var fractional = json.deepCopy(); container(fractional, 0).getAsJsonArray("blocks").get(0).getAsJsonObject().addProperty("y", 64.5);
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, fractional).isError(), "fractional coordinate");
    }

    @Test void schema3RejectsTooManyContainersForOneVillage() {
        var containers = new java.util.ArrayList<SettlementContainer>();
        for (int i = 0; i <= ContainerRegistry.MAX_PER_VILLAGE; i++) containers.add(single(HOME, i * 2, 0));
        var json = encoded(new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, List.of(village(HOME, OVERWORLD)), List.of(), containers.subList(0, ContainerRegistry.MAX_PER_VILLAGE)));
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, json).isSuccess());
        var extra = VillageSnapshot.CONTAINER.encodeStart(JsonOps.INSTANCE, containers.getLast()).getOrThrow();
        json.getAsJsonArray("containers").add(extra);
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, json).isError());
    }

    @Test void schema2HasSeparateReaderAndCannotCarryContainers() {
        var v2 = new VillageSnapshot(2, List.of(village(HOME, OVERWORLD)), List.of());
        var json = VillageSnapshot.V2_CODEC.encodeStart(JsonOps.INSTANCE, v2).getOrThrow().getAsJsonObject();
        assertFalse(json.has("containers"));
        assertEquals(v2, VillageSnapshot.V2_CODEC.parse(JsonOps.INSTANCE, json).getOrThrow());
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, json).isError(), "current reader must not accept schema 2");
        var current = encoded(new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, List.of(village(HOME, OVERWORLD)), List.of(), List.of()));
        assertTrue(VillageSnapshot.V2_CODEC.parse(JsonOps.INSTANCE, current).isError(), "schema 2 reader must not accept the current schema");
        assertTrue(VillageSnapshot.LEGACY_CODEC.parse(JsonOps.INSTANCE, json).isError());
    }

    private static JsonObject container(JsonObject root, int index) {
        return root.getAsJsonArray("containers").get(index).getAsJsonObject();
    }
}
