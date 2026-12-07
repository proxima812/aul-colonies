package net.aulcolonies.construction;

import org.junit.jupiter.api.Test;

import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.*;

class BlueprintTransformTest {
    private static final int SX = 4;
    private static final int SZ = 2;

    @Test void everyTransformIsABijectionInsideRotatedBounds() {
        for (boolean mirror : new boolean[] {false, true}) {
            for (int turns = 0; turns < 4; turns++) {
                var transform = new BlueprintTransform(turns, mirror);
                int outX = turns % 2 == 0 ? SX : SZ;
                int outZ = turns % 2 == 0 ? SZ : SX;
                var seen = new HashSet<Cell>();
                for (int x = 0; x < SX; x++) {
                    for (int z = 0; z < SZ; z++) {
                        var cell = transform.apply(new Cell(x, 3, z), SX, SZ);
                        assertEquals(3, cell.y());
                        assertTrue(cell.x() >= 0 && cell.x() < outX && cell.z() >= 0 && cell.z() < outZ, cell::toString);
                        assertTrue(seen.add(cell), "duplicate " + cell);
                    }
                }
            }
        }
    }

    @Test void clockwiseQuarterTurnMapsNorthWestCornerToNorthEastAndNorthToEast() {
        var quarter = new BlueprintTransform(1, false);
        assertEquals(new Cell(SZ - 1, 0, 0), quarter.apply(new Cell(0, 0, 0), SX, SZ));
        // Шаг на север (z-1) после поворота по часовой стрелке становится шагом на восток (x+1), как у Rotation.CLOCKWISE_90.
        var from = quarter.apply(new Cell(1, 0, 1), SX, SZ);
        var to = quarter.apply(new Cell(1, 0, 0), SX, SZ);
        assertEquals(new Cell(from.x() + 1, 0, from.z()), to);
    }

    @Test void fourQuarterTurnsAndDoubleMirrorReturnToOrigin() {
        var cell = new Cell(3, 1, 0);
        var current = cell;
        int sx = SX;
        int sz = SZ;
        var quarter = new BlueprintTransform(1, false);
        for (int i = 0; i < 4; i++) {
            current = quarter.apply(current, sx, sz);
            int swap = sx;
            sx = sz;
            sz = swap;
        }
        assertEquals(cell, current);
        var mirror = new BlueprintTransform(0, true);
        assertEquals(new Cell(0, 1, 0), mirror.apply(cell, SX, SZ));
        assertEquals(cell, mirror.apply(mirror.apply(cell, SX, SZ), SX, SZ));
        assertEquals(new BlueprintTransform(1, false), new BlueprintTransform(-3, false));
    }

    @Test void mirrorIsAppliedBeforeRotation() {
        var transform = new BlueprintTransform(1, true);
        // Отражение: (0,0) → (3,0); поворот: (3,0) → (SZ-1-0, 3) = (1,3).
        assertEquals(new Cell(1, 0, 3), transform.apply(new Cell(0, 0, 0), SX, SZ));
    }
}
