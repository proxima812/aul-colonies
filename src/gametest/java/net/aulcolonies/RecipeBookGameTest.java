package net.aulcolonies;

import net.aulcolonies.economy.Recipe;
import net.aulcolonies.integration.fabric.VanillaRecipeBook;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;

import java.util.List;

/**
 * Книга рецептов по настоящим рецептам верстака сервера: формованные и бесформенные рецепты, группы одинаковых
 * ингредиентов с количеством, порядок по ID, пропуск рецептов, которые нельзя честно планировать.
 */
public final class RecipeBookGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final String SPRUCE_PLANKS = "minecraft:spruce_planks";

    @GameTest(structure = ARENA, maxTicks = 20)
    public void recipeBookReadsServerCraftingRecipes(GameTestHelper helper) {
        var server = helper.getLevel().getServer();
        var book = new VanillaRecipeBook(server);
        helper.assertTrue(book.size() > 500, "Crafting recipes must be indexed: " + book.size());
        var oak = only(helper, book, "minecraft:oak_planks");
        helper.assertTrue(oak.id().equals("minecraft:oak_planks") && oak.outputCount() == 4 && oak.inputs().equals(List.of(
                new Recipe.Ingredient(List.of("minecraft:oak_log", "minecraft:oak_wood", "minecraft:stripped_oak_log",
                        "minecraft:stripped_oak_wood"), 1))), "Oak planks from #oak_logs: " + oak);
        var slab = only(helper, book, "minecraft:spruce_slab");
        helper.assertTrue(slab.outputCount() == 6 && slab.inputs().equals(List.of(new Recipe.Ingredient(List.of(SPRUCE_PLANKS), 3))),
                "Shaped row of three planks: " + slab);
        var door = only(helper, book, "minecraft:oak_door");
        helper.assertTrue(door.outputCount() == 3 && door.inputs().equals(List.of(new Recipe.Ingredient(List.of("minecraft:oak_planks"), 6))),
                "Door 2x3: " + door);
        var torch = only(helper, book, "minecraft:torch");
        helper.assertTrue(torch.outputCount() == 4 && torch.inputs().equals(List.of(
                new Recipe.Ingredient(List.of("minecraft:charcoal", "minecraft:coal"), 1),
                new Recipe.Ingredient(List.of("minecraft:stick"), 1))), "Torch from coal or charcoal: " + torch);
        var table = only(helper, book, "minecraft:crafting_table");
        helper.assertTrue(table.outputCount() == 1 && table.inputs().size() == 1 && table.inputs().getFirst().count() == 4
                && table.inputs().getFirst().accepts("minecraft:oak_planks") && table.inputs().getFirst().accepts(SPRUCE_PLANKS)
                && table.inputs().getFirst().items().size() >= 10, "Crafting table from #planks: " + table);
        var beds = book.producing("minecraft:white_bed");
        helper.assertTrue(beds.stream().map(Recipe::id).toList().equals(List.of("minecraft:dye_white_bed", "minecraft:white_bed")),
                "White bed recipes by ID: " + beds);
        var bed = beds.get(1);
        helper.assertTrue(bed.outputCount() == 1 && bed.inputs().size() == 2
                && bed.inputs().get(0).equals(new Recipe.Ingredient(List.of("minecraft:white_wool"), 3))
                && bed.inputs().get(1).count() == 3 && bed.inputs().get(1).accepts("minecraft:oak_planks"), "White bed: " + bed);
        helper.assertTrue(book.producing("minecraft:sugar").stream().map(Recipe::id).toList()
                .equals(List.of("minecraft:sugar_from_honey_bottle", "minecraft:sugar_from_sugar_cane")), "Sugar recipes by ID");
        // Особые рецепты, перекраска с переносом компонентов и результат с данными не планируются. У ракеты остаётся только
        // обычный бесформенный рецепт firework_rocket_simple, особый firework_rocket (заряды звёздами) пропущен.
        helper.assertTrue(book.producing("minecraft:firework_rocket").stream().map(Recipe::id).toList()
                .equals(List.of("minecraft:firework_rocket_simple")), "Only the plain rocket recipe: " + book.producing("minecraft:firework_rocket"));
        for (var skipped : List.of("minecraft:firework_star", "minecraft:red_shulker_box", "minecraft:suspicious_stew")) {
            helper.assertTrue(book.producing(skipped).isEmpty(), "Must be skipped: " + skipped + " -> " + book.producing(skipped));
        }
        // Указатель привязан к экземпляру менеджера рецептов и общий для всех книг сервера.
        helper.assertTrue(new VanillaRecipeBook(server).producing("minecraft:torch") == book.producing("minecraft:torch"),
                "Index must be cached per recipe manager");
        helper.succeed();
    }

    private static Recipe only(GameTestHelper helper, VanillaRecipeBook book, String item) {
        var recipes = book.producing(item);
        helper.assertTrue(recipes.size() == 1, "Exactly one recipe for " + item + ": " + recipes);
        return recipes.getFirst();
    }
}
