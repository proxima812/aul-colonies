package net.aulcolonies.construction;

import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;

import java.io.IOException;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Загружает чертежи из {@code data/<namespace>/blueprints/*.json} и из папки сервера {@code config/aul_colonies/blueprints/
 * <namespace>/<путь>.json} (туда их пишет {@code /aul blueprint import}); ошибочные файлы пропускаются с причиной. При
 * совпадении ID чертёж датапака важнее.
 */
public final class BlueprintLibrary {
    public static final String DIRECTORY = "blueprints";
    private static final String SUFFIX = ".json";
    /** Папка чертежей сервера; задаётся один раз при запуске мода, {@code null} — только датапаки. */
    private static volatile java.nio.file.Path serverDirectory;

    /** Задаёт папку чертежей сервера; вызывается в onInitialize. */
    public static void serverDirectory(java.nio.file.Path directory) { serverDirectory = directory; }

    public static java.util.Optional<java.nio.file.Path> serverDirectory() { return java.util.Optional.ofNullable(serverDirectory); }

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

    /** Последняя загрузка: библиотеку читают из тика (план развития, налог), а разбор файлов дорогой. */
    private record Cached(ResourceManager resources, long loadedAt, LoadResult result) {}

    private static volatile Cached cached;
    /** Сколько живёт загруженная библиотека; {@code /reload} даёт новый менеджер ресурсов и сбрасывает её сразу. */
    private static final long CACHE_NANOS = 30_000_000_000L;

    /** Сбрасывает кэш (после {@code /aul blueprint import}). */
    public static void invalidate() { cached = null; }

    public static LoadResult load(ResourceManager resources) {
        var current = cached;
        long now = System.nanoTime();
        if (current != null && current.resources() == resources && now - current.loadedAt() < CACHE_NANOS) return current.result();
        var result = read(resources);
        cached = new Cached(resources, now, result);
        return result;
    }

    private static LoadResult read(ResourceManager resources) {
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
        loadServerDirectory(blueprints, errors);
        return new LoadResult(blueprints, errors);
    }

    private static void loadServerDirectory(Map<String, ResolvedBlueprint> blueprints, Map<String, String> errors) {
        var root = serverDirectory;
        if (root == null || !java.nio.file.Files.isDirectory(root)) return;
        try (var files = java.nio.file.Files.walk(root, 8)) {
            for (var file : files.filter(path -> path.toString().endsWith(SUFFIX)).sorted().toList()) {
                var relative = root.relativize(file);
                if (relative.getNameCount() < 2) continue;
                String namespace = relative.getName(0).toString();
                String path = relative.subpath(1, relative.getNameCount()).toString().replace(java.io.File.separatorChar, '/');
                String id = namespace + ":" + path.substring(0, path.length() - SUFFIX.length());
                if (blueprints.containsKey(id)) continue;
                try {
                    blueprints.put(id, BlueprintResolver.resolve(BlueprintParser.parse(id, java.nio.file.Files.readString(file))));
                } catch (IOException | BlueprintFormatException exception) {
                    errors.put(id, exception.getMessage());
                }
            }
        } catch (IOException exception) {
            errors.put("server:" + root, exception.getMessage());
        }
    }
}
