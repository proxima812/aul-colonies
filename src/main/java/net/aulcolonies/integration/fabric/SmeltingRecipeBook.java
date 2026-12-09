package net.aulcolonies.integration.fabric;

import net.aulcolonies.core.ModConstants;
import net.aulcolonies.economy.Recipe;
import net.aulcolonies.economy.RecipeBook;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.item.crafting.SmeltingRecipe;
import net.minecraft.world.level.block.entity.FuelValues;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.WeakHashMap;

/**
 * Книга рецептов печи (A27) по настоящим рецептам плавки сервера ({@link RecipeType#SMELTING}). План считает печь
 * партиями по {@link #BATCH} предметов: столько плавится на одном угле (1600 тиков горения при 200 тиках плавки), поэтому
 * у рецепта книги два входа — сырьё ×8 и топливо на партию. Для каждого рецепта игры в книге три варианта топлива: уголь
 * или древесный уголь ({@code /fuel/coal}, 1 на партию), брёвна ({@code /fuel/logs}) и доски ({@code /fuel/planks}) — по
 * времени горения сервера ({@link FuelValues}); план выбирает первый по ID вариант, входы которого есть на складе.
 *
 * <p>Пропускаются рецепты с другим временем плавки, входы, которые проверяются по самому стеку, и результаты с
 * собственными компонентами. Указатель строится лениво и привязан к экземпляру {@link RecipeManager}. Серверный поток.
 */
public final class SmeltingRecipeBook implements RecipeBook {
    /** Предметов в партии печи. */
    public static final int BATCH = 8;
    /** Тиков плавки одного предмета в обычной печи. */
    static final int COOK_TICKS = 200;

    /** Топливо партии: суффикс ID варианта, подходящие предметы и сколько их нужно на партию. */
    record Fuel(String suffix, List<String> items, int count) {}

    /**
     * Рецепт книги: модель для плана, рецепт игры, сырьё (по ID) и топливо партии. Выход модели — результат одной плавки,
     * умноженный на {@link #BATCH}.
     */
    record Entry(Recipe recipe, RecipeHolder<SmeltingRecipe> holder, List<String> inputs, Fuel fuel, int resultPerItem) {}

    private record Index(Map<String, List<Recipe>> byOutput, Map<String, Entry> byId) {}

    private static final Map<RecipeManager, Index> INDEXES = Collections.synchronizedMap(new WeakHashMap<>());

    private final MinecraftServer server;

    public SmeltingRecipeBook(MinecraftServer server) {
        this.server = Objects.requireNonNull(server, "server");
    }

    @Override
    public List<Recipe> producing(String itemId) {
        return index().byOutput().getOrDefault(Objects.requireNonNull(itemId, "itemId"), List.of());
    }

    /** Рецепт книги по ID ({@code minecraft:glass/fuel/coal}); пусто, если его нет. */
    Optional<Entry> find(String recipeId) { return Optional.ofNullable(index().byId().get(recipeId)); }

    public int size() { return index().byId().size(); }

    private Index index() {
        var manager = server.getRecipeManager();
        return INDEXES.computeIfAbsent(manager, ignored -> build(manager, server.fuelValues(), server.registryAccess()));
    }

    @SuppressWarnings("deprecation")
    private static Index build(RecipeManager manager, FuelValues fuels, HolderLookup.Provider registries) {
        var fuelOptions = new ArrayList<Fuel>();
        addFuel(fuelOptions, fuels, "coal", ItemTags.COALS);
        addFuel(fuelOptions, fuels, "logs", ItemTags.LOGS_THAT_BURN);
        addFuel(fuelOptions, fuels, "planks", ItemTags.PLANKS);
        var byOutput = new TreeMap<String, List<Recipe>>();
        var byId = new TreeMap<String, Entry>();
        int skipped = 0;
        for (var holder : manager.getAllOfType(RecipeType.SMELTING)) {
            var recipe = holder.value();
            var ingredient = recipe.input();
            if (recipe.cookingTime() != COOK_TICKS || ingredient.requiresTesting()) { skipped++; continue; }
            var inputs = ingredient.items().map(item -> itemId(item.value())).distinct().sorted().toList();
            if (inputs.isEmpty()) { skipped++; continue; }
            var sample = ingredient.items().filter(item -> itemId(item.value()).equals(inputs.getFirst())).findFirst().orElseThrow();
            var result = recipe.assemble(new SingleRecipeInput(new ItemStack(sample)), registries);
            if (result.isEmpty() || !result.getComponentsPatch().isEmpty()) { skipped++; continue; }
            String output = itemId(result.getItem());
            if (inputs.contains(output)) { skipped++; continue; }
            for (var fuel : fuelOptions) {
                String id = holder.id().identifier() + "/fuel/" + fuel.suffix();
                var model = new Recipe(id, output, result.getCount() * BATCH,
                        List.of(new Recipe.Ingredient(inputs, BATCH), new Recipe.Ingredient(fuel.items(), fuel.count())), Recipe.Station.SMELTING);
                byId.put(id, new Entry(model, holder, inputs, fuel, result.getCount()));
                byOutput.computeIfAbsent(output, ignored -> new ArrayList<>()).add(model);
            }
        }
        var sorted = new TreeMap<String, List<Recipe>>();
        byOutput.forEach((item, recipes) -> sorted.put(item, recipes.stream().sorted(Comparator.comparing(Recipe::id)).toList()));
        ModConstants.LOGGER.info("[AUL Colonies] Smelting book: {} furnace recipes, {} skipped, fuels {}", byId.size(), skipped,
                fuelOptions.stream().map(fuel -> fuel.suffix() + "×" + fuel.count()).toList());
        return new Index(Collections.unmodifiableMap(sorted), Collections.unmodifiableMap(byId));
    }

    /**
     * Вариант топлива: предметы тега с одинаковым временем горения (самым частым в теге) и сколько их нужно на партию:
     * {@code ceil(BATCH × COOK_TICKS / горение)}.
     */
    private static void addFuel(List<Fuel> options, FuelValues fuels, String suffix, TagKey<Item> tag) {
        var byDuration = new TreeMap<Integer, List<String>>();
        for (var holder : BuiltInRegistries.ITEM.getTagOrEmpty(tag)) {
            int duration = fuels.burnDuration(new ItemStack(holder.value()));
            if (duration > 0) byDuration.computeIfAbsent(duration, ignored -> new ArrayList<>()).add(itemId(holder.value()));
        }
        if (byDuration.isEmpty()) return;
        var best = byDuration.entrySet().stream().max(Comparator.comparingInt((Map.Entry<Integer, List<String>> entry) -> entry.getValue().size())
                .thenComparing(Map.Entry::getKey)).orElseThrow();
        int count = (int) Math.ceilDiv((long) BATCH * COOK_TICKS, (long) best.getKey());
        options.add(new Fuel(suffix, best.getValue().stream().sorted().toList(), count));
    }

    static String itemId(Item item) { return BuiltInRegistries.ITEM.getKey(item).toString(); }
}
