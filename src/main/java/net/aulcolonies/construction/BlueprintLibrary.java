package net.aulcolonies.construction;

import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;

import java.io.IOException;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Загружает чертежи из {@code data/<namespace>/blueprints/*.json}; ошибочные файлы пропускаются с причиной. */
public final class BlueprintLibrary {
    public static final String DIRECTORY = "blueprints";
    private static final String SUFFIX = ".json";

    private BlueprintLibrary() {}

    public record LoadResult(Map<String, ResolvedBlueprint> blueprints, Map<String, String> errors) {
        public LoadResult {
            blueprints = Collections.unmodifiableMap(new LinkedHashMap<>(blueprints));
            errors = Collections.unmodifiableMap(new LinkedHashMap<>(errors));
        }

        /**
         * Чертёж по ID, в том числе вариант с подстановкой пород ({@link WoodSpecies#variant}): вариант собирается из
         * исходного чертежа заново, поэтому стройка варианта переживает рестарт. {@code null}, если чертежа нет.
         */
        public ResolvedBlueprint find(String id) {
            var direct = blueprints.get(id);
            if (direct != null) return direct;
            var variant = WoodSpecies.variant(id).orElse(null);
            var base = variant == null ? null : blueprints.get(variant.base());
            if (base == null) return null;
            try {
                return BlueprintLibrary.variant(base, variant.mapping());
            } catch (BlueprintFormatException exception) {
                return null;
            }
        }
    }

    /** Вариант чертежа с подстановкой пород из → в; без подстановки — сам чертёж. */
    public static ResolvedBlueprint variant(ResolvedBlueprint base, Map<String, String> mapping) {
        return mapping.isEmpty() ? base : BlueprintResolver.resolve(WoodSpecies.substitute(base.blueprint(), mapping));
    }

    public static LoadResult load(ResourceManager resources) {
        var blueprints = new LinkedHashMap<String, ResolvedBlueprint>();
        var errors = new LinkedHashMap<String, String>();
        var found = resources.listResources(DIRECTORY, location -> location.getPath().endsWith(SUFFIX));
        var locations = found.keySet().stream().sorted(Comparator.comparing(Identifier::toString)).toList();
        for (var location : locations) {
            String path = location.getPath();
            String id = location.getNamespace() + ":" + path.substring(DIRECTORY.length() + 1, path.length() - SUFFIX.length());
            try (var reader = found.get(location).openAsReader()) {
                var json = new StringBuilder();
                char[] buffer = new char[4096];
                for (int read; (read = reader.read(buffer)) >= 0; ) json.append(buffer, 0, read);
                blueprints.put(id, BlueprintResolver.resolve(BlueprintParser.parse(id, json.toString())));
            } catch (IOException | BlueprintFormatException exception) {
                errors.put(id, exception.getMessage());
            }
        }
        return new LoadResult(blueprints, errors);
    }
}
