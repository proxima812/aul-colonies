package net.aulcolonies.construction;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class MaterialListTest {
    @Test void countsItemsSkipsFreeHalvesAndReportsUnobtainable() {
        var palette = List.of(BlockSpec.parse("air"), BlockSpec.parse("oak_planks"), BlockSpec.parse("oak_slab[type=double]"),
                BlockSpec.parse("oak_door[half=lower]"), BlockSpec.parse("oak_door[half=upper]"), BlockSpec.parse("fire"),
                BlockSpec.parse("oak_slab[type=bottom]"), BlockSpec.parse("gold_block"));
        var traits = List.of(BlockTraits.AIR,
                BlockTraits.of(PlacementStage.STRUCTURE, "minecraft:oak_planks", 1),
                BlockTraits.of(PlacementStage.STRUCTURE, "minecraft:oak_slab", 2),
                BlockTraits.of(PlacementStage.DEPENDENT, "minecraft:oak_door", 1),
                BlockTraits.free(PlacementStage.DEPENDENT),
                new BlockTraits(PlacementStage.DEPENDENT, null, 0, false),
                BlockTraits.of(PlacementStage.STRUCTURE, "minecraft:oak_slab", 1),
                BlockTraits.of(PlacementStage.STRUCTURE, "minecraft:gold_block", 1));
        // 8x1x1: воздух, 2 доски, двойная плита, дверь (низ+верх), огонь, одинарная плита; золото в палитре не используется.
        var blueprint = new Blueprint("test:materials", 8, 1, 1, palette, new byte[] {0, 1, 1, 2, 3, 4, 5, 6});
        var materials = MaterialList.of(blueprint, traits);
        assertEquals(Map.of("minecraft:oak_planks", 2, "minecraft:oak_slab", 3, "minecraft:oak_door", 1), materials.items());
        assertEquals(Set.of("minecraft:fire"), materials.unobtainable());
        assertEquals(6, materials.total());
    }

    @Test void traitsRejectInconsistentCost() {
        assertThrows(IllegalArgumentException.class, () -> new BlockTraits(PlacementStage.STRUCTURE, "minecraft:stone", 0, true));
        assertThrows(IllegalArgumentException.class, () -> new BlockTraits(PlacementStage.STRUCTURE, null, 1, true));
    }
}
