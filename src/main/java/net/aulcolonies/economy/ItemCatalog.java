package net.aulcolonies.economy;

/** Классификация предметов для типовых потребностей; реализацию даёт адаптер к реестрам игры. */
public interface ItemCatalog {
    boolean isFood(String itemId);

    boolean isWood(String itemId);
}
