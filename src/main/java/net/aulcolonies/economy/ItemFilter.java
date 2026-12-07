package net.aulcolonies.economy;

import java.util.Objects;
import java.util.function.Predicate;

/** Какие предметы закрывают потребность. Идентификаторы — строки вида {@code minecraft:oak_log}. */
public interface ItemFilter {
    String label();

    boolean test(String itemId);

    static ItemFilter exact(String itemId) {
        Objects.requireNonNull(itemId, "itemId");
        return of(itemId, itemId::equals);
    }

    static ItemFilter of(String label, Predicate<String> predicate) {
        Objects.requireNonNull(label, "label");
        Objects.requireNonNull(predicate, "predicate");
        return new ItemFilter() {
            @Override public String label() { return label; }
            @Override public boolean test(String itemId) { return predicate.test(itemId); }
            @Override public String toString() { return label; }
        };
    }
}
