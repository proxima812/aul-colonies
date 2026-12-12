package net.aulcolonies.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.function.Consumer;

/** Не перезаписывает существующий конфиг при ошибках чтения или валидации. */
public final class ConfigLoader {
    private static final Gson GSON = new GsonBuilder().setStrictness(Strictness.STRICT).setPrettyPrinting().create();
    private final Path file;
    private final Consumer<String> warning;

    public ConfigLoader(Path file, Consumer<String> warning) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath();
        this.warning = Objects.requireNonNull(warning, "warning");
    }

    public AulConfig load() {
        try {
            if (Files.notExists(file)) {
                AulConfig defaults = AulConfig.defaults();
                if (writeDefaultsIfAbsent(defaults)) return defaults;
            }
            JsonElement json = GSON.fromJson(Files.readString(file), JsonElement.class);
            if (json == null || !json.isJsonObject()) {
                throw new JsonParseException("Корень конфигурации должен быть JSON-объектом");
            }
            return read(json.getAsJsonObject());
        } catch (IOException | SecurityException | JsonParseException e) {
            warning.accept("Не удалось загрузить " + file + ": " + e.getMessage()
                    + ". Симуляция отключена; исходный файл не перезаписан.");
            return AulConfig.diagnosticDefaults();
        }
    }

    boolean writeDefaultsIfAbsent(AulConfig defaults) throws IOException {
        Files.createDirectories(file.getParent());
        try {
            Files.writeString(file, GSON.toJson(defaults) + System.lineSeparator(),
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            return true;
        } catch (FileAlreadyExistsException e) {
            // Другой процесс успел создать конфиг: вызывающий load прочитает его вместо перезаписи.
            return false;
        }
    }

    private AulConfig read(JsonObject root) {
        if (root.has("schemaVersion")) {
            Integer schema = exactInteger(root.get("schemaVersion"));
            if (schema == null || schema != AulConfig.SCHEMA_VERSION) {
                throw new JsonParseException("Неподдерживаемая schemaVersion: " + root.get("schemaVersion"));
            }
        }
        AulConfig defaults = AulConfig.defaults();
        JsonObject general = section(root, "general");
        JsonObject villages = section(root, "villages");
        JsonObject citizens = section(root, "citizens");
        JsonObject economy = section(root, "economy");
        JsonObject construction = section(root, "construction");
        JsonObject worldGeneration = section(root, "worldGeneration");
        JsonObject simulation = section(root, "simulation");
        JsonObject protection = section(root, "protection");
        return new AulConfig(AulConfig.SCHEMA_VERSION,
                new AulConfig.General(bool(general, "enabled", defaults.general().enabled()),
                        bool(general, "debugLogging", defaults.general().debugLogging())),
                new AulConfig.Villages(bool(villages, "autoDiscovery", defaults.villages().autoDiscovery()),
                        integer(villages, "maxVillagesPerDimension", 1, 1000, defaults.villages().maxVillagesPerDimension()),
                        integer(villages, "discoveryIntervalTicks", 20, 72000, defaults.villages().discoveryIntervalTicks()),
                        integer(villages, "discoveryRadius", 8, 64, defaults.villages().discoveryRadius()),
                        integer(villages, "minimumVillagers", 1, 16, defaults.villages().minimumVillagers()),
                        integer(villages, "minimumBeds", 1, 16, defaults.villages().minimumBeds())),
                new AulConfig.Citizens(bool(citizens, "aiEnabled", defaults.citizens().aiEnabled()),
                        integer(citizens, "maxUpdatesPerTick", 1, 200, defaults.citizens().maxUpdatesPerTick()),
                        integer(citizens, "lumberjacksPerVillage", 0, 16, defaults.citizens().lumberjacksPerVillage()),
                        integer(citizens, "farmersPerVillage", 0, 16, defaults.citizens().farmersPerVillage()),
                        integer(citizens, "buildersPerVillage", 0, 4, defaults.citizens().buildersPerVillage()),
                        integer(citizens, "craftersPerVillage", 0, 4, defaults.citizens().craftersPerVillage()),
                        integer(citizens, "couriersPerVillage", 0, 4, defaults.citizens().couriersPerVillage()),
                        integer(citizens, "smeltersPerVillage", 0, 4, defaults.citizens().smeltersPerVillage()),
                        integer(citizens, "quarrymenPerVillage", 0, 4, defaults.citizens().quarrymenPerVillage()),
                        integer(citizens, "shepherdsPerVillage", 0, 4, defaults.citizens().shepherdsPerVillage()),
                        integer(citizens, "guardsPerVillage", 0, 4, defaults.citizens().guardsPerVillage()),
                        integer(citizens, "merchantsPerVillage", 0, 4, defaults.citizens().merchantsPerVillage()),
                        integer(citizens, "childGrowthMultiplier", 1, 16, defaults.citizens().childGrowthMultiplier()),
                        integer(citizens, "minersPerVillage", 0, 1, defaults.citizens().minersPerVillage()),
                        integer(citizens, "warriorsPerVillage", 0, 8, defaults.citizens().warriorsPerVillage()),
                        integer(citizens, "archersPerVillage", 0, 8, defaults.citizens().archersPerVillage())),
                new AulConfig.Feature(bool(economy, "enabled", defaults.economy().enabled())),
                new AulConfig.Feature(bool(construction, "enabled", defaults.construction().enabled())),
                new AulConfig.WorldGeneration(bool(worldGeneration, "glassWarehouses",
                        defaults.worldGeneration().glassWarehouses(), false)),
                new AulConfig.Simulation(activation(simulation, defaults.simulation().activation()),
                        integer(simulation, "maxLoadedVillages", 1, 64, defaults.simulation().maxLoadedVillages()),
                        integer(simulation, "tickingRadiusChunks", 0, 4, defaults.simulation().tickingRadiusChunks()),
                        integer(simulation, "maxLoadedChunks", 1, 4096, defaults.simulation().maxLoadedChunks()),
                        rotation(simulation, defaults.simulation().rotationIntervalTicks()),
                        bool(simulation, "preventEmptyServerPause", defaults.simulation().preventEmptyServerPause(), false)),
                new AulConfig.Protection(bool(protection, "explosions", defaults.protection().explosions()),
                        bool(protection, "mobGriefing", defaults.protection().mobGriefing())));
    }

    /** {@code activation} главнее прежнего {@code keepActiveVillagesLoaded}; неверное значение выключает удержание. */
    private AulConfig.Simulation.Activation activation(JsonObject simulation, AulConfig.Simulation.Activation fallback) {
        if (!simulation.has("activation")) {
            if (!simulation.has("keepActiveVillagesLoaded")) return fallback;
            return bool(simulation, "keepActiveVillagesLoaded", false, false)
                    ? AulConfig.Simulation.Activation.ALWAYS : AulConfig.Simulation.Activation.OFF;
        }
        JsonElement value = simulation.get("activation");
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            var parsed = AulConfig.Simulation.Activation.byId(value.getAsString());
            if (parsed.isPresent()) return parsed.get();
        }
        warning.accept("Поле activation должно быть off, no_players или always; используется off");
        return AulConfig.Simulation.Activation.OFF;
    }

    private int rotation(JsonObject simulation, int fallback) {
        int value = integer(simulation, "rotationIntervalTicks", 0, 72000, fallback);
        if (value == 0 || value >= AulConfig.Simulation.MIN_ROTATION_TICKS) return value;
        warning.accept("Поле rotationIntervalTicks должно быть 0 или " + AulConfig.Simulation.MIN_ROTATION_TICKS
                + "–72000; используется " + fallback);
        return fallback;
    }

    private JsonObject section(JsonObject root, String key) {
        if (!root.has(key)) return new JsonObject();
        if (root.get(key).isJsonObject()) return root.getAsJsonObject(key);
        warning.accept("Секция " + key + " должна быть объектом; используются значения по умолчанию.");
        return new JsonObject();
    }

    private boolean bool(JsonObject section, String key, boolean fallback) {
        return bool(section, key, fallback, fallback);
    }

    private boolean bool(JsonObject section, String key, boolean missing, boolean invalid) {
        if (!section.has(key)) return missing;
        JsonElement value = section.get(key);
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) return value.getAsBoolean();
        warning.accept("Поле " + key + " должно быть boolean; используется " + invalid);
        return invalid;
    }

    private int integer(JsonObject section, String key, int min, int max, int fallback) {
        if (!section.has(key)) return fallback;
        Integer value = exactInteger(section.get(key));
        if (value != null && value >= min && value <= max) return value;
        warning.accept("Поле " + key + " должно быть целым числом " + min + "–" + max + "; используется " + fallback);
        return fallback;
    }

    private static Integer exactInteger(JsonElement value) {
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return null;
        try {
            return value.getAsBigDecimal().intValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
    }
}
