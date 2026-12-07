package net.aulcolonies.construction;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Читает оригинальный текстовый формат чертежа AUL Colonies (format 1).
 * Слои перечисляются снизу вверх; строка слоя — ряд по z (с севера на юг); символ строки — клетка по x (с запада на восток).
 * Проверяет синтаксис и размеры; существование блоков и свойств проверяет {@link BlueprintResolver} по реестру игры.
 */
public final class BlueprintParser {
    public static final int FORMAT = 1;
    private static final Gson GSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final Set<String> FIELDS = Set.of("format", "description", "size", "palette", "layers");

    private BlueprintParser() {}

    public static Blueprint parse(String id, String json) {
        JsonElement root;
        try {
            root = GSON.fromJson(json, JsonElement.class);
        } catch (JsonParseException exception) {
            throw new BlueprintFormatException(id + ": invalid JSON: " + exception.getMessage());
        }
        if (root == null || !root.isJsonObject()) throw new BlueprintFormatException(id + ": root must be an object");
        var object = root.getAsJsonObject();
        for (String key : object.keySet()) {
            if (!FIELDS.contains(key)) throw new BlueprintFormatException(id + ": unknown field '" + key + "'");
        }
        int format = integer(id, object, "format");
        if (format != FORMAT) throw new BlueprintFormatException(id + ": unsupported format " + format);
        var size = object(id, object, "size");
        int sizeX = integer(id, size, "x");
        int sizeY = integer(id, size, "y");
        int sizeZ = integer(id, size, "z");
        Blueprint.checkSize(id, sizeX, sizeY, sizeZ);

        var palette = new ArrayList<BlockSpec>();
        Map<Character, Integer> symbols = new HashMap<>();
        for (var entry : object(id, object, "palette").entrySet()) {
            String symbol = entry.getKey();
            if (symbol.length() != 1 || Character.isWhitespace(symbol.charAt(0))) {
                throw new BlueprintFormatException(id + ": palette key '" + symbol + "' must be one visible character");
            }
            if (!entry.getValue().isJsonPrimitive() || !entry.getValue().getAsJsonPrimitive().isString()) {
                throw new BlueprintFormatException(id + ": palette '" + symbol + "' must be a block state string");
            }
            try {
                palette.add(BlockSpec.parse(entry.getValue().getAsString()));
            } catch (BlueprintFormatException exception) {
                throw new BlueprintFormatException(id + ": palette '" + symbol + "': " + exception.getMessage());
            }
            symbols.put(symbol.charAt(0), palette.size() - 1);
        }
        if (palette.isEmpty() || palette.size() > Blueprint.MAX_PALETTE) {
            throw new BlueprintFormatException(id + ": palette must have 1.." + Blueprint.MAX_PALETTE + " entries");
        }

        var layers = array(id, object, "layers");
        if (layers.size() != sizeY) throw new BlueprintFormatException(id + ": expected " + sizeY + " layers, got " + layers.size());
        byte[] cells = new byte[sizeX * sizeY * sizeZ];
        for (int y = 0; y < sizeY; y++) {
            if (!layers.get(y).isJsonArray()) throw new BlueprintFormatException(id + ": layer " + y + " must be an array of rows");
            var rows = layers.get(y).getAsJsonArray();
            if (rows.size() != sizeZ) throw new BlueprintFormatException(id + ": layer " + y + " expected " + sizeZ + " rows, got " + rows.size());
            for (int z = 0; z < sizeZ; z++) {
                var row = rows.get(z);
                if (!row.isJsonPrimitive() || !row.getAsJsonPrimitive().isString()) {
                    throw new BlueprintFormatException(id + ": layer " + y + " row " + z + " must be a string");
                }
                String text = row.getAsString();
                if (text.length() != sizeX) {
                    throw new BlueprintFormatException(id + ": layer " + y + " row " + z + " expected length " + sizeX + ", got " + text.length());
                }
                for (int x = 0; x < sizeX; x++) {
                    Integer index = symbols.get(text.charAt(x));
                    if (index == null) {
                        throw new BlueprintFormatException(id + ": unknown palette symbol '" + text.charAt(x) + "' at " + x + "," + y + "," + z);
                    }
                    cells[(y * sizeZ + z) * sizeX + x] = (byte) (int) index;
                }
            }
        }
        return new Blueprint(id, sizeX, sizeY, sizeZ, palette, cells);
    }

    private static int integer(String id, JsonObject object, String field) {
        var value = object.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new BlueprintFormatException(id + ": '" + field + "' must be an integer");
        }
        double number = value.getAsDouble();
        if (number != Math.rint(number) || Math.abs(number) > 1_000_000) {
            throw new BlueprintFormatException(id + ": '" + field + "' must be an integer");
        }
        return (int) number;
    }

    private static JsonObject object(String id, JsonObject object, String field) {
        var value = object.get(field);
        if (value == null || !value.isJsonObject()) throw new BlueprintFormatException(id + ": '" + field + "' must be an object");
        return value.getAsJsonObject();
    }

    private static JsonArray array(String id, JsonObject object, String field) {
        var value = object.get(field);
        if (value == null || !value.isJsonArray()) throw new BlueprintFormatException(id + ": '" + field + "' must be an array");
        return value.getAsJsonArray();
    }
}
