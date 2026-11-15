package net.aulcolonies.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
                writeDefaults(defaults);
                return defaults;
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

    private void writeDefaults(AulConfig defaults) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), "aul_colonies-", ".tmp");
        try {
            Files.writeString(temporary, GSON.toJson(defaults) + System.lineSeparator());
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, file);
            }
        } finally {
            Files.deleteIfExists(temporary);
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
        return new AulConfig(AulConfig.SCHEMA_VERSION,
                new AulConfig.General(bool(general, "enabled", defaults.general().enabled()),
                        bool(general, "debugLogging", defaults.general().debugLogging())),
                new AulConfig.Villages(bool(villages, "autoDiscovery", defaults.villages().autoDiscovery()),
                        integer(villages, "maxVillagesPerDimension", 1, 1000, defaults.villages().maxVillagesPerDimension()),
                        integer(villages, "discoveryIntervalTicks", 20, 72000, defaults.villages().discoveryIntervalTicks())),
                new AulConfig.Citizens(bool(citizens, "aiEnabled", defaults.citizens().aiEnabled()),
                        integer(citizens, "maxUpdatesPerTick", 1, 200, defaults.citizens().maxUpdatesPerTick())),
                new AulConfig.Feature(bool(economy, "enabled", defaults.economy().enabled())),
                new AulConfig.Feature(bool(construction, "enabled", defaults.construction().enabled())));
    }

    private JsonObject section(JsonObject root, String key) {
        if (!root.has(key)) return new JsonObject();
        if (root.get(key).isJsonObject()) return root.getAsJsonObject(key);
        warning.accept("Секция " + key + " должна быть объектом; используются значения по умолчанию.");
        return new JsonObject();
    }

    private boolean bool(JsonObject section, String key, boolean fallback) {
        if (!section.has(key)) return fallback;
        JsonElement value = section.get(key);
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean()) return value.getAsBoolean();
        warning.accept("Поле " + key + " должно быть boolean; используется " + fallback);
        return fallback;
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
