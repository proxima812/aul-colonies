package net.aulcolonies.village;

import java.util.Objects;
import java.util.regex.Pattern;

/** Координаты центра без зависимости от BlockPos и Minecraft registries. */
public record VillageLocation(String dimension, int x, int y, int z) {
    private static final Pattern DIMENSION_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");

    public VillageLocation {
        Objects.requireNonNull(dimension, "dimension");
        if (!DIMENSION_ID.matcher(dimension).matches()) {
            throw new IllegalArgumentException("Invalid dimension identifier: " + dimension);
        }
    }
}
