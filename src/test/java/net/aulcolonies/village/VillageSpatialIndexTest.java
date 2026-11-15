package net.aulcolonies.village;

import org.junit.jupiter.api.Test;

import java.util.Comparator;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class VillageSpatialIndexTest {
    @Test void centerChunkIndexUsesFloorDivisionAndDimensionCounts() {
        var manager = new VillageManager();
        var negative = village(1, "minecraft:overworld", -1, -17, 5);
        manager.register(negative);
        manager.register(village(2, "minecraft:the_nether", -1, -17, 5));
        assertEquals(java.util.List.of(negative), manager.withCentersInChunk("minecraft:overworld", -1, -2));
        assertTrue(manager.withCentersInChunk("minecraft:overworld", 0, -1).isEmpty());
        assertEquals(1, manager.count("minecraft:the_nether"));
        assertEquals(0, manager.count("test:missing"));
        assertTrue(manager.withCentersInChunk("minecraft:overworld", Integer.MAX_VALUE, 0).isEmpty());
    }
    private Village village(long id, String dimension, int x, int z, int radius) {
        return new Village(new VillageId(new UUID(0, id)), new VillageLocation(dimension, x, 64, z),
                radius, Set.of(), VillageState.ACTIVE, 0);
    }

    @Test void horizontalCircleIncludesBoundaryButNotBoundingSquareAndIgnoresHeight() {
        var manager = new VillageManager();
        var village = village(1, "minecraft:overworld", -64, -64, 5);
        manager.register(village);
        assertEquals(village, manager.findContaining(new VillageLocation("minecraft:overworld", -61, -100, -60)).orElseThrow());
        assertTrue(manager.findContaining(new VillageLocation("minecraft:overworld", -59, 64, -59)).isEmpty());
        assertTrue(manager.findContaining(new VillageLocation("minecraft:overworld", -58, 64, -64)).isEmpty());
        assertTrue(manager.findContaining(new VillageLocation("minecraft:the_nether", -64, 64, -64)).isEmpty());
    }

    @Test void closestCenterWinsAndUuidBreaksTiesRegardlessOfRegistrationOrder() {
        var left = village(2, "minecraft:overworld", -2, 0, 10);
        var right = village(1, "minecraft:overworld", 2, 0, 10);
        for (boolean reverse : new boolean[]{false, true}) {
            var manager = new VillageManager();
            manager.register(reverse ? right : left);
            manager.register(reverse ? left : right);
            assertEquals(right, manager.findContaining(new VillageLocation("minecraft:overworld", 0, 64, 0)).orElseThrow());
            assertEquals(left, manager.findContaining(new VillageLocation("minecraft:overworld", -1, 64, 0)).orElseThrow());
        }
    }

    @Test void coordinateArithmeticDoesNotWrapAtIntegerLimitsOrHugeRadii() {
        var manager = new VillageManager();
        var edge = village(1, "minecraft:overworld", Integer.MIN_VALUE, 0, 1);
        manager.register(edge);
        assertEquals(edge, manager.findContaining(new VillageLocation("minecraft:overworld", Integer.MIN_VALUE + 1, 0, 0)).orElseThrow());
        assertTrue(manager.findContaining(new VillageLocation("minecraft:overworld", Integer.MAX_VALUE, 0, 0)).isEmpty());
        var huge = village(2, "minecraft:the_end", 0, 0, Integer.MAX_VALUE);
        manager.register(huge);
        assertEquals(huge, manager.findContaining(new VillageLocation("minecraft:the_end", Integer.MAX_VALUE, 0, 0)).orElseThrow());
        assertTrue(manager.findContaining(new VillageLocation("minecraft:the_end", Integer.MAX_VALUE, 0, Integer.MAX_VALUE)).isEmpty());
    }

    @Test void stateChangesReturnCurrentSnapshotAndRejectedDuplicatesDoNotPolluteIndex() {
        var manager = new VillageManager();
        var village = village(1, "minecraft:overworld", 0, 0, 5);
        manager.register(village);
        assertThrows(IllegalArgumentException.class, () -> manager.register(village(1, "minecraft:overworld", 100, 100, 50)));
        assertThrows(IllegalArgumentException.class, () -> manager.register(village(2, "minecraft:overworld", 0, 0, 50)));
        assertTrue(manager.findContaining(new VillageLocation("minecraft:overworld", 100, 64, 100)).isEmpty());
        manager.changeState(village.id(), VillageState.DORMANT);
        assertEquals(VillageState.DORMANT, manager.findContaining(village.center()).orElseThrow().state());
        assertThrows(NullPointerException.class, () -> manager.findContaining(null));
    }

    @Test void indexAgreesWithIndependentFullScanAcrossDimensionsAndOverlaps() {
        var random = new Random(72111);
        var manager = new VillageManager();
        for (int i = 0; i < 200; i++) {
            manager.register(village(i + 1, "test:dimension_" + i % 3,
                    random.nextInt(20000) - 10000, random.nextInt(20000) - 10000, random.nextInt(2000) + 1));
        }
        for (int i = 0; i < 500; i++) {
            var point = new VillageLocation("test:dimension_" + i % 4,
                    random.nextInt(24000) - 12000, 0, random.nextInt(24000) - 12000);
            var expected = manager.villages().stream()
                    .filter(v -> v.center().dimension().equals(point.dimension()))
                    .filter(v -> Math.hypot((double) v.center().x() - point.x(), (double) v.center().z() - point.z()) <= v.radius())
                    .min(Comparator.<Village>comparingDouble(v -> Math.hypot((double) v.center().x() - point.x(),
                            (double) v.center().z() - point.z())).thenComparing(v -> v.id().value()));
            assertEquals(expected, manager.findContaining(point), "Query " + point);
        }
    }
}
