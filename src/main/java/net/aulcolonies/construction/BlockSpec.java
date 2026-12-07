package net.aulcolonies.construction;

import java.util.Collections;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Состояние блока в палитре: {@code namespace:path[key=value,...]}. Синтаксис проверяется без обращения к реестрам. */
public record BlockSpec(String id, SortedMap<String, String> properties) {
    public static final String AIR = "minecraft:air";
    private static final Pattern ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    private static final Pattern NAME = Pattern.compile("[a-z0-9_]+");

    public BlockSpec {
        properties = Collections.unmodifiableSortedMap(new TreeMap<>(properties));
    }

    public static BlockSpec parse(String text) {
        if (text == null || text.isBlank()) throw new BlueprintFormatException("empty block state");
        int open = text.indexOf('[');
        String id = open < 0 ? text : text.substring(0, open);
        if (!id.contains(":")) id = "minecraft:" + id;
        if (!ID.matcher(id).matches()) throw new BlueprintFormatException("invalid block id '" + text + "'");
        var properties = new TreeMap<String, String>();
        if (open >= 0) {
            if (!text.endsWith("]")) throw new BlueprintFormatException("unclosed properties in '" + text + "'");
            String body = text.substring(open + 1, text.length() - 1);
            if (!body.isEmpty()) {
                for (String pair : body.split(",", -1)) {
                    int eq = pair.indexOf('=');
                    String key = eq <= 0 ? "" : pair.substring(0, eq);
                    String value = eq <= 0 ? "" : pair.substring(eq + 1);
                    if (!NAME.matcher(key).matches() || !NAME.matcher(value).matches()) {
                        throw new BlueprintFormatException("invalid property '" + pair + "' in '" + text + "'");
                    }
                    if (properties.put(key, value) != null) {
                        throw new BlueprintFormatException("duplicate property '" + key + "' in '" + text + "'");
                    }
                }
            }
        }
        return new BlockSpec(id, properties);
    }

    public boolean isAir() { return AIR.equals(id); }

    @Override public String toString() {
        if (properties.isEmpty()) return id;
        var builder = new StringBuilder(id).append('[');
        properties.forEach((key, value) -> builder.append(key).append('=').append(value).append(','));
        builder.setCharAt(builder.length() - 1, ']');
        return builder.toString();
    }
}
