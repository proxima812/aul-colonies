package net.aulcolonies.construction;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class BuildProgressTest {
    // 0 — воздух, 1 — камень, 2 — нижняя половина двери, 3 — верхняя половина (бесплатна), 4 — двойная плита (2 предмета).
    private static final List<BlockTraits> TRAITS = List.of(BlockTraits.AIR,
            BlockTraits.of(PlacementStage.STRUCTURE, "minecraft:stone", 1),
            BlockTraits.of(PlacementStage.DEPENDENT, "minecraft:oak_door", 1),
            BlockTraits.free(PlacementStage.DEPENDENT),
            BlockTraits.of(PlacementStage.STRUCTURE, "minecraft:stone_slab", 2));

    private static List<BuildOrder.Step> steps() {
        var palette = List.of(BlockSpec.parse("air"), BlockSpec.parse("stone"), BlockSpec.parse("oak_door[half=lower]"),
                BlockSpec.parse("oak_door[half=upper]"), BlockSpec.parse("stone_slab[type=double]"));
        // 3x2x1: y0 = [дверь, камень, плита], y1 = [верх двери, камень, воздух]
        var blueprint = new Blueprint("test:progress", 3, 2, 1, palette, new byte[] {2, 1, 4, 3, 1, 0});
        return BuildOrder.steps(blueprint, BlueprintTransform.IDENTITY, TRAITS);
    }

    @Test void remainingMatchesMaterialListWhenNothingIsBuilt() {
        var steps = steps();
        assertEquals(Map.of("minecraft:stone", 2, "minecraft:oak_door", 1, "minecraft:stone_slab", 2),
                BuildProgress.remaining(steps, TRAITS, step -> false));
        assertEquals(0, BuildProgress.next(steps, 0, step -> false));
    }

    @Test void finishedCellsCostNothingAndAreSkipped() {
        var steps = steps();
        var built = Set.of(new Cell(1, 0, 0), new Cell(2, 0, 0), new Cell(2, 1, 0));
        var remaining = BuildProgress.remaining(steps, TRAITS, step -> built.contains(step.target()));
        assertEquals(Map.of("minecraft:stone", 1, "minecraft:oak_door", 1), remaining);
        int first = BuildProgress.next(steps, 0, step -> built.contains(step.target()));
        assertEquals(new Cell(1, 1, 0), steps.get(first).target(), "Next is the upper stone");
        assertEquals(3, BuildProgress.completed(steps, step -> built.contains(step.target())));
    }

    @Test void nextReturnsMinusOneWhenEverythingIsDone() {
        var steps = steps();
        assertEquals(-1, BuildProgress.next(steps, 0, step -> true));
        assertEquals(-1, BuildProgress.next(steps, steps.size(), step -> false));
        assertTrue(BuildProgress.remaining(steps, TRAITS, step -> true).isEmpty());
    }
}
