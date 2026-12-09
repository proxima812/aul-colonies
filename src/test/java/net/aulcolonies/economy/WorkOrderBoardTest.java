package net.aulcolonies.economy;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.village.VillageId;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class WorkOrderBoardTest {
    private static final VillageId VILLAGE = new VillageId(UUID.fromString("00000000-0000-0000-0000-000000000001"));
    private static final VillageId OTHER = new VillageId(UUID.fromString("00000000-0000-0000-0000-000000000002"));

    private static WorkOrder order(String id, Profession profession, int priority) {
        return new WorkOrder(id, profession, ItemSpec.item("minecraft:spruce_log"), 8, priority, "", "test");
    }

    @Test void ordersAreSortedByPriorityThenIdAndFilteredByProfession() {
        var board = new WorkOrderBoard();
        board.publish(VILLAGE, "plan", List.of(order("b", Profession.LUMBERJACK, 100), order("a", Profession.LUMBERJACK, 100),
                order("c", Profession.LUMBERJACK, 300), order("d", Profession.FARMER, 500)));
        assertEquals(List.of("c", "a", "b"), board.orders(VILLAGE, Profession.LUMBERJACK).stream().map(WorkOrder::id).toList());
        assertEquals(List.of("d", "c", "a", "b"), board.orders(VILLAGE).stream().map(WorkOrder::id).toList());
        assertTrue(board.orders(OTHER, Profession.LUMBERJACK).isEmpty());
    }

    @Test void publishReplacesOnlyTheSameSource() {
        var board = new WorkOrderBoard();
        board.publish(VILLAGE, "plan", List.of(order("a", Profession.LUMBERJACK, 1)));
        board.publish(VILLAGE, "manual", List.of(order("m", Profession.LUMBERJACK, 2)));
        board.publish(VILLAGE, "plan", List.of(order("b", Profession.LUMBERJACK, 3)));
        assertEquals(List.of("b", "m"), board.orders(VILLAGE).stream().map(WorkOrder::id).toList());
    }

    @Test void emptyPublicationMakesTheVillageManaged() {
        var board = new WorkOrderBoard();
        assertFalse(board.managed(VILLAGE));
        board.publish(VILLAGE, "plan", List.of());
        assertTrue(board.managed(VILLAGE));
        assertTrue(board.orders(VILLAGE).isEmpty());
        board.clear(VILLAGE);
        assertFalse(board.managed(VILLAGE));
        assertFalse(WorkOrderSource.EMPTY.managed(VILLAGE));
    }

    @Test void rejectsDuplicateIdsAcrossSources() {
        var board = new WorkOrderBoard();
        board.publish(VILLAGE, "plan", List.of(order("a", Profession.LUMBERJACK, 1)));
        assertThrows(IllegalArgumentException.class, () -> board.publish(VILLAGE, "manual", List.of(order("a", Profession.FARMER, 1))));
        assertThrows(IllegalArgumentException.class, () -> board.publish(VILLAGE, "plan",
                List.of(order("x", Profession.FARMER, 1), order("x", Profession.FARMER, 2))));
        board.publish(OTHER, "manual", List.of(order("a", Profession.FARMER, 1)));
        assertEquals(1, board.orders(OTHER).size());
    }

    @Test void workOrderValidation() {
        assertThrows(IllegalArgumentException.class, () -> new WorkOrder(" ", Profession.FARMER, ItemSpec.item("minecraft:wheat"), 1, 1, "", ""));
        assertThrows(IllegalArgumentException.class, () -> new WorkOrder("a", Profession.FARMER, ItemSpec.item("minecraft:wheat"), 0, 1, "", ""));
    }

    /**
     * Номер публикации заявления (A25): повторная публикация того же заказа и смена приоритета его не меняют, новое
     * количество — новое заявление; публикации других источников и поселений растят только номер доски.
     */
    @Test void declarationKeepsItsRevisionUntilTheOrderChanges() {
        var board = new WorkOrderBoard();
        assertEquals(0, board.revision());
        var planks = craft(76, 100, "для task:build:a");
        board.publish(VILLAGE, "plan", List.of(planks));
        assertEquals(1, board.revision());
        assertEquals(1, board.declaredAt(VILLAGE, "plan/craft/minecraft:oak_planks"));
        board.publish(VILLAGE, "plan", List.of(planks));
        board.publish(VILLAGE, "plan", List.of(craft(76, 900, "для task:build:a")));
        assertEquals(3, board.revision());
        assertEquals(1, board.declaredAt(VILLAGE, "plan/craft/minecraft:oak_planks"), "Same declaration, new priority");
        board.publish(VILLAGE, "plan", List.of(craft(60, 900, "для task:build:a")));
        assertEquals(4, board.declaredAt(VILLAGE, "plan/craft/minecraft:oak_planks"), "New count is a new declaration");
        board.publish(VILLAGE, "manual", List.of(order("m", Profession.LUMBERJACK, 1)));
        board.publish(OTHER, "plan", List.of(planks));
        assertEquals(6, board.revision());
        assertEquals(4, board.declaredAt(VILLAGE, "plan/craft/minecraft:oak_planks"));
        assertEquals(5, board.declaredAt(VILLAGE, "m"));
        assertEquals(6, board.declaredAt(OTHER, "plan/craft/minecraft:oak_planks"));
        board.publish(VILLAGE, "plan", List.of());
        assertEquals(0, board.declaredAt(VILLAGE, "plan/craft/minecraft:oak_planks"), "A removed order is forgotten");
        board.publish(VILLAGE, "plan", List.of(planks));
        assertEquals(8, board.declaredAt(VILLAGE, "plan/craft/minecraft:oak_planks"), "A returning order is a new declaration");
        board.clear(VILLAGE);
        assertEquals(0, board.declaredAt(VILLAGE, "m"));
        assertEquals(8, board.revision(), "Clearing a village does not rewind the board");
        assertEquals(0, WorkOrderSource.EMPTY.revision());
        assertEquals(0, WorkOrderSource.EMPTY.declaredAt(VILLAGE, "m"));
        assertTrue(planks.sameDeclaration(craft(76, 5, "для task:build:a")));
        assertFalse(planks.sameDeclaration(craft(76, 100, "для task:build:b")));
        assertFalse(planks.sameDeclaration(null));
    }

    private static WorkOrder craft(long count, int priority, String reason) {
        return new WorkOrder("plan/craft/minecraft:oak_planks", Profession.CRAFTER, ItemSpec.item("minecraft:oak_planks"), count, priority,
                "minecraft:oak_planks", reason);
    }

    /** A30: отметка «не добыть» действует игровой день и только в своём поселении. */
    @Test void unavailableMarksExpireAfterADay() {
        var board = new WorkOrderBoard();
        board.unavailable(VILLAGE, ItemSpec.item("minecraft:sand"), "в карьере нет", 100);
        assertEquals(java.util.Map.of("minecraft:sand", "в карьере нет"), board.unavailable(VILLAGE, 100 + WorkOrderBoard.UNAVAILABLE_TICKS - 1));
        assertTrue(board.unavailable(VILLAGE, 100 + WorkOrderBoard.UNAVAILABLE_TICKS).isEmpty());
        assertTrue(board.unavailable(OTHER, 0).isEmpty());
        assertTrue(WorkOrderSource.EMPTY.managed(VILLAGE) == false);
    }

    @Test void recipeNormalizesIngredients() {
        var ingredient = new Recipe.Ingredient(List.of("minecraft:spruce_log", "minecraft:spruce_wood", "minecraft:spruce_log"), 1);
        assertEquals(List.of("minecraft:spruce_log", "minecraft:spruce_wood"), ingredient.items());
        assertTrue(ingredient.accepts("minecraft:spruce_wood"));
        assertThrows(IllegalArgumentException.class, () -> new Recipe("r", "minecraft:spruce_planks", 4, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new Recipe.Ingredient(List.of(), 1));
        assertTrue(RecipeBook.EMPTY.producing("minecraft:spruce_planks").isEmpty());
    }
}
