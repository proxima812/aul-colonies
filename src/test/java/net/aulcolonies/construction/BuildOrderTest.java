package net.aulcolonies.construction;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BuildOrderTest {
    // 0 — воздух, 1 — камень, 2 — факел (зависимый), 3 — нижняя половина двери (зависимая).
    private static final List<BlockTraits> TRAITS = List.of(BlockTraits.AIR,
            BlockTraits.of(PlacementStage.STRUCTURE, "minecraft:stone", 1),
            BlockTraits.of(PlacementStage.DEPENDENT, "minecraft:torch", 1),
            BlockTraits.of(PlacementStage.DEPENDENT, "minecraft:oak_door", 1));

    private static Blueprint blueprint() {
        var palette = List.of(BlockSpec.parse("air"), BlockSpec.parse("stone"), BlockSpec.parse("wall_torch"), BlockSpec.parse("oak_door"));
        // 2x3x1: y0 = [дверь, камень], y1 = [воздух, камень], y2 = [факел, камень]
        return new Blueprint("test:order", 2, 3, 1, palette, new byte[] {3, 1, 0, 1, 2, 1});
    }

    @Test void stagesRunClearThenStructureThenDependent() {
        var steps = BuildOrder.steps(blueprint(), BlueprintTransform.IDENTITY, TRAITS);
        assertEquals(6, steps.size());
        var stages = steps.stream().map(BuildOrder.Step::stage).toList();
        assertEquals(List.of(PlacementStage.CLEAR, PlacementStage.STRUCTURE, PlacementStage.STRUCTURE, PlacementStage.STRUCTURE,
                PlacementStage.DEPENDENT, PlacementStage.DEPENDENT), stages);
        // Несущие блоки идут снизу вверх; дверь на y=0 всё равно ждёт весь каркас, затем зависимые тоже снизу вверх.
        assertEquals(List.of(0, 1, 2), steps.subList(1, 4).stream().map(step -> step.target().y()).toList());
        assertEquals(3, steps.get(4).paletteIndex());
        assertEquals(2, steps.get(5).paletteIndex());
    }

    @Test void clearingGoesTopDown() {
        var palette = List.of(BlockSpec.parse("air"));
        var tower = new Blueprint("test:air", 1, 3, 1, palette, new byte[3]);
        var steps = BuildOrder.steps(tower, BlueprintTransform.IDENTITY, List.of(BlockTraits.AIR));
        assertEquals(List.of(2, 1, 0), steps.stream().map(step -> step.target().y()).toList());
    }

    @Test void stepsUseTransformedCoordinatesAndCoverEveryCellOnce() {
        var blueprint = blueprint();
        var transform = new BlueprintTransform(1, true);
        var steps = BuildOrder.steps(blueprint, transform, TRAITS);
        assertEquals(6, steps.stream().map(BuildOrder.Step::target).distinct().count());
        for (var step : steps) {
            assertTrue(step.target().x() < transform.sizeX(blueprint) && step.target().z() < transform.sizeZ(blueprint));
        }
        // Дверь (0,0,0): отражение → (1,0,0), поворот 90° → (sizeZ-1-0, 0, 1) = (0,0,1).
        assertEquals(new Cell(0, 0, 1), steps.stream().filter(step -> step.paletteIndex() == 3).findFirst().orElseThrow().target());
        assertThrows(IllegalArgumentException.class, () -> BuildOrder.steps(blueprint, transform, TRAITS.subList(0, 2)));
    }
}
