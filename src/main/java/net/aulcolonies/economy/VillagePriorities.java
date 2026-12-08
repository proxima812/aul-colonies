package net.aulcolonies.economy;

import net.aulcolonies.village.VillageId;

import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Приоритеты категорий по поселениям. Хранит только отличия от {@link PriorityTable#DEFAULTS}, поэтому смена значений
 * по умолчанию в новой версии мода затрагивает все поселения без явных настроек. {@code onChange} вызывается только при
 * фактическом изменении. Серверный поток.
 */
public final class VillagePriorities {
    private final Map<UUID, EnumMap<NeedKind, Integer>> overrides = new TreeMap<>();
    private final Runnable onChange;

    /** Только в памяти сессии (тесты, защитный режим). */
    public VillagePriorities() { this(() -> {}); }

    public VillagePriorities(Runnable onChange) { this.onChange = Objects.requireNonNull(onChange, "onChange"); }

    public PriorityTable table(VillageId village) {
        var own = overrides.get(Objects.requireNonNull(village, "village").value());
        if (own == null) return PriorityTable.DEFAULTS;
        var table = PriorityTable.DEFAULTS;
        for (var entry : own.entrySet()) table = table.with(entry.getKey(), entry.getValue());
        return table;
    }

    /** Значение, равное значению по умолчанию, снимает переопределение. Возвращает {@code true}, если что-то изменилось. */
    public boolean set(VillageId village, NeedKind kind, int value) {
        Objects.requireNonNull(village, "village");
        Objects.requireNonNull(kind, "kind");
        PriorityTable.requireValid(value);
        if (table(village).priority(kind) == value) return false;
        var own = overrides.computeIfAbsent(village.value(), ignored -> new EnumMap<>(NeedKind.class));
        if (PriorityTable.DEFAULTS.priority(kind) == value) own.remove(kind);
        else own.put(kind, value);
        if (own.isEmpty()) overrides.remove(village.value());
        onChange.run();
        return true;
    }

    /** Сбрасывает все переопределения поселения. */
    public boolean reset(VillageId village) {
        boolean changed = overrides.remove(Objects.requireNonNull(village, "village").value()) != null;
        if (changed) onChange.run();
        return changed;
    }

    /** Переопределения по UUID поселения, по возрастанию UUID; для записи в сохранение. */
    public Map<UUID, Map<NeedKind, Integer>> overrides() {
        var result = new TreeMap<UUID, Map<NeedKind, Integer>>();
        overrides.forEach((village, values) -> result.put(village, Map.copyOf(values)));
        return result;
    }

    /** Загрузка из сохранения без вызова {@code onChange}; значения по умолчанию в сохранении не хранятся. */
    public void restore(UUID village, Map<NeedKind, Integer> values) {
        Objects.requireNonNull(village, "village");
        Objects.requireNonNull(values, "values");
        if (overrides.containsKey(village)) throw new IllegalArgumentException("Duplicate village priorities");
        if (values.isEmpty()) throw new IllegalArgumentException("Empty village priorities");
        var own = new EnumMap<NeedKind, Integer>(NeedKind.class);
        values.forEach((kind, value) -> {
            if (PriorityTable.DEFAULTS.priority(Objects.requireNonNull(kind, "kind")) == PriorityTable.requireValid(value)) {
                throw new IllegalArgumentException("Default priority stored as override: " + kind);
            }
            own.put(kind, value);
        });
        overrides.put(village, own);
    }
}
