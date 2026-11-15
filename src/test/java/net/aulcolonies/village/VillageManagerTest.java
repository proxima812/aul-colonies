package net.aulcolonies.village;

import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class VillageManagerTest {
    private static final VillageLocation CENTER = new VillageLocation("minecraft:overworld", 12, 64, -8);

    private Village village(VillageId id, VillageLocation location) {
        return new Village(id, location, 64, Set.of(), VillageState.ACTIVE, 0);
    }

    @Test void generatedIdsAreDistinctAndNullIdsAreRejected() {
        assertNotEquals(VillageId.create(), VillageId.create());
        assertThrows(NullPointerException.class, () -> new VillageId(null));
        UUID uuid = UUID.fromString("11111111-1111-1111-1111-111111111111");
        assertEquals(new VillageId(uuid), new VillageId(uuid));
    }

    @Test void registeredVillageCanBeFoundWithoutExposingMutableRegistry() {
        var manager = new VillageManager();
        var village = village(VillageId.create(), CENTER);
        manager.register(village);
        assertEquals(village, manager.find(village.id()).orElseThrow());
        var snapshot = manager.villages();
        assertThrows(UnsupportedOperationException.class, snapshot::clear);
        manager.register(village(VillageId.create(), new VillageLocation("minecraft:overworld", 200, 64, 0)));
        assertEquals(1, snapshot.size());
        assertEquals(2, manager.villages().size());
    }

    @Test void duplicateIdIsRejectedWithoutPartiallyChangingIndexes() {
        var manager = new VillageManager();
        var first = village(VillageId.create(), CENTER);
        manager.register(first);
        var otherCenter = new VillageLocation("minecraft:overworld", 100, 64, 0);
        assertThrows(IllegalArgumentException.class, () -> manager.register(village(first.id(), otherCenter)));
        manager.register(village(VillageId.create(), otherCenter));
        assertEquals(first, manager.find(first.id()).orElseThrow());
        assertEquals(2, manager.villages().size());
    }

    @Test void duplicateCenterIsRejectedButSameCoordinatesInAnotherDimensionAreAllowed() {
        var manager = new VillageManager();
        manager.register(village(VillageId.create(), CENTER));
        var duplicateId = VillageId.create();
        assertThrows(IllegalArgumentException.class, () -> manager.register(village(duplicateId, CENTER)));
        assertTrue(manager.find(duplicateId).isEmpty());
        manager.register(village(duplicateId, new VillageLocation("minecraft:the_nether", 12, 64, -8)));
        assertEquals(2, manager.villages().size());
    }

    @Test void statesChangeThroughManagerWithoutMutatingOlderSnapshot() {
        var manager = new VillageManager();
        var first = village(VillageId.create(), CENTER);
        manager.register(first);
        manager.changeState(first.id(), VillageState.DORMANT);
        assertEquals(VillageState.DORMANT, manager.find(first.id()).orElseThrow().state());
        assertEquals(VillageState.ACTIVE, first.state());
        assertEquals(CENTER, manager.find(first.id()).orElseThrow().center());
        assertThrows(IllegalArgumentException.class, () -> manager.changeState(VillageId.create(), VillageState.ACTIVE));
    }

    @Test void separateManagersCannotShareWorldState() {
        var first = new VillageManager();
        var second = new VillageManager();
        first.register(village(VillageId.create(), CENTER));
        assertTrue(second.villages().isEmpty());
    }

    @Test void invalidModelsAreRejectedAndCitizenMembershipIsCopied() {
        assertThrows(IllegalArgumentException.class, () -> new VillageLocation("Overworld", 0, 64, 0));
        assertThrows(IllegalArgumentException.class, () -> new Village(VillageId.create(), CENTER, 0, Set.of(), VillageState.ACTIVE, 0));
        assertThrows(IllegalArgumentException.class, () -> new Village(VillageId.create(), CENTER, 64, Set.of(), VillageState.ACTIVE, -1));
        var citizens = new java.util.HashSet<UUID>();
        var citizen = UUID.randomUUID();
        citizens.add(citizen);
        var village = new Village(VillageId.create(), CENTER, 64, citizens, VillageState.ACTIVE, 0);
        citizens.clear();
        assertEquals(Set.of(citizen), village.citizens());
        assertThrows(UnsupportedOperationException.class, () -> village.citizens().clear());
    }
}
