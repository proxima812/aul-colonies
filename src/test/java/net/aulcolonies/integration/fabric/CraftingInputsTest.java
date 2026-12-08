package net.aulcolonies.integration.fabric;

import net.aulcolonies.economy.Recipe;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Выбор предметов под входы рецепта и раскладка по сетке — без Minecraft. */
class CraftingInputsTest {
    private static final String LOG = "minecraft:spruce_log";
    private static final String WOOD = "minecraft:spruce_wood";
    private static final String COAL = "minecraft:coal";
    private static final String CHARCOAL = "minecraft:charcoal";
    private static final String STICK = "minecraft:stick";
    private static final String OAK = "minecraft:oak_planks";
    private static final String SPRUCE = "minecraft:spruce_planks";

    private static final List<Recipe.Ingredient> PLANKS = List.of(new Recipe.Ingredient(List.of(LOG, WOOD), 1));
    private static final List<Recipe.Ingredient> TORCH = List.of(new Recipe.Ingredient(List.of(COAL, CHARCOAL), 1),
            new Recipe.Ingredient(List.of(STICK), 1));

    @Test void allocatesExactItemsForAllCrafts() {
        var taken = CraftingInputs.allocate(PLANKS, 5, Map.of(LOG, 10L, WOOD, 2L)).orElseThrow();
        assertEquals(Map.of(LOG, 5L), taken, "Items of one group are taken in ID order");
        assertEquals(Map.of(LOG, 3L, WOOD, 2L), CraftingInputs.allocate(PLANKS, 5, Map.of(LOG, 3L, WOOD, 2L)).orElseThrow(),
                "Mixed items of one group are allowed");
        assertTrue(CraftingInputs.allocate(PLANKS, 6, Map.of(LOG, 3L, WOOD, 2L)).isEmpty(), "Not enough stock");
        assertEquals(Map.of(), CraftingInputs.allocate(PLANKS, 0, Map.of()).orElseThrow());
    }

    @Test void torchesTakeCoalOrCharcoalAndSticks() {
        var taken = CraftingInputs.allocate(TORCH, 2, Map.of(COAL, 1L, CHARCOAL, 1L, STICK, 5L)).orElseThrow();
        assertEquals(Map.of(CHARCOAL, 1L, COAL, 1L, STICK, 2L), taken);
        assertEquals(2, CraftingInputs.maxCrafts(TORCH, 64, Map.of(COAL, 1L, CHARCOAL, 1L, STICK, 5L)));
        assertEquals(1, CraftingInputs.maxCrafts(TORCH, 64, Map.of(COAL, 4L, STICK, 1L)), "Sticks limit the crafts");
        assertEquals(0, CraftingInputs.maxCrafts(TORCH, 64, Map.of(STICK, 4L)));
        assertEquals(3, CraftingInputs.maxCrafts(TORCH, 3, Map.of(COAL, 9L, STICK, 9L)), "Limit caps the crafts");
    }

    @Test void overlappingGroupsServeTheNarrowerGroupFirst() {
        // Вход «любые доски» и вход «только дубовые»: дубовые не должны уйти в общий вход.
        var inputs = List.of(new Recipe.Ingredient(List.of(OAK, SPRUCE), 2), new Recipe.Ingredient(List.of(OAK), 2));
        assertEquals(Map.of(OAK, 2L, SPRUCE, 2L), CraftingInputs.allocate(inputs, 1, Map.of(OAK, 2L, SPRUCE, 2L)).orElseThrow());
        assertTrue(CraftingInputs.allocate(inputs, 1, Map.of(OAK, 1L, SPRUCE, 3L)).isEmpty());
        assertEquals(1, CraftingInputs.maxCrafts(inputs, 8, Map.of(OAK, 3L, SPRUCE, 5L)));
    }

    @Test void negativeStockCountsAsNothing() {
        assertEquals(0, CraftingInputs.maxCrafts(PLANKS, 4, Map.of(LOG, -3L)));
        assertThrows(IllegalArgumentException.class, () -> CraftingInputs.allocate(PLANKS, -1, Map.of()));
    }

    @Test void arrangesShapedGridWithEmptyCells() {
        // Факел: уголь над палкой, сетка 1×2.
        var cells = List.of(List.of(CHARCOAL, COAL), List.of(STICK));
        assertEquals(List.of(COAL, STICK), CraftingInputs.arrange(cells, Map.of(COAL, 1, STICK, 1)).orElseThrow());
        assertEquals(List.of(CHARCOAL, STICK), CraftingInputs.arrange(cells, Map.of(CHARCOAL, 1, COAL, 1, STICK, 1)).orElseThrow(),
                "Preferred order of the cell is kept");
        assertTrue(CraftingInputs.arrange(cells, Map.of(COAL, 1)).isEmpty(), "No stick");
        // Плиты: три клетки в ряд; дверь: 2×3 — шесть досок.
        var slab = List.of(List.of(SPRUCE), List.of(SPRUCE), List.of(SPRUCE));
        assertEquals(List.of(SPRUCE, SPRUCE, SPRUCE), CraftingInputs.arrange(slab, Map.of(SPRUCE, 6)).orElseThrow());
        assertTrue(CraftingInputs.arrange(slab, Map.of(SPRUCE, 2)).isEmpty(), "Two planks are not a slab");
        var withGap = List.of(List.of(OAK), List.<String>of(), List.of(OAK));
        assertEquals(Arrays.asList(OAK, null, OAK), CraftingInputs.arrange(withGap, Map.of(OAK, 2)).orElseThrow());
    }

    @Test void arrangementRearrangesOverlappingCells() {
        // Жадный выбор по порядку дал бы первой клетке дубовую доску и оставил вторую без пары; паросочетание перекладывает.
        var cells = List.of(List.of(OAK, SPRUCE), List.of(OAK));
        assertEquals(List.of(SPRUCE, OAK), CraftingInputs.arrange(cells, Map.of(OAK, 1, SPRUCE, 1)).orElseThrow());
        var crossed = List.of(List.of(OAK, SPRUCE), List.of(OAK, STICK));
        assertEquals(List.of(SPRUCE, OAK), CraftingInputs.arrange(crossed, Map.of(OAK, 1, SPRUCE, 1)).orElseThrow());
        assertTrue(CraftingInputs.arrange(List.of(List.of(OAK), List.of(OAK)), Map.of(OAK, 1, SPRUCE, 5)).isEmpty());
    }
}
