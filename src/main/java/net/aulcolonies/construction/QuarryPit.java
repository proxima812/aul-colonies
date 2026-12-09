package net.aulcolonies.construction;

import java.util.ArrayList;
import java.util.List;

/**
 * Котлован карьера (A28): квадрат {@code size × size} с северо-западным углом {@code (x, z)}, который снимается
 * слоями сверху вниз. Слой {@code k} — квадрат, суженный на {@code k} блоков с каждой стороны, и снимается до высоты
 * {@code top − k}: так у котлована остаются ступени высотой в блок, по которым житель спускается и выходит без лестниц.
 * Чистая геометрия без мира игры; клетки слоя — в детерминированном порядке (ряды с севера, в ряду с запада).
 */
public record QuarryPit(int x, int z, int top, int size, int depth) {
    public QuarryPit {
        if (size < 1 || depth < 1) throw new IllegalArgumentException("Quarry size and depth must be positive");
        if (depth > (size + 1) / 2) throw new IllegalArgumentException("Quarry depth " + depth + " does not fit size " + size);
    }

    /** Колонка карьера: её верх снимается до {@code floor} (блоки с {@code y >= floor} — выемка этого слоя). */
    public record Column(int x, int z, int floor) {}

    /** Колонки слоя {@code k}: суженный квадрат, пол — {@code top − k}. */
    public List<Column> layer(int k) {
        if (k < 0 || k >= depth) throw new IndexOutOfBoundsException("Layer " + k + " of " + depth);
        var result = new ArrayList<Column>();
        for (int dz = k; dz < size - k; dz++) {
            for (int dx = k; dx < size - k; dx++) result.add(new Column(x + dx, z + dz, top - k));
        }
        return result;
    }

    /** Колонка внутри квадрата карьера (любого слоя). */
    public boolean contains(int blockX, int blockZ) {
        return blockX >= x && blockX < x + size && blockZ >= z && blockZ < z + size;
    }

    /** Сколько блоков снимается со всех слоёв при ровной поверхности на высоте {@code top}. */
    public long volume() {
        long total = 0;
        for (int k = 0; k < depth; k++) total += (long) (size - 2 * k) * (size - 2 * k);
        return total;
    }
}
