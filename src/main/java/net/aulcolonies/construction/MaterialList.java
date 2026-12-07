package net.aulcolonies.construction;

import java.util.Collections;
import java.util.List;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/** Список материалов чертежа: предмет → количество, плюс блоки, которые нельзя получить предметом. */
public record MaterialList(SortedMap<String, Integer> items, SortedSet<String> unobtainable) {
    public MaterialList {
        items = Collections.unmodifiableSortedMap(new TreeMap<>(items));
        unobtainable = Collections.unmodifiableSortedSet(new TreeSet<>(unobtainable));
    }

    public static MaterialList of(Blueprint blueprint, List<BlockTraits> traits) {
        if (traits.size() != blueprint.palette().size()) throw new IllegalArgumentException("traits must match palette");
        long[] uses = new long[traits.size()];
        for (int y = 0; y < blueprint.sizeY(); y++) {
            for (int z = 0; z < blueprint.sizeZ(); z++) {
                for (int x = 0; x < blueprint.sizeX(); x++) uses[blueprint.paletteIndex(x, y, z)]++;
            }
        }
        var items = new TreeMap<String, Integer>();
        var unobtainable = new TreeSet<String>();
        for (int index = 0; index < uses.length; index++) {
            if (uses[index] == 0) continue;
            var trait = traits.get(index);
            if (!trait.obtainable()) {
                unobtainable.add(blueprint.palette().get(index).toString());
            } else if (trait.count() > 0) {
                items.merge(trait.item(), Math.toIntExact(uses[index] * trait.count()), Integer::sum);
            }
        }
        return new MaterialList(items, unobtainable);
    }

    public int total() { return items.values().stream().mapToInt(Integer::intValue).sum(); }
}
