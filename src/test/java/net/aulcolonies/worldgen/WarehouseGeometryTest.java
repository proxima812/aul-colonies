package net.aulcolonies.worldgen;

import org.junit.jupiter.api.Test;

import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.*;

class WarehouseGeometryTest {
    @Test void allRotationsHaveExactlyFourDistinctReciprocalPairsAndClearFronts() {
        for (int turns = 0; turns < 4; turns++) {
            var chests = WarehouseGeometry.chests(turns);
            assertEquals(8, chests.size());
            assertEquals(8, new HashSet<>(chests.stream().map(WarehouseGeometry.Chest::cell).toList()).size());
            assertEquals(4, chests.stream().map(WarehouseGeometry.Chest::pair).distinct().count());
            for (var chest : chests) {
                var other = chests.stream().filter(candidate -> candidate.cell().equals(chest.partner())).findFirst().orElseThrow();
                assertEquals(chest.cell(), other.partner());
                assertEquals(chest.pair(), other.pair());
                assertEquals(chest.facing(), other.facing());
                assertNotEquals(chest.left(), other.left());
                var front = chest.cell().offset(chest.facing().dx, 0, chest.facing().dz);
                assertTrue(chests.stream().noneMatch(candidate -> candidate.cell().equals(front)));
                assertTrue(front.x() > 0 && front.x() < 6 && front.z() > 0 && front.z() < 6);
            }
        }
    }

    @Test void rotationsPreserveDistancesAndReturnToOriginalCellAfterFourTurns() {
        var door = new WarehouseGeometry.Cell(3, 1, 0);
        var porch = new WarehouseGeometry.Cell(3, 0, -1);
        for (int turns = -4; turns <= 8; turns++) {
            var rotatedDoor = WarehouseGeometry.rotate(door, turns);
            var rotatedPorch = WarehouseGeometry.rotate(porch, turns);
            assertEquals(1, Math.abs(rotatedDoor.x() - rotatedPorch.x()) + Math.abs(rotatedDoor.z() - rotatedPorch.z()));
            assertEquals(door, WarehouseGeometry.rotate(rotatedDoor, -turns));
        }
    }
}
