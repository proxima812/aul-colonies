package net.aulcolonies.economy;

/** Классификация предметов для типовых потребностей; реализацию даёт адаптер к реестрам игры. */
public interface ItemCatalog {
    boolean isFood(String itemId);

    boolean isWood(String itemId);

    /** Входит ли предмет в тег предметов {@code tagId} (без {@code #}). Каталог без реестров тегов не знает. */
    default boolean inTag(String tagId, String itemId) { return false; }
}
