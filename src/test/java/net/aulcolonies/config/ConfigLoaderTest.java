package net.aulcolonies.config;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConfigLoaderTest {
    @TempDir Path directory;
    private final List<String> warnings = new ArrayList<>();

    @Test void warehouseGenerationDefaultsOnButDisablesOnInvalidValueWithoutRewritingConfig() throws Exception {
        assertTrue(load("{}").worldGeneration().glassWarehouses());
        String content = "{\"worldGeneration\":{\"glassWarehouses\":true}}";
        assertTrue(load(content).worldGeneration().glassWarehouses());
        assertEquals(content, Files.readString(directory.resolve("aul_colonies.json")));
        assertFalse(load("{\"worldGeneration\":{\"glassWarehouses\":false}}").worldGeneration().glassWarehouses());
        String invalid = "{\"worldGeneration\":{\"glassWarehouses\":\"true\"}}";
        assertFalse(load(invalid).worldGeneration().glassWarehouses());
        assertEquals(invalid, Files.readString(directory.resolve("aul_colonies.json")));
        assertEquals(1, warnings.size());
        assertFalse(AulConfig.diagnosticDefaults().worldGeneration().glassWarehouses());
    }

    @Test void discoveryThresholdsAreAdditiveValidatedAndRespectBoundaries() throws Exception {
        var config = load("{\"villages\":{\"discoveryRadius\":8,\"minimumVillagers\":1,\"minimumBeds\":16}}");
        assertEquals(8, config.villages().discoveryRadius());
        assertEquals(1, config.villages().minimumVillagers());
        assertEquals(16, config.villages().minimumBeds());
        config = load("{\"villages\":{\"discoveryRadius\":65,\"minimumVillagers\":0,\"minimumBeds\":1.5}}");
        assertEquals(32, config.villages().discoveryRadius());
        assertEquals(2, config.villages().minimumVillagers());
        assertEquals(2, config.villages().minimumBeds());
        assertEquals(3, warnings.size());
        assertThrows(IllegalArgumentException.class, () -> new AulConfig.Villages(true, 100, 200, 7, 2, 2));
    }

    @Test void simulationAnchorsAreOffByDefaultAndInvalidValuesFallBackConservatively() throws Exception {
        var defaults = load("{}").simulation();
        assertFalse(defaults.keepActiveVillagesLoaded());
        assertEquals(4, defaults.maxLoadedVillages());
        assertEquals(4, defaults.ticketRadius());
        assertEquals(81, defaults.chunksPerAnchor());
        var config = load("{\"simulation\":{\"keepActiveVillagesLoaded\":true,\"maxLoadedVillages\":64,"
                + "\"tickingRadiusChunks\":0,\"maxLoadedChunks\":25}}").simulation();
        assertEquals(new AulConfig.Simulation(true, 64, 0, 25), config);
        assertEquals(25, config.chunksPerAnchor());
        String invalid = "{\"simulation\":{\"keepActiveVillagesLoaded\":\"yes\",\"maxLoadedVillages\":0,"
                + "\"tickingRadiusChunks\":5,\"maxLoadedChunks\":4097}}";
        assertEquals(AulConfig.Simulation.defaults(), load(invalid).simulation());
        assertEquals(invalid, Files.readString(directory.resolve("aul_colonies.json")));
        assertEquals(4, warnings.size());
        assertFalse(AulConfig.diagnosticDefaults().simulation().keepActiveVillagesLoaded());
    }

    @Test void builderQuotaDefaultsToTwoIsAdditiveAndValidated() throws Exception {
        assertEquals(2, load("{}").citizens().buildersPerVillage());
        assertEquals(2, load("{\"citizens\":{\"lumberjacksPerVillage\":2,\"farmersPerVillage\":3}}").citizens().buildersPerVillage(),
                "Old configs without the key get the default builder quota");
        assertEquals(0, load("{\"citizens\":{\"buildersPerVillage\":0}}").citizens().buildersPerVillage());
        assertEquals(4, load("{\"citizens\":{\"buildersPerVillage\":4}}").citizens().buildersPerVillage());
        assertTrue(warnings.isEmpty());
        for (String invalid : List.of("5", "-1", "1.5", "\"2\"", "true")) {
            String content = "{\"citizens\":{\"buildersPerVillage\":" + invalid + "}}";
            assertEquals(2, load(content).citizens().buildersPerVillage(), invalid);
            assertEquals(content, Files.readString(directory.resolve("aul_colonies.json")), "Invalid value must not be rewritten");
        }
        assertEquals(5, warnings.size());
        assertThrows(IllegalArgumentException.class, () -> new AulConfig.Citizens(true, 20, 1, 1, 5));
        assertEquals(new AulConfig.Citizens(true, 20, 1, 1, 1), new AulConfig.Citizens(true, 20, 1, 1));
        assertEquals(2, AulConfig.defaults().citizens().buildersPerVillage());
    }

    @Test void crafterQuotaDefaultsToTwoIsAdditiveAndValidated() throws Exception {
        assertEquals(2, load("{}").citizens().craftersPerVillage());
        assertEquals(2, load("{\"citizens\":{\"buildersPerVillage\":2}}").citizens().craftersPerVillage(),
                "Old configs without the key get the default crafter quota");
        assertEquals(0, load("{\"citizens\":{\"craftersPerVillage\":0}}").citizens().craftersPerVillage());
        assertEquals(4, load("{\"citizens\":{\"craftersPerVillage\":4}}").citizens().craftersPerVillage());
        assertTrue(warnings.isEmpty());
        for (String invalid : List.of("5", "-1", "\"2\"")) {
            assertEquals(2, load("{\"citizens\":{\"craftersPerVillage\":" + invalid + "}}").citizens().craftersPerVillage(), invalid);
        }
        assertEquals(3, warnings.size());
        assertThrows(IllegalArgumentException.class, () -> new AulConfig.Citizens(true, 20, 1, 1, 1, 5));
        assertEquals(new AulConfig.Citizens(true, 20, 1, 1, 1, 1), new AulConfig.Citizens(true, 20, 1, 1, 1));
    }

    @Test void courierQuotaDefaultsToTwoIsAdditiveAndValidated() throws Exception {
        assertEquals(2, load("{}").citizens().couriersPerVillage());
        assertEquals(2, load("{\"citizens\":{\"craftersPerVillage\":2}}").citizens().couriersPerVillage(),
                "Old configs without the key get the default courier quota");
        assertEquals(0, load("{\"citizens\":{\"couriersPerVillage\":0}}").citizens().couriersPerVillage());
        assertEquals(4, load("{\"citizens\":{\"couriersPerVillage\":4}}").citizens().couriersPerVillage());
        assertTrue(warnings.isEmpty());
        for (String invalid : List.of("5", "-1", "\"2\"")) {
            assertEquals(2, load("{\"citizens\":{\"couriersPerVillage\":" + invalid + "}}").citizens().couriersPerVillage(), invalid);
        }
        assertEquals(3, warnings.size());
        assertThrows(IllegalArgumentException.class, () -> new AulConfig.Citizens(true, 20, 1, 1, 1, 1, 5));
        assertEquals(new AulConfig.Citizens(true, 20, 1, 1, 1, 1, 1), new AulConfig.Citizens(true, 20, 1, 1, 1, 1));
        assertEquals(2, AulConfig.defaults().citizens().couriersPerVillage());
    }

    private AulConfig load(String content) throws Exception {
        Path file = directory.resolve("aul_colonies.json");
        Files.writeString(file, content);
        return new ConfigLoader(file, warnings::add).load();
    }

    @Test void createsDefaultFileOnFirstLoadAndReadsItAgain() throws Exception {
        Path file = directory.resolve("nested/aul_colonies.json");
        var loader = new ConfigLoader(file, warnings::add);
        AulConfig config = loader.load();
        assertTrue(config.general().enabled());
        assertEquals(100, config.villages().maxVillagesPerDimension());
        assertEquals(200, config.villages().discoveryIntervalTicks());
        assertEquals(20, config.citizens().maxUpdatesPerTick());
        assertFalse(config.construction().enabled());
        assertEquals(1, JsonParser.parseString(Files.readString(file)).getAsJsonObject().get("schemaVersion").getAsInt());
        assertEquals(config, loader.load());
        assertTrue(warnings.isEmpty());
    }

    @Test void missingFieldsUseDefaultsWhileKnownValuesAreRespected() throws Exception {
        var config = load("""
                {"general":{"enabled":false,"debugLogging":true},
                 "villages":{"maxVillagesPerDimension":12},
                 "citizens":{"maxUpdatesPerTick":7},"economy":{"enabled":false}}
                """);
        assertFalse(config.general().enabled());
        assertTrue(config.general().debugLogging());
        assertEquals(12, config.villages().maxVillagesPerDimension());
        assertEquals(200, config.villages().discoveryIntervalTicks());
        assertEquals(7, config.citizens().maxUpdatesPerTick());
        assertFalse(config.economy().enabled());
    }

    @Test void invalidNumbersAndBooleanTypesFallBackWithWarnings() throws Exception {
        var config = load("""
                {"general":{"enabled":"false"},
                 "villages":{"maxVillagesPerDimension":0,"discoveryIntervalTicks":72001},
                 "citizens":{"maxUpdatesPerTick":1.5}}
                """);
        assertTrue(config.general().enabled());
        assertEquals(100, config.villages().maxVillagesPerDimension());
        assertEquals(200, config.villages().discoveryIntervalTicks());
        assertEquals(20, config.citizens().maxUpdatesPerTick());
        assertEquals(4, warnings.size());
    }

    @Test void numericStringsAndHugeIntegersCannotBypassValidation() throws Exception {
        var config = load("""
                {"villages":{"maxVillagesPerDimension":"12","discoveryIntervalTicks":4294967496},
                 "citizens":{"maxUpdatesPerTick":1e100}}
                """);
        assertEquals(100, config.villages().maxVillagesPerDimension());
        assertEquals(200, config.villages().discoveryIntervalTicks());
        assertEquals(20, config.citizens().maxUpdatesPerTick());
        assertEquals(3, warnings.size());
    }

    @Test void supportedBoundaryValuesAreKept() throws Exception {
        var config = load("""
                {"villages":{"maxVillagesPerDimension":1000,"discoveryIntervalTicks":20},
                 "citizens":{"maxUpdatesPerTick":200}}
                """);
        assertEquals(1000, config.villages().maxVillagesPerDimension());
        assertEquals(20, config.villages().discoveryIntervalTicks());
        assertEquals(200, config.citizens().maxUpdatesPerTick());
        assertTrue(warnings.isEmpty());
    }

    @Test void malformedRootAndFutureSchemasDisableSimulationWithoutOverwriting() throws Exception {
        for (String content : List.of("{broken", "null", "[]", "{} trailing", "{unquoted:1}",
                "{\"schemaVersion\":2}", "{\"schemaVersion\":null}", "{\"schemaVersion\":\"1\"}")) {
            warnings.clear();
            var config = load(content);
            assertFalse(config.general().enabled(), content);
            assertEquals(content, Files.readString(directory.resolve("aul_colonies.json")));
            assertFalse(warnings.isEmpty(), content);
        }
    }

    @Test void invalidSectionUsesDefaultAndPreservesOriginalFile() throws Exception {
        String content = "{\"general\":null,\"citizens\":[],\"extension\":{\"future\":1}}";
        var config = load(content);
        assertTrue(config.general().enabled());
        assertEquals(20, config.citizens().maxUpdatesPerTick());
        assertEquals(2, warnings.size());
        assertEquals(content, Files.readString(directory.resolve("aul_colonies.json")));
    }

    @Test void unknownFieldsAreIgnoredWithoutRewriting() throws Exception {
        String content = "{\"general\":{\"enabled\":false},\"custom\":123}";
        assertFalse(load(content).general().enabled());
        assertEquals(content, Files.readString(directory.resolve("aul_colonies.json")));
        assertTrue(warnings.isEmpty());
    }

    @Test void inaccessibleConfigPathDisablesSimulationInsteadOfCrashing() throws Exception {
        Path parentFile = directory.resolve("not-a-directory");
        Files.writeString(parentFile, "preserve");
        var config = new ConfigLoader(parentFile.resolve("config.json"), warnings::add).load();
        assertFalse(config.general().enabled());
        assertEquals("preserve", Files.readString(parentFile));
        assertFalse(warnings.isEmpty());
    }

    @Test void configDirectoryIsNotTreatedAsMissingFile() throws Exception {
        var config = new ConfigLoader(directory, warnings::add).load();
        assertFalse(config.general().enabled());
        assertTrue(Files.isDirectory(directory));
        assertFalse(warnings.isEmpty());
    }

    @Test void firstWriteCannotReplaceAConfigCreatedAfterTheExistenceCheck() throws Exception {
        Path file = directory.resolve("aul_colonies.json");
        var loader = new ConfigLoader(file, warnings::add);
        // Моделируем появление пользовательского файла непосредственно перед записью defaults.
        String original = "{\"general\":{\"enabled\":false}}";
        Files.writeString(file, original);
        assertFalse(loader.writeDefaultsIfAbsent(AulConfig.defaults()));
        assertEquals(original, Files.readString(file));
        assertFalse(loader.load().general().enabled());
    }
}
