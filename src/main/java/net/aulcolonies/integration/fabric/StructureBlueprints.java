package net.aulcolonies.integration.fabric;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.aulcolonies.construction.BlueprintFormatException;
import net.aulcolonies.construction.BlueprintParser;
import net.aulcolonies.construction.BlueprintResolver;
import net.aulcolonies.construction.ResolvedBlueprint;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Чертёж из структуры ванильного структурного блока: игрок строит дом в игре, сохраняет его структурным блоком, а команда
 * {@code /aul blueprint import} превращает структуру в текстовый чертёж мода (format 1). Пустые клетки структуры и
 * структурная пустота становятся воздухом; структурные блоки и блоки-шарниры — тоже. Содержимое сундуков не переносится:
 * мод строит только из реальных материалов.
 */
public final class StructureBlueprints {
    /** Видимые символы палитры, кроме точки (воздух). */
    private static final String SYMBOLS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789#$%&*+-/:;<=>?@^_~|!',()[]{}";

    private StructureBlueprints() {}

    /** Текст чертежа format 1; бросает {@link BlueprintFormatException}, если структура не умещается в формат. */
    public static String toJson(StructureTemplate template, String description) {
        var size = template.getSize();
        if (size.getX() < 1 || size.getY() < 1 || size.getZ() < 1) throw new BlueprintFormatException("структура пуста");
        var nbt = template.save(new CompoundTag());
        var paletteTag = nbt.getListOrEmpty("palette");
        var states = new ArrayList<BlockState>();
        for (int index = 0; index < paletteTag.size(); index++) {
            states.add(NbtUtils.readBlockState(BuiltInRegistries.BLOCK, paletteTag.getCompoundOrEmpty(index)));
        }
        var grid = new BlockState[size.getY()][size.getZ()][size.getX()];
        var blocks = nbt.getListOrEmpty("blocks");
        for (int index = 0; index < blocks.size(); index++) {
            var block = blocks.getCompoundOrEmpty(index);
            var pos = block.getListOrEmpty("pos");
            int x = pos.getIntOr(0, -1), y = pos.getIntOr(1, -1), z = pos.getIntOr(2, -1);
            int state = block.getIntOr("state", -1);
            if (x < 0 || y < 0 || z < 0 || x >= size.getX() || y >= size.getY() || z >= size.getZ() || state < 0 || state >= states.size()) continue;
            grid[y][z][x] = states.get(state);
        }
        var symbols = new LinkedHashMap<String, Character>();
        var layers = new JsonArray();
        for (int y = 0; y < size.getY(); y++) {
            var layer = new JsonArray();
            for (int z = 0; z < size.getZ(); z++) {
                var row = new StringBuilder();
                for (int x = 0; x < size.getX(); x++) row.append(symbol(grid[y][z][x], symbols));
                layer.add(row.toString());
            }
            layers.add(layer);
        }
        var root = new JsonObject();
        root.addProperty("format", BlueprintParser.FORMAT);
        root.addProperty("description", description);
        var sizeJson = new JsonObject();
        sizeJson.addProperty("x", size.getX());
        sizeJson.addProperty("y", size.getY());
        sizeJson.addProperty("z", size.getZ());
        root.add("size", sizeJson);
        var palette = new JsonObject();
        palette.addProperty(".", "minecraft:air");
        for (var entry : symbols.entrySet()) palette.addProperty(String.valueOf(entry.getValue()), entry.getKey());
        root.add("palette", palette);
        root.add("layers", layers);
        return new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root) + "\n";
    }

    private static char symbol(BlockState state, Map<String, Character> symbols) {
        if (state == null || state.isAir() || state.is(Blocks.STRUCTURE_VOID) || state.is(Blocks.STRUCTURE_BLOCK) || state.is(Blocks.JIGSAW)) return '.';
        var spec = BlockStateParser.serialize(state);
        var existing = symbols.get(spec);
        if (existing != null) return existing;
        if (symbols.size() >= SYMBOLS.length()) throw new BlueprintFormatException("в структуре больше " + SYMBOLS.length() + " разных блоков");
        char next = SYMBOLS.charAt(symbols.size());
        symbols.put(spec, next);
        return next;
    }

    /** Проверка текста тем же разбором и разрешением, что у библиотеки. */
    public static ResolvedBlueprint validate(String id, String json) {
        return BlueprintResolver.resolve(BlueprintParser.parse(id, json));
    }

    /** Список для команды: ID и число кроватей. */
    public static List<String> describe(Map<String, ResolvedBlueprint> blueprints) {
        var lines = new ArrayList<String>();
        blueprints.forEach((id, blueprint) -> {
            int beds = VillageDevelopment.beds(blueprint);
            var size = blueprint.blueprint();
            lines.add(id + " — " + size.sizeX() + "×" + size.sizeY() + "×" + size.sizeZ() + (beds > 0 ? ", кроватей " + beds : ""));
        });
        return lines;
    }
}
