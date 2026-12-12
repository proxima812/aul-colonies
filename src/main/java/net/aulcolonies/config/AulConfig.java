package net.aulcolonies.config;

import com.google.gson.annotations.SerializedName;

import java.util.Objects;
import java.util.Optional;

/** Валидированный снимок настроек одной серверной сессии. */
public record AulConfig(int schemaVersion, General general, Villages villages,
                        Citizens citizens, Feature economy, Feature construction, WorldGeneration worldGeneration,
                        Simulation simulation, Protection protection) {
    public static final int SCHEMA_VERSION = 1;

    public AulConfig(int schemaVersion, General general, Villages villages, Citizens citizens,
                     Feature economy, Feature construction, WorldGeneration worldGeneration, Simulation simulation) {
        this(schemaVersion, general, villages, citizens, economy, construction, worldGeneration, simulation, Protection.defaults());
    }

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
        Objects.requireNonNull(protection, "protection");
    }

    public static AulConfig defaults() {
        return new AulConfig(SCHEMA_VERSION, new General(true, false),
                new Villages(true, 100, 200), new Citizens(true, 20, 4, 4, 2, 2, 2, 1, 2, 1, 1, 1, 2, 1, 2, 2),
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
     * {@code smeltersPerVillage}; каменотёс — по объёму заказов карьера, но не больше числа карьеров (R10) и {@code quarrymenPerVillage}; пастух —
     * только при заказах шерсти, но не больше {@code shepherdsPerVillage}; шахтёр (J3) — при работе у именного знамени или
     * заказах угля и сырого железа, не больше {@code minersPerVillage} (0 или 1: у поселения одна шахта; 0 запрещает
     * автоматического шахтёра, и план не заказывает его добычу); воин (M3) — по числу взрослых и рейду, пока на складе или в руках
     * воинов есть оружие ближнего боя, но не больше {@code warriorsPerVillage}; лучник (M5) — так же по взрослым и рейду, пока на складе
     * или в руках лучников есть луки, но не больше {@code archersPerVillage}. Квота — верх: действующую квоту ограничивает
     * население ({@code WorkforcePlanner.quota}, R2).
     */
    public record Citizens(boolean aiEnabled, int maxUpdatesPerTick, int lumberjacksPerVillage, int farmersPerVillage,
                           int buildersPerVillage, int craftersPerVillage, int couriersPerVillage, int smeltersPerVillage,
                           int quarrymenPerVillage, int shepherdsPerVillage, int guardsPerVillage, int merchantsPerVillage,
                           int childGrowthMultiplier, int minersPerVillage, int warriorsPerVillage, int archersPerVillage) {
        /** Без явной квоты лучников (M5) их нет: прежние сценарии не получают нового работника. */
        public Citizens(boolean aiEnabled, int maxUpdatesPerTick, int lumberjacksPerVillage, int farmersPerVillage, int buildersPerVillage,
                        int craftersPerVillage, int couriersPerVillage, int smeltersPerVillage, int quarrymenPerVillage,
                        int shepherdsPerVillage, int guardsPerVillage, int merchantsPerVillage, int childGrowthMultiplier,
                        int minersPerVillage, int warriorsPerVillage) {
            this(aiEnabled, maxUpdatesPerTick, lumberjacksPerVillage, farmersPerVillage, buildersPerVillage, craftersPerVillage,
                    couriersPerVillage, smeltersPerVillage, quarrymenPerVillage, shepherdsPerVillage, guardsPerVillage, merchantsPerVillage,
                    childGrowthMultiplier, minersPerVillage, warriorsPerVillage, 0);
        }
        /** Без явной квоты воинов (M3) их нет: прежние сценарии не получают нового работника. */
        public Citizens(boolean aiEnabled, int maxUpdatesPerTick, int lumberjacksPerVillage, int farmersPerVillage, int buildersPerVillage,
                        int craftersPerVillage, int couriersPerVillage, int smeltersPerVillage, int quarrymenPerVillage,
                        int shepherdsPerVillage, int guardsPerVillage, int merchantsPerVillage, int childGrowthMultiplier,
                        int minersPerVillage) {
            this(aiEnabled, maxUpdatesPerTick, lumberjacksPerVillage, farmersPerVillage, buildersPerVillage, craftersPerVillage,
                    couriersPerVillage, smeltersPerVillage, quarrymenPerVillage, shepherdsPerVillage, guardsPerVillage, merchantsPerVillage,
                    childGrowthMultiplier, minersPerVillage, 0);
        }
        /** Без явной квоты шахтёров их нет: так прежние сценарии не получают нового работника (J3). */
        public Citizens(boolean aiEnabled, int maxUpdatesPerTick, int lumberjacksPerVillage, int farmersPerVillage, int buildersPerVillage,
                        int craftersPerVillage, int couriersPerVillage, int smeltersPerVillage, int quarrymenPerVillage,
                        int shepherdsPerVillage, int guardsPerVillage, int merchantsPerVillage, int childGrowthMultiplier) {
            this(aiEnabled, maxUpdatesPerTick, lumberjacksPerVillage, farmersPerVillage, buildersPerVillage, craftersPerVillage,
                    couriersPerVillage, smeltersPerVillage, quarrymenPerVillage, shepherdsPerVillage, guardsPerVillage, merchantsPerVillage,
                    childGrowthMultiplier, 0);
        }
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
            requireRange(minersPerVillage, 0, 1, "minersPerVillage");
            requireRange(warriorsPerVillage, 0, 8, "warriorsPerVillage");
            requireRange(archersPerVillage, 0, 8, "archersPerVillage");
        }
    }

    public record Feature(boolean enabled) {}

    /**
     * Защита территории ACTIVE-деревень (M1): при {@code explosions} взрывы не разрушают блоки территории,
     * не ломают рамки, картины и стойки и не ранят жителей на ней. При {@code mobGriefing} (M2) мобы не портят
     * блоки территории, а огонь не поджигает и не сжигает их; ванильное правило {@code mobGriefing} не меняется.
     */
    public record Protection(boolean explosions, boolean mobGriefing) {
        public static Protection defaults() { return new Protection(true, true); }
    }
    public record WorldGeneration(boolean glassWarehouses) {}

    /**
     * Удержание загруженными областей ACTIVE-поселений без игроков рядом. Выключено по умолчанию:
     * это постоянная нагрузка на сервер, а при паузе пустого сервера тики всё равно не идут.
     * {@code rotationIntervalTicks} — длина очереди при нехватке бюджета (0 — без ротации, старшие первыми);
     * {@code preventEmptyServerPause} — не давать выделенному серверу засыпать, пока есть ACTIVE-поселения.
     */
    public record Simulation(Activation activation, int maxLoadedVillages, int tickingRadiusChunks,
                             int maxLoadedChunks, int rotationIntervalTicks, boolean preventEmptyServerPause) {
        public static final int DEFAULT_ROTATION_TICKS = 6000;
        public static final int MIN_ROTATION_TICKS = 1200;

        /** Когда мод держит области поселений: никогда, только при нуле подключённых игроков, всегда. */
        public enum Activation {
            @SerializedName("off") OFF("off"),
            @SerializedName("no_players") NO_PLAYERS("no_players"),
            @SerializedName("always") ALWAYS("always");

            private final String id;
            Activation(String id) { this.id = id; }
            public String id() { return id; }
            public static Optional<Activation> byId(String id) {
                for (var value : values()) if (value.id.equals(id)) return Optional.of(value);
                return Optional.empty();
            }
        }

        public static Simulation defaults() {
            return new Simulation(Activation.OFF, 4, 2, 324, DEFAULT_ROTATION_TICKS, false);
        }

        /** Прежняя форма секции: {@code keepActiveVillagesLoaded=true} соответствует {@code activation=always}. */
        public Simulation(boolean keepActiveVillagesLoaded, int maxLoadedVillages, int tickingRadiusChunks, int maxLoadedChunks) {
            this(keepActiveVillagesLoaded ? Activation.ALWAYS : Activation.OFF, maxLoadedVillages, tickingRadiusChunks,
                    maxLoadedChunks, DEFAULT_ROTATION_TICKS, false);
        }

        public Simulation {
            Objects.requireNonNull(activation, "activation");
            requireRange(maxLoadedVillages, 1, 64, "maxLoadedVillages");
            requireRange(tickingRadiusChunks, 0, 4, "tickingRadiusChunks");
            requireRange(maxLoadedChunks, 1, 4096, "maxLoadedChunks");
            if (rotationIntervalTicks != 0) requireRange(rotationIntervalTicks, MIN_ROTATION_TICKS, 72000, "rotationIntervalTicks");
        }
        public boolean keepActiveVillagesLoaded() { return activation != Activation.OFF; }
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
