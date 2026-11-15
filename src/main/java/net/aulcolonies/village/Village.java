package net.aulcolonies.village;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Неизменяемое состояние; будущий persistence может сериализовать этот снимок. */
public record Village(VillageId id, VillageLocation center, int radius, Set<UUID> citizens,
                      VillageState state, long createdAtGameTick) {
    public Village {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(center, "center");
        Objects.requireNonNull(state, "state");
        citizens = Set.copyOf(citizens);
        if (radius <= 0) throw new IllegalArgumentException("Village radius must be positive");
        if (createdAtGameTick < 0) throw new IllegalArgumentException("Creation tick cannot be negative");
    }

    public Village withState(VillageState nextState) {
        return new Village(id, center, radius, citizens, nextState, createdAtGameTick);
    }
}
