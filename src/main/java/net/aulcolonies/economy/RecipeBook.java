package net.aulcolonies.economy;

import java.util.List;

/** Рецепты, которые поселение умеет выполнять. Адаптер к рецептам сервера — в интеграционном слое. */
public interface RecipeBook {
    /** Книга без рецептов: изготовление недоступно. */
    RecipeBook EMPTY = itemId -> List.of();

    /** Рецепты, дающие предмет, в детерминированном порядке (по ID рецепта); пусто, если таких нет. */
    List<Recipe> producing(String itemId);
}
