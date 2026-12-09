package net.aulcolonies.construction;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BlueprintParserTest {
    static final String TINY = """
            {"format": 1, "size": {"x": 3, "y": 2, "z": 2},
             "palette": {".": "minecraft:air", "S": "stone", "D": "minecraft:oak_door[half=lower,facing=north]"},
             "layers": [["SSS", "SDS"], ["...", ".S."]]}""";

    @Test void parsesLayersRowsAndPaletteInDeclaredOrder() {
        var blueprint = BlueprintParser.parse("test:tiny", TINY);
        assertEquals(3, blueprint.sizeX());
        assertEquals(2, blueprint.sizeY());
        assertEquals(2, blueprint.sizeZ());
        assertEquals("minecraft:stone", blueprint.blockAt(0, 0, 0).id());
        assertEquals("minecraft:oak_door[facing=north,half=lower]", blueprint.blockAt(1, 0, 1).toString());
        assertTrue(blueprint.blockAt(0, 1, 0).isAir());
        assertEquals("minecraft:stone", blueprint.blockAt(1, 1, 1).id());
        assertEquals(Map.of("facing", "north", "half", "lower"), blueprint.blockAt(1, 0, 1).properties());
    }

    @Test void rejectsStructuralErrorsWithLocation() {
        assertError("expected 2 layers", TINY.replace("[\"...\", \".S.\"]]", "]").replace("], ]", "]]"));
        assertError("row 1 expected length 3", TINY.replace("\"SDS\"", "\"SD\""));
        assertError("layer 0 expected 2 rows", TINY.replace("[\"SSS\", \"SDS\"]", "[\"SSS\"]"));
        assertError("unknown palette symbol 'X' at 1,1,1", TINY.replace("\".S.\"", "\".X.\""));
        assertError("is outside", TINY.replace("\"x\": 3", "\"x\": 49"));
        assertError("is outside", TINY.replace("\"y\": 2", "\"y\": 0"));
        assertError("unknown field 'extra'", TINY.replace("{\"format\": 1,", "{\"format\": 1, \"extra\": true,"));
        assertError("unsupported format 2", TINY.replace("\"format\": 1", "\"format\": 2"));
        assertError("'format' must be an integer", TINY.replace("\"format\": 1", "\"format\": 1.5"));
        assertError("must be one visible character", TINY.replace("\"S\": \"stone\"", "\"SS\": \"stone\""));
        assertError("invalid property", TINY.replace("half=lower", "half"));
        assertError("invalid block id", TINY.replace("\"stone\"", "\"Stone!\""));
        assertError("invalid JSON", TINY.replace("]]}", "]],}"));
        assertError("root must be an object", "[]");
    }

    @Test void blockSpecRoundTripsAndRejectsDuplicates() {
        var spec = BlockSpec.parse("oak_log[axis=y]");
        assertEquals("minecraft:oak_log[axis=y]", spec.toString());
        assertEquals(spec, BlockSpec.parse(spec.toString()));
        assertThrows(BlueprintFormatException.class, () -> BlockSpec.parse("minecraft:oak_log[axis=y,axis=x]"));
        assertThrows(BlueprintFormatException.class, () -> BlockSpec.parse("minecraft:oak_log[axis=y"));
    }

    @Test void bundledCottageParsesWithTwoBedsAndExpectedMaterials() throws IOException {
        var blueprint = BlueprintParser.parse("aul_colonies:small_cottage", cottage());
        assertEquals(7, blueprint.sizeX());
        assertEquals(6, blueprint.sizeY());
        assertEquals(7, blueprint.sizeZ());
        int bedHeads = 0;
        for (int y = 0; y < blueprint.sizeY(); y++) {
            for (int z = 0; z < blueprint.sizeZ(); z++) {
                for (int x = 0; x < blueprint.sizeX(); x++) {
                    var spec = blueprint.blockAt(x, y, z);
                    if (spec.id().endsWith("_bed") && "head".equals(spec.properties().get("part"))) bedHeads++;
                }
            }
        }
        assertEquals(2, bedHeads);
        var materials = MaterialList.of(blueprint, blueprint.palette().stream().map(BlueprintParserTest::vanillaLikeTraits).toList());
        assertEquals(Map.ofEntries(Map.entry("minecraft:oak_log", 16), Map.entry("minecraft:cobblestone", 20),
                Map.entry("minecraft:spruce_planks", 74), Map.entry("minecraft:oak_planks", 52), Map.entry("minecraft:glass_pane", 6),
                Map.entry("minecraft:spruce_slab", 25), Map.entry("minecraft:crafting_table", 1), Map.entry("minecraft:oak_door", 1),
                Map.entry("minecraft:white_bed", 1), Map.entry("minecraft:red_bed", 1), Map.entry("minecraft:torch", 3)), materials.items());
        assertEquals(200, materials.total());
    }

    /** A31: мастерская с двумя печами и верстаком; материалы — дерево и печи (печь — из булыжника у ремесленника). */
    @Test void bundledWorkshopParsesWithTwoFurnaces() throws IOException {
        String json;
        try (var stream = BlueprintParserTest.class.getResourceAsStream("/data/aul_colonies/blueprints/small_workshop.json")) {
            assertNotNull(stream, "bundled workshop must be on the classpath");
            json = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        var blueprint = BlueprintParser.parse("aul_colonies:small_workshop", json);
        assertEquals(5, blueprint.sizeX());
        assertEquals(4, blueprint.sizeY());
        assertEquals(5, blueprint.sizeZ());
        var materials = MaterialList.of(blueprint, blueprint.palette().stream().map(BlueprintParserTest::vanillaLikeTraits).toList());
        assertEquals(2, materials.items().get("minecraft:furnace"));
        assertEquals(1, materials.items().get("minecraft:crafting_table"));
        assertEquals(1, materials.items().get("minecraft:oak_door"));
        assertEquals(25, materials.items().get("minecraft:oak_slab"));
    }

    static String cottage() throws IOException {
        try (var stream = BlueprintParserTest.class.getResourceAsStream("/data/aul_colonies/blueprints/small_cottage.json")) {
            assertNotNull(stream, "bundled blueprint must be on the classpath");
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Упрощённая копия правил {@code BlueprintResolver} без реестра; реальные правила проверяет Game Test. */
    static BlockTraits vanillaLikeTraits(BlockSpec spec) {
        if (spec.isAir()) return BlockTraits.AIR;
        boolean dependent = spec.id().endsWith("_door") || spec.id().endsWith("_bed") || spec.id().endsWith("torch");
        var stage = dependent ? PlacementStage.DEPENDENT : PlacementStage.STRUCTURE;
        if ("upper".equals(spec.properties().get("half")) || "head".equals(spec.properties().get("part"))) return BlockTraits.free(stage);
        return BlockTraits.of(stage, spec.id().replace("wall_torch", "torch"), "double".equals(spec.properties().get("type")) ? 2 : 1);
    }

    private static void assertError(String expected, String json) {
        var error = assertThrows(BlueprintFormatException.class, () -> BlueprintParser.parse("test:bad", json));
        assertTrue(error.getMessage().contains(expected), () -> "Expected '" + expected + "' in: " + error.getMessage());
        assertTrue(error.getMessage().startsWith("test:bad"), error::getMessage);
    }
}
