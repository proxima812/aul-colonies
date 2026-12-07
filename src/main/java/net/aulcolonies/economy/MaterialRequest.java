package net.aulcolonies.economy;

import java.util.Objects;

/** Будущий строитель передаёт ведомость материалов такими запросами; сейчас источник пуст. */
public record MaterialRequest(String id, String itemId, long count, int priority) {
    public MaterialRequest {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(itemId, "itemId");
        if (id.isBlank() || itemId.isBlank()) throw new IllegalArgumentException("Material request IDs must not be blank");
        if (count <= 0) throw new IllegalArgumentException("Material request count must be positive");
    }

    public Need toNeed() {
        return new Need("construction/" + id, NeedKind.CONSTRUCTION, ItemFilter.exact(itemId), count, priority);
    }
}
