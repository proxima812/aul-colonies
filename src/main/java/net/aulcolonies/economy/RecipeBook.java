package net.aulcolonies.economy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Рецепты, которые поселение умеет выполнять. Адаптер к рецептам сервера — в интеграционном слое. */
public interface RecipeBook {
    /** Книга без рецептов: изготовление недоступно. */
    RecipeBook EMPTY = itemId -> List.of();

    /** Рецепты, дающие предмет, в детерминированном порядке (по ID рецепта); пусто, если таких нет. */
    List<Recipe> producing(String itemId);

    /** Только рецепты станка {@code station}: например, без печи поселению доступен лишь верстак (A31). */
    static RecipeBook only(RecipeBook book, Recipe.Station station) {
        return itemId -> book.producing(itemId).stream().filter(recipe -> recipe.station() == station).toList();
    }

    /** Рецепты нескольких книг (верстак и печь) одной книгой: по ID рецепта, повторы ID отбрасываются. */
    static RecipeBook union(RecipeBook... books) {
        var parts = List.of(books);
        return itemId -> {
            var result = new ArrayList<Recipe>();
            var ids = new java.util.HashSet<String>();
            for (var book : parts) for (var recipe : book.producing(itemId)) if (ids.add(recipe.id())) result.add(recipe);
            result.sort(Comparator.comparing(Recipe::id));
            return List.copyOf(result);
        };
    }
}
