package net.aulcolonies.persistence;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import net.aulcolonies.village.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class VillageSnapshotTest {
    private Village fixture() {
        return new Village(new VillageId(new UUID(1, 2)), new VillageLocation("minecraft:the_nether", -44, 70, 91),
                64, Set.of(new UUID(3, 4)), VillageState.DORMANT, 12345);
    }

    private JsonObject encoded() {
        return VillageSnapshot.CODEC.encodeStart(JsonOps.INSTANCE,
                new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, List.of(fixture()))).getOrThrow().getAsJsonObject();
    }

    @Test void codecRoundTripsEveryFieldAndEmptyRegistry() {
        var expected = new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, List.of(fixture()));
        assertEquals(expected, VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, encoded()).getOrThrow());
        var empty = new VillageSnapshot(VillageSnapshot.SCHEMA_VERSION, List.of());
        assertEquals(empty, VillageSnapshot.CODEC.parse(JsonOps.INSTANCE,
                VillageSnapshot.CODEC.encodeStart(JsonOps.INSTANCE, empty).getOrThrow()).getOrThrow());
    }

    @Test void unsupportedMissingAndFractionalSchemasAreRejected() {
        for (String input : List.of("{}", "{\"schemaVersion\":999,\"villages\":[]}",
                "{\"schemaVersion\":0,\"villages\":[]}", "{\"schemaVersion\":1.5,\"villages\":[]}",
                "{\"schemaVersion\":4294967297,\"villages\":[]}", "{\"schemaVersion\":1}")) {
            assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString(input)).isError(), input);
        }
    }

    @Test void optionalFieldsHaveExplicitDefaultsButInvalidValuesAreRejected() {
        var data = encoded();
        var village = data.getAsJsonArray("villages").get(0).getAsJsonObject();
        village.remove("state"); village.remove("citizens"); village.remove("createdAtGameTick");
        var loaded = VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, data).getOrThrow().villages().getFirst();
        assertEquals(VillageState.ACTIVE, loaded.state());
        assertEquals(Set.of(), loaded.citizens());
        assertEquals(0, loaded.createdAtGameTick());
        for (String state : List.of("UNKNOWN", "", "active")) {
            village.addProperty("state", state);
            assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, data).isError());
        }
    }

    @Test void duplicateIdsCentersAndCitizensAreRejectedAsWholeSnapshot() {
        var data = encoded();
        data.getAsJsonArray("villages").add(data.getAsJsonArray("villages").get(0).deepCopy());
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, data).isError());
        data.getAsJsonArray("villages").get(1).getAsJsonObject().addProperty("id", new UUID(5, 6).toString());
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, data).isError());
        data = encoded();
        var citizens = data.getAsJsonArray("villages").get(0).getAsJsonObject().getAsJsonArray("citizens");
        citizens.add(citizens.get(0).deepCopy());
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, data).isError());
    }

    @Test void invalidRequiredFieldsAndNonintegralCoordinatesCannotBeTruncated() {
        for (String field : List.of("id", "center", "radius")) {
            var data = encoded();
            data.getAsJsonArray("villages").get(0).getAsJsonObject().remove(field);
            assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, data).isError());
        }
        for (String bad : List.of("0", "-1", "1.5", "4294967297")) {
            var data = encoded();
            data.getAsJsonArray("villages").get(0).getAsJsonObject().add("radius", JsonParser.parseString(bad));
            assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, data).isError());
        }
        var data = encoded();
        data.getAsJsonArray("villages").get(0).getAsJsonObject().getAsJsonObject("center").addProperty("x", 1.5);
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, data).isError());
        data = encoded();
        data.getAsJsonArray("villages").get(0).getAsJsonObject().getAsJsonObject("center").addProperty("dimension", "Bad Dimension");
        assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, data).isError());
        for (String bad : List.of("-1", "0.5", "9223372036854775808")) {
            data = encoded();
            data.getAsJsonArray("villages").get(0).getAsJsonObject().add("createdAtGameTick", JsonParser.parseString(bad));
            assertTrue(VillageSnapshot.CODEC.parse(JsonOps.INSTANCE, data).isError());
        }
    }

    @Test void dirtyCallbackOnlyFiresAfterActualSuccessfulChangesAndProtectedRegistryRejectsWrites() {
        var changes = new AtomicInteger();
        var manager = new VillageManager(changes::incrementAndGet, true);
        manager.register(fixture());
        assertEquals(1, changes.get());
        assertThrows(IllegalArgumentException.class, () -> manager.register(fixture()));
        manager.changeState(fixture().id(), VillageState.DORMANT);
        assertEquals(1, changes.get());
        manager.changeState(fixture().id(), VillageState.ACTIVE);
        assertEquals(2, changes.get());
        var protectedManager = new VillageManager(changes::incrementAndGet, false);
        assertThrows(IllegalStateException.class, () -> protectedManager.register(fixture()));
        assertThrows(IllegalStateException.class, () -> protectedManager.changeState(fixture().id(), VillageState.ACTIVE));
        assertEquals(2, changes.get());
        assertFalse(protectedManager.writable());
    }
}
