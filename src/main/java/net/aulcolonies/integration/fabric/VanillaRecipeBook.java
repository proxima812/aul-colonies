package net.aulcolonies.integration.fabric;

import net.aulcolonies.core.ModConstants;
import net.aulcolonies.economy.Recipe;
import net.aulcolonies.economy.RecipeBook;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.ShapelessRecipe;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.WeakHashMap;

/**
 * Книга рецептов по настоящим рецептам верстака сервера: формованным ({@link ShapedRecipe}) и бесформенным
 * ({@link ShapelessRecipe}). Одинаковые ингредиенты рецепта собираются в один вход {@link Recipe.Ingredient} с количеством.
 * <p>
 * Каждый рецепт проверяется пробным изготовлением: из подходящих предметов собирается вход той же формы, что потом
 * соберёт ремесленник, и рецепт попадает в книгу, только если {@code matches} его принимает, а {@code assemble} даёт
 * обычный предмет без собственных компонентов. Пропускаются особые рецепты ({@code isSpecial}: фейерверки, копирование
 * книг и карт, окраска брони), перекраска с переносом компонентов входа ({@code TransmuteRecipe}), рецепты с данными
 * результата (подозрительное рагу) и входы, которые нужно проверять по самому стеку (собственные ингредиенты Fabric с
 * {@code requiresTesting}): их нельзя честно планировать по ID предметов.
 * <p>
 * Указатель строится лениво и привязан к экземпляру {@link RecipeManager}: перезагрузка data-паков создаёт новый
 * экземпляр, и следующее обращение строит указатель заново. Серверный поток.
 */
public final class VanillaRecipeBook implements RecipeBook {
    /**
     * Рецепт книги: модель для планирования и рецепт игры с формой входа. {@code slots} — клетки сетки
     * {@code width × height} по строкам (пустой {@link Optional} — пустая клетка); {@code remainders} — остатки одного
     * пробного изготовления (пустые бутылки, вёдра), по ним оценивается место в инвентаре.
     */
    record Entry(Recipe recipe, RecipeHolder<CraftingRecipe> holder, int width, int height, List<Optional<Ingredient>> slots,
                 List<ItemStack> remainders) {}

    private record Index(Map<String, List<Recipe>> byOutput, Map<String, Entry> byId) {}

    /** Указатели по экземплярам менеджера рецептов; ключ слабый — указатель уходит вместе со старым экземпляром. */
    private static final Map<RecipeManager, Index> INDEXES = Collections.synchronizedMap(new WeakHashMap<>());

    private final MinecraftServer server;

    public VanillaRecipeBook(MinecraftServer server) {
        this.server = Objects.requireNonNull(server, "server");
    }

    @Override
    public List<Recipe> producing(String itemId) {
        return index().byOutput().getOrDefault(Objects.requireNonNull(itemId, "itemId"), List.of());
    }

    /** Рецепт книги по ID ({@code minecraft:spruce_planks}); пусто, если его нет или он пропущен. */
    Optional<Entry> find(String recipeId) {
        return Optional.ofNullable(index().byId().get(recipeId));
    }

    /** Рецепты книги, дающие предмет, по ID рецепта. */
    List<Entry> entries(String itemId) {
        var index = index();
        return index.byOutput().getOrDefault(itemId, List.of()).stream().map(recipe -> index.byId().get(recipe.id())).toList();
    }

    /** Число рецептов в книге (для диагностики и тестов). */
    public int size() { return index().byId().size(); }

    private Index index() {
        var manager = server.getRecipeManager();
        return INDEXES.computeIfAbsent(manager, ignored -> build(manager, server.overworld(), server.registryAccess()));
    }

