package net.aulcolonies.construction;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SiteCheckTest {
    // 3x2x2: нижний слой — камень, кроме воздуха в (2,0,1); верхний — воздух.
    private static final List<BlockTraits> TRAITS = List.of(BlockTraits.AIR, BlockTraits.of(PlacementStage.STRUCTURE, "minecraft:stone", 1));
    private static final Blueprint BLUEPRINT = new Blueprint("test:site", 3, 2, 2, List.of(BlockSpec.parse("air"), BlockSpec.parse("stone")),
            new byte[] {1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0});

    private static SiteCheck.SiteView flat(Map<Cell, SiteCheck.Ground> overrides) {
        return cell -> overrides.getOrDefault(cell, cell.y() < 0 ? SiteCheck.Ground.SOLID : SiteCheck.Ground.EMPTY);
    }

    @Test void flatGroundIsSuitable() {
        var report = SiteCheck.check(BLUEPRINT, BlueprintTransform.IDENTITY, TRAITS, flat(Map.of()), List.of());
        assertTrue(report.suitable());
        assertTrue(report.obstructions().isEmpty());
    }

    @Test void holeUnderPlacedBlockIsUnsupportedButHoleUnderAirIsNot() {
        var report = SiteCheck.check(BLUEPRINT, BlueprintTransform.IDENTITY, TRAITS,
                flat(Map.of(new Cell(0, -1, 0), SiteCheck.Ground.EMPTY, new Cell(2, -1, 1), SiteCheck.Ground.EMPTY)), List.of());
        assertFalse(report.suitable());
        assertEquals(List.of(new Cell(0, 0, 0)), report.unsupported());
    }

    @Test void obstaclesAreClearableButProtectedBlocksAndReservedAreasAreNot() {
        var obstacle = SiteCheck.check(BLUEPRINT, BlueprintTransform.IDENTITY, TRAITS,
                flat(Map.of(new Cell(1, 1, 1), SiteCheck.Ground.OBSTACLE, new Cell(0, 1, 0), SiteCheck.Ground.SOLID)), List.of());
        assertTrue(obstacle.suitable());
        assertEquals(2, obstacle.obstructions().size());

        var chest = SiteCheck.check(BLUEPRINT, BlueprintTransform.IDENTITY, TRAITS, flat(Map.of(new Cell(2, 1, 1), SiteCheck.Ground.PROTECTED)), List.of());
        assertFalse(chest.suitable());
        assertEquals(List.of(new Cell(2, 1, 1)), chest.protectedCells());

        var outside = new SiteCheck.Box(new Cell(3, 0, 0), new Cell(5, 5, 5));
        var touching = new SiteCheck.Box(new Cell(2, 1, 1), new Cell(9, 9, 9));
        var reserved = SiteCheck.check(BLUEPRINT, BlueprintTransform.IDENTITY, TRAITS, flat(Map.of()), List.of(outside, touching));
        assertEquals(List.of(touching), reserved.reservedOverlaps());
        assertFalse(reserved.suitable());
    }

    @Test void boundsAndSupportFollowTheTransform() {
        var transform = new BlueprintTransform(1, false);
        assertEquals(new SiteCheck.Box(new Cell(0, 0, 0), new Cell(1, 1, 2)), SiteCheck.bounds(BLUEPRINT, transform));
        // Воздух (2,0,1) после поворота оказывается в (0,0,2): дыра под ним допустима, под соседним камнем — нет.
        var report = SiteCheck.check(BLUEPRINT, transform, TRAITS,
                flat(Map.of(new Cell(0, -1, 2), SiteCheck.Ground.EMPTY, new Cell(1, -1, 2), SiteCheck.Ground.EMPTY)), List.of());
        assertEquals(List.of(new Cell(1, 0, 2)), report.unsupported());
    }
}
