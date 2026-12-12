package net.aulcolonies.config;

import java.util.Objects;

/** Валидированный снимок настроек одной серверной сессии. */
public record AulConfig(int schemaVersion, General general, Villages villages,
                        Citizens citizens, Feature economy, Feature construction, WorldGeneration worldGeneration,
                        Simulation simulation) {
    public static final int SCHEMA_VERSION = 1;

    public AulConfig(int schemaVersion, General general, Villages villages, Citizens citizens,
                     Feature economy, Feature construction, WorldGeneration worldGeneration) {
        this(schemaVersion, general, villages, citizens, economy, construction, worldGeneration, Simulation.defaults());
    }

    public AulConfig(int schemaVersion, General general, Villages villages,
                     Citizens citizens, Feature economy, Feature construction) {
        this(schemaVersion, general, villages, citizens, economy, construction, new WorldGeneration(false));
    }

    public AulConfig {
        if (schemaVersion != SCHEMA_VERSION) {
            throw new IllegalArgumentException("Unsupported configuration schema: " + schemaVersion);
        }
        Objects.requireNonNull(general, "general");
        Objects.requireNonNull(villages, "villages");
        Objects.requireNonNull(citizens, "citizens");
        Objects.requireNonNull(economy, "economy");
        Objects.requireNonNull(construction, "construction");
        Objects.requireNonNull(worldGeneration, "worldGeneration");
        Objects.requireNonNull(simulation, "simulation");
    }

    public static AulConfig defaults() {
        return new AulConfig(SCHEMA_VERSION, new General(true, false),
                new Villages(true, 100, 200), new Citizens(true, 20, 4, 4, 2, 2, 2, 1, 1, 1, 1, 1),
                new Feature(true), new Feature(false), new WorldGeneration(true));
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

    /**
     * Квоты — наибольшее число работников профессии в поселении. Лесорубы и фермеры назначаются по объёму заказов своей
     * профессии, а пока план запросов поселению заказов не публиковал — до квоты; строитель — только при спросе (открытая
     * стройка или нужда в доме), но не больше {@code buildersPerVillage}; ремесленник — по одному на заказ изготовления
     * на доске, но не больше {@code craftersPerVillage}; курьер — только когда правило кормления видит, кого кормить, и еда
     * есть на складе, но не больше {@code couriersPerVillage}; плавильщик — только при заказах печи на доске, но не больше
     * {@code smeltersPerVillage}; каменотёс — только при заказах карьера, но не больше {@code quarrymenPerVillage}; пастух —
     * только при заказах шерсти, но не больше {@code shepherdsPerVillage}. Квота — верх: действующую квоту ограничивает
     * население ({@code WorkforcePlanner.quota}, R2).
     */
    public record Citizens(boolean aiEnabled, int maxUpdatesPerTick, int lumberjacksPerVillage, int farmersPerVillage,
                           int buildersPerVillage, int craftersPerVillage, int couriersPerVillage, int smeltersPerVillage,
                           int quarrymenPerVillage, int shepherdsPerVillage, int guardsPerVillage, int merchantsPerVillage,
                           int childGrowthMultiplier) {
        public Citizens(boolean aiEnabled, int maxUpdatesPerTick, int lumberjacksPerVillage, int farmersPerVillage, int buildersPerVillage,
                        int craftersPerVillage, int couriersPerVillage, int smeltersPerVillage, int quarrymenPerVillage,
                        int shepherdsPerVillage, int guardsPerVillage, int merchantsPerVillage) {
            this(aiEnabled, maxUpdatesPerTick, lumberjacksPerVillage, farmersPerVillage, buildersPerVillage, craftersPerVillage,
                    couriersPerVillage, smeltersPerVillage, quarrymenPerVillage, shepherdsPerVillage, guardsPerVillage, merchantsPerVillage, 2);
        }
        public Citizens(boolean aiEnabled, int maxUpdatesPerTick) { this(aiEnabled, maxUpdatesPerTick, 1, 1); }
        public Citizens(boolean aiEnabled, int maxUpdatesPerTick, int lumberjacksPerVillage, int farmersPerVillage) {
            this(aiEnabled, maxUpdatesPerTick, lumberjacksPerVillage, farmersPerVillage, 1);
        }
        public Citizens(boolean aiEnabled, int maxUpdatesPerTick, int lumberjacksPerVillage, int farmersPerVillage, int buildersPerVillage) {
            this(aiEnabled, maxUpdatesPerTick, lumberjacksPerVillage, farmersPerVillage, buildersPerVillage, 1);
        }
        public Citizens(boolean aiEnabled, int maxUpdatesPerTick, int lumberjacksPerVillage, int farmersPerVillage, int buildersPerVillage,
                        int craftersPerVillage) {
            this(aiEnabled, maxUpdatesPerTick, lumberjacksPerVillage, farmersPerVillage, buildersPerVillage, craftersPerVillage, 1);
        }
        public Citizens(boolean aiEnabled, int maxUpdatesPerTick, int lumberjacksPerVillage, int farmersPerVillage, int buildersPerVillage,
                        int craftersPerVillage, int couriersPerVillage) {
            this(aiEnabled, maxUpdatesPerTick, lumberjacksPerVillage, farmersPerVillage, buildersPerVillage, craftersPerVillage,
                    couriersPerVillage, 1);
        }
        public Citizens(boolean aiEnabled, int maxUpdatesPerTick, int lumberjacksPerVillage, int farmersPerVillage, int buildersPerVillage,
                        int craftersPerVillage, int couriersPerVillage, int smeltersPerVillage) {
            this(aiEnabled, maxUpdatesPerTick, lumberjacksPerVillage, farmersPerVillage, buildersPerVillage, craftersPerVillage,
                    couriersPerVillage, smeltersPerVillage, 1);
        }
        public Citizens(boolean aiEnabled, int maxUpdatesPerTick, int lumberjacksPerVillage, int farmersPerVillage, int buildersPerVillage,
                        int craftersPerVillage, int couriersPerVillage, int smeltersPerVillage, int quarrymenPerVillage) {
            this(aiEnabled, maxUpdatesPerTick, lumberjacksPerVillage, farmersPerVillage, buildersPerVillage, craftersPerVillage,
                    couriersPerVillage, smeltersPerVillage, quarrymenPerVillage, 1);
        }
        /** Без явной квоты стражников их нет: так прежние сценарии не получают нового работника. */
        public Citizens(boolean aiEnabled, int maxUpdatesPerTick, int lumberjacksPerVillage, int farmersPerVillage, int buildersPerVillage,
                        int craftersPerVillage, int couriersPerVillage, int smeltersPerVillage, int quarrymenPerVillage,
                        int shepherdsPerVillage) {
            this(aiEnabled, maxUpdatesPerTick, lumberjacksPerVillage, farmersPerVillage, buildersPerVillage, craftersPerVillage,
                    couriersPerVillage, smeltersPerVillage, quarrymenPerVillage, shepherdsPerVillage, 0);
        }
        /** Без явной квоты торговцев их нет. */
        public Citizens(boolean aiEnabled, int maxUpdatesPerTick, int lumberjacksPerVillage, int farmersPerVillage, int buildersPerVillage,
                        int craftersPerVillage, int couriersPerVillage, int smeltersPerVillage, int quarrymenPerVillage,
                        int shepherdsPerVillage, int guardsPerVillage) {
            this(aiEnabled, maxUpdatesPerTick, lumberjacksPerVillage, farmersPerVillage, buildersPerVillage, craftersPerVillage,
                    couriersPerVillage, smeltersPerVillage, quarrymenPerVillage, shepherdsPerVillage, guardsPerVillage, 0);
        }
        public Citizens {
            requireRange(childGrowthMultiplier, 1, 16, "childGrowthMultiplier");
            requireRange(maxUpdatesPerTick, 1, 200, "maxUpdatesPerTick");
            requireRange(lumberjacksPerVillage, 0, 16, "lumberjacksPerVillage");
            requireRange(farmersPerVillage, 0, 16, "farmersPerVillage");
            requireRange(buildersPerVillage, 0, 4, "buildersPerVillage");
            requireRange(craftersPerVillage, 0, 4, "craftersPerVillage");
            requireRange(couriersPerVillage, 0, 4, "couriersPerVillage");
            requireRange(smeltersPerVillage, 0, 4, "smeltersPerVillage");
            requireRange(quarrymenPerVillage, 0, 4, "quarrymenPerVillage");
            requireRange(shepherdsPerVillage, 0, 4, "shepherdsPerVillage");
            requireRange(guardsPerVillage, 0, 4, "guardsPerVillage");
            requireRange(merchantsPerVillage, 0, 4, "merchantsPerVillage");
        }
    }

    public record Feature(boolean enabled) {}
    public record WorldGeneration(boolean glassWarehouses) {}

    /**
     * Удержание загруженными областей ACTIVE-поселений без игроков рядом. Выключено по умолчанию:
     * это постоянная нагрузка на сервер, а при паузе пустого сервера тики всё равно не идут.
     */
    public record Simulation(boolean keepActiveVillagesLoaded, int maxLoadedVillages, int tickingRadiusChunks,
                             int maxLoadedChunks) {
        public static Simulation defaults() { return new Simulation(false, 4, 2, 324); }
        public Simulation {
            requireRange(maxLoadedVillages, 1, 64, "maxLoadedVillages");
            requireRange(tickingRadiusChunks, 0, 4, "tickingRadiusChunks");
            requireRange(maxLoadedChunks, 1, 4096, "maxLoadedChunks");
        }
        /** Радиус тикета: сущности тикают на расстоянии до радиус−2 от центрального чанка. */
        public int ticketRadius() { return tickingRadiusChunks + 2; }
        /** Число полностью загруженных (FULL) чанков одной области. */
        public int chunksPerAnchor() { int side = 2 * ticketRadius() + 1; return side * side; }
    }

    private static void requireRange(int value, int min, int max, String field) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(field + " must be between " + min + " and " + max);
        }
    }
}
