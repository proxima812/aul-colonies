package net.aulcolonies.economy;

import java.util.List;
import java.util.Objects;
import java.util.TreeSet;

/**
 * Рецепт изготовления в чистой модели экономики: {@code outputCount} предметов {@code output} из входов. Вход — группа
 * взаимозаменяемых предметов (как ингредиент ванильного рецепта) и сколько их нужно на одно изготовление. Реальное
 * изготовление выполняет адаптер по настоящему рецепту игры; эта запись нужна для планирования. {@code station} — где
 * выполняется рецепт: от него зависит, какой профессии план отдаёт заказ (A27).
 */
public record Recipe(String id, String output, int outputCount, List<Ingredient> inputs, Station station) {
    /** Станок рецепта: верстак — ремесленник, печь — плавильщик. */
    public enum Station { CRAFTING, SMELTING }

    /** Рецепт верстака. */
    public Recipe(String id, String output, int outputCount, List<Ingredient> inputs) {
        this(id, output, outputCount, inputs, Station.CRAFTING);
    }

    /** {@code items} — ID подходящих предметов без повторов, по возрастанию; {@code count} — штук на одно изготовление. */
    public record Ingredient(List<String> items, int count) {
        public Ingredient {
            Objects.requireNonNull(items, "items");
            if (items.isEmpty()) throw new IllegalArgumentException("Ingredient must accept at least one item");
            if (count <= 0) throw new IllegalArgumentException("Ingredient count must be positive");
            items = List.copyOf(new TreeSet<>(items));
        }

        public boolean accepts(String itemId) { return items.contains(itemId); }
    }

    public Recipe {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(inputs, "inputs");
        Objects.requireNonNull(station, "station");
        if (id.isBlank() || output.isBlank()) throw new IllegalArgumentException("Recipe IDs must not be blank");
        if (outputCount <= 0) throw new IllegalArgumentException("Recipe output count must be positive");
        if (inputs.isEmpty()) throw new IllegalArgumentException("Recipe must have inputs");
        inputs = List.copyOf(inputs);
    }
}
