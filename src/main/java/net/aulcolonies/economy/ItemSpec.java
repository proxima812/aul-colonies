package net.aulcolonies.economy;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Сериализуемый выбор предметов для запросов и заказов: точный ID ({@code minecraft:oak_log}), тег предметов
 * ({@code #minecraft:logs}) или категория каталога ({@code @food}, {@code @wood}). Строковая форма {@link #key()}
 * стабильна: годится для сохранения и для ID запросов. Принадлежность предмета тегу и категории проверяет
 * {@link ItemCatalog}, поэтому сама запись не зависит от реестров игры.
 */
public record ItemSpec(Kind kind, String id) implements Comparable<ItemSpec> {
    public enum Kind { ITEM, TAG, CATEGORY }

    /** Категория «еда»: {@link ItemCatalog#isFood}. */
    public static final String FOOD = "food";
    /** Категория «древесина»: {@link ItemCatalog#isWood}. */
    public static final String WOOD = "wood";

    private static final Pattern ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");

    public ItemSpec {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(id, "id");
        if (kind == Kind.CATEGORY) {
            if (!FOOD.equals(id) && !WOOD.equals(id)) throw new IllegalArgumentException("Unknown item category: " + id);
        } else if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Invalid item or tag ID: " + id);
        }
    }

    public static ItemSpec item(String id) { return new ItemSpec(Kind.ITEM, id); }

    public static ItemSpec tag(String id) { return new ItemSpec(Kind.TAG, id); }

    public static ItemSpec category(String name) { return new ItemSpec(Kind.CATEGORY, name); }

    /** Обратная операция к {@link #key()}: {@code #} — тег, {@code @} — категория, иначе точный ID. */
    public static ItemSpec parse(String key) {
        Objects.requireNonNull(key, "key");
        if (key.startsWith("#")) return tag(key.substring(1));
        if (key.startsWith("@")) return category(key.substring(1));
        return item(key);
    }

    public String key() {
        return switch (kind) {
            case ITEM -> id;
            case TAG -> "#" + id;
            case CATEGORY -> "@" + id;
        };
    }

    /** Точный предмет: такой выбор можно изготовить по рецепту или поставить блоком. */
    public boolean exact() { return kind == Kind.ITEM; }

    public boolean matches(String itemId, ItemCatalog catalog) {
        Objects.requireNonNull(itemId, "itemId");
        Objects.requireNonNull(catalog, "catalog");
        return switch (kind) {
            case ITEM -> id.equals(itemId);
            case TAG -> catalog.inTag(id, itemId);
            case CATEGORY -> FOOD.equals(id) ? catalog.isFood(itemId) : catalog.isWood(itemId);
        };
    }

    @Override public int compareTo(ItemSpec other) { return key().compareTo(other.key()); }

    @Override public String toString() { return key(); }
}
