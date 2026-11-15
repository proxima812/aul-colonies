package net.aulcolonies.village;

import java.util.Objects;
import java.util.UUID;

public record VillageId(UUID value) {
    public VillageId { Objects.requireNonNull(value, "value"); }

    public static VillageId create() { return new VillageId(UUID.randomUUID()); }
}