    private static Index build(RecipeManager manager, Level level, HolderLookup.Provider registries) {
        var byOutput = new TreeMap<String, List<Recipe>>();
        var byId = new TreeMap<String, Entry>();
        int skipped = 0;
        for (var holder : manager.getAllOfType(RecipeType.CRAFTING)) {
            var entry = entry(holder, level, registries);
            if (entry.isEmpty()) { skipped++; continue; }
            var recipe = entry.get().recipe();
            byId.put(recipe.id(), entry.get());
            byOutput.computeIfAbsent(recipe.output(), ignored -> new ArrayList<>()).add(recipe);
        }
        var sorted = new TreeMap<String, List<Recipe>>();
        byOutput.forEach((item, recipes) -> sorted.put(item, recipes.stream().sorted(Comparator.comparing(Recipe::id)).toList()));
        ModConstants.LOGGER.info("[AUL Colonies] Recipe book: {} crafting recipes, {} skipped", byId.size(), skipped);
        return new Index(Collections.unmodifiableMap(sorted), Collections.unmodifiableMap(byId));
    }

    /**
     * Форма входа и пробное изготовление одного рецепта; пусто, если рецепт нельзя честно планировать.
     * {@code Ingredient#items} в 1.21.11 помечен устаревшим (для показа есть {@code display()}), но другого открытого
     * способа перечислить предметы входа нет. Список нужен только для планирования: при изготовлении каждую клетку
     * проверяет {@code Ingredient#test}, а весь вход — {@code matches} рецепта.
     */
    @SuppressWarnings("deprecation")
    private static Optional<Entry> entry(RecipeHolder<CraftingRecipe> holder, Level level, HolderLookup.Provider registries) {
        var recipe = holder.value();
        if (recipe.isSpecial()) return Optional.empty();
        int width;
        int height;
        List<Optional<Ingredient>> slots;
        if (recipe instanceof ShapedRecipe shaped) {
            width = shaped.getWidth();
            height = shaped.getHeight();
            slots = shaped.getIngredients();
        } else if (recipe instanceof ShapelessRecipe shapeless) {
            var placement = shapeless.placementInfo();
            if (placement.isImpossibleToPlace()) return Optional.empty();
            var ingredients = placement.ingredients();
            if (ingredients.isEmpty() || ingredients.size() > 9) return Optional.empty();
            // Бесформенный рецепт принимает входы в любых клетках: кладём их подряд в сетку шириной до трёх.
            width = Math.min(ingredients.size(), 3);
            height = (ingredients.size() + 2) / 3;
            slots = new ArrayList<>();
            for (var ingredient : ingredients) slots.add(Optional.of(ingredient));
            while (slots.size() < width * height) slots.add(Optional.empty());
        } else {
            return Optional.empty();
        }
        if (width <= 0 || height <= 0 || slots.size() != width * height) return Optional.empty();
        var groups = new LinkedHashMap<List<String>, Integer>();
        var sample = new ArrayList<ItemStack>(slots.size());
        for (var slot : slots) {
            if (slot.isEmpty()) { sample.add(ItemStack.EMPTY); continue; }
            var ingredient = slot.get();
            if (ingredient.requiresTesting()) return Optional.empty();
            var items = ingredient.items().map(item -> itemId(item.value())).distinct().sorted().toList();
            if (items.isEmpty()) return Optional.empty();
            groups.merge(items, 1, Integer::sum);
            sample.add(new ItemStack(ingredient.items().filter(item -> itemId(item.value()).equals(items.getFirst())).findFirst()
                    .orElseThrow()));
        }
        var input = CraftingInput.of(width, height, sample);
        if (!recipe.matches(input, level)) return Optional.empty();
        var result = recipe.assemble(input, registries);
        if (result.isEmpty() || !result.getComponentsPatch().isEmpty()) return Optional.empty();
        var remainders = new ArrayList<ItemStack>();
        for (var remainder : recipe.getRemainingItems(input)) if (!remainder.isEmpty()) remainders.add(remainder.copy());
        var inputs = new ArrayList<Recipe.Ingredient>();
        groups.forEach((items, count) -> inputs.add(new Recipe.Ingredient(items, count)));
        var model = new Recipe(holder.id().identifier().toString(), itemId(result.getItem()), result.getCount(), inputs);
        return Optional.of(new Entry(model, holder, width, height, List.copyOf(slots), List.copyOf(remainders)));
    }

    static String itemId(Item item) { return BuiltInRegistries.ITEM.getKey(item).toString(); }
}
