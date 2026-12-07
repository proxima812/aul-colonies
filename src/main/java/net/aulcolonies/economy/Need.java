package net.aulcolonies.economy;

import java.util.Comparator;
import java.util.Objects;

/**
 * Запрос поселения: сколько предметов, подходящих под фильтр, нужно удерживать за ним.
 * Чем больше {@code priority}, тем раньше потребность получает резерв.
 */
public record Need(String id, NeedKind kind, ItemFilter filter, long count, int priority) {
    /** Приоритет по убыванию, затем вид, затем ID: результат не зависит от порядка поступления. */
    public static final Comparator<Need> ORDER = Comparator.comparingInt(Need::priority).reversed()
            .thenComparing(Need::kind).thenComparing(Need::id);

    public Need {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(filter, "filter");
        if (id.isBlank()) throw new IllegalArgumentException("Need ID must not be blank");
        if (count < 0) throw new IllegalArgumentException("Need count cannot be negative");
    }

    /** Владелец резервов этой потребности в журнале. */
    public String owner() { return NeedPlanner.OWNER_PREFIX + id; }
}
