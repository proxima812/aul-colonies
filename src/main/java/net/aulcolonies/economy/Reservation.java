package net.aulcolonies.economy;

import java.util.Comparator;
import java.util.Objects;

/** Обещание не отдавать {@code count} предметов другим владельцам. Предметы не создаёт и не перемещает. */
public record Reservation(long id, String owner, String itemId, long count, int priority) {
    /** Порядок урезания при нехватке: сначала низкий приоритет, затем более новый резерв. */
    static final Comparator<Reservation> TRIM_ORDER = Comparator.comparingInt(Reservation::priority)
            .thenComparing(Comparator.comparingLong(Reservation::id).reversed());

    public Reservation {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(itemId, "itemId");
        if (count <= 0) throw new IllegalArgumentException("Reservation count must be positive");
    }

    Reservation withCount(long next) { return new Reservation(id, owner, itemId, next, priority); }
}
