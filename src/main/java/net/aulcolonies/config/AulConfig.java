package net.aulcolonies.config;

import java.util.Objects;

/** Валидированный снимок настроек одной серверной сессии. */
public record AulConfig(int schemaVersion, General general, Villages villages,
                        Citizens citizens, Feature economy, Feature construction) {
    public static final int SCHEMA_VERSION = 1;

    public AulConfig {
        if (schemaVersion != SCHEMA_VERSION) {
            throw new IllegalArgumentException("Unsupported configuration schema: " + schemaVersion);
        }
        Objects.requireNonNull(general, "general");
        Objects.requireNonNull(villages, "villages");
        Objects.requireNonNull(citizens, "citizens");
        Objects.requireNonNull(economy, "economy");
        Objects.requireNonNull(construction, "construction");
    }

    public static AulConfig defaults() {
        return new AulConfig(SCHEMA_VERSION, new General(true, false),
                new Villages(true, 100, 200), new Citizens(true, 20),
                new Feature(true), new Feature(false));
    }

    public static AulConfig diagnosticDefaults() {
        AulConfig defaults = defaults();
        return new AulConfig(SCHEMA_VERSION, new General(false, false), defaults.villages,
                defaults.citizens, defaults.economy, defaults.construction);
    }

    public record General(boolean enabled, boolean debugLogging) {}

    public record Villages(boolean autoDiscovery, int maxVillagesPerDimension, int discoveryIntervalTicks,
                           int discoveryRadius, int minimumVillagers, int minimumBeds) {
        public Villages(boolean autoDiscovery, int maxVillagesPerDimension, int discoveryIntervalTicks) {
            this(autoDiscovery, maxVillagesPerDimension, discoveryIntervalTicks, 32, 2, 2);
        }
        public Villages {
            requireRange(maxVillagesPerDimension, 1, 1000, "maxVillagesPerDimension");
            requireRange(discoveryIntervalTicks, 20, 72000, "discoveryIntervalTicks");
            requireRange(discoveryRadius, 8, 64, "discoveryRadius");
            requireRange(minimumVillagers, 1, 16, "minimumVillagers");
            requireRange(minimumBeds, 1, 16, "minimumBeds");
        }
    }

    public record Citizens(boolean aiEnabled, int maxUpdatesPerTick) {
        public Citizens { requireRange(maxUpdatesPerTick, 1, 200, "maxUpdatesPerTick"); }
    }

    public record Feature(boolean enabled) {}

    private static void requireRange(int value, int min, int max, String field) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(field + " must be between " + min + " and " + max);
        }
    }
}
