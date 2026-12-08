package net.aulcolonies.economy;

import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

/**
 * Приоритеты категорий потребностей одного поселения, от {@link #MIN} до {@link #MAX}: больше — раньше. Задаёт
 * приоритет запросов категории и заказов работ, выросших из них. Значения по умолчанию — {@link NeedPolicy}.
 */
public record PriorityTable(Map<NeedKind, Integer> values) {
    public static final int MIN = 0;
    public static final int MAX = 1000;
    public static final PriorityTable DEFAULTS = new PriorityTable(Map.of(
            NeedKind.FOOD, NeedPolicy.FOOD_PRIORITY,
            NeedKind.WOOD, NeedPolicy.WOOD_PRIORITY,
            NeedKind.CONSTRUCTION, NeedPolicy.CONSTRUCTION_PRIORITY));

    public PriorityTable {
        Objects.requireNonNull(values, "values");
        var copy = new EnumMap<NeedKind, Integer>(NeedKind.class);
        for (var kind : NeedKind.values()) {
            var value = values.get(kind);
            if (value == null) throw new IllegalArgumentException("Missing priority for " + kind);
            copy.put(kind, requireValid(value));
        }
        values = java.util.Collections.unmodifiableMap(copy);
    }

    public static int requireValid(int value) {
        if (value < MIN || value > MAX) throw new IllegalArgumentException("Priority must be between " + MIN + " and " + MAX);
        return value;
    }

    public int priority(NeedKind kind) { return values.get(Objects.requireNonNull(kind, "kind")); }

    public PriorityTable with(NeedKind kind, int value) {
        var copy = new EnumMap<>(values);
        copy.put(Objects.requireNonNull(kind, "kind"), requireValid(value));
        return new PriorityTable(copy);
    }
}
