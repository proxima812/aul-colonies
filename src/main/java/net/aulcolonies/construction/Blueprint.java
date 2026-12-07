package net.aulcolonies.construction;

import java.util.List;
import java.util.Objects;

/** Неизменяемый чертёж: размеры, палитра и индекс палитры каждой клетки (x меняется быстрее всего, затем z, затем y). */
public final class Blueprint {
    public static final int MAX_HORIZONTAL = 48;
    public static final int MAX_HEIGHT = 32;
    public static final int MAX_PALETTE = 64;

    private final String id;
    private final int sizeX;
    private final int sizeY;
    private final int sizeZ;
    private final List<BlockSpec> palette;
    private final byte[] cells;

    public Blueprint(String id, int sizeX, int sizeY, int sizeZ, List<BlockSpec> palette, byte[] cells) {
        this.id = Objects.requireNonNull(id);
        checkSize(id, sizeX, sizeY, sizeZ);
        if (palette.isEmpty() || palette.size() > MAX_PALETTE) {
            throw new BlueprintFormatException(id + ": palette must have 1.." + MAX_PALETTE + " entries");
        }
        if (cells.length != sizeX * sizeY * sizeZ) throw new BlueprintFormatException(id + ": cell count does not match size");
        for (byte cell : cells) {
            if (cell < 0 || cell >= palette.size()) throw new BlueprintFormatException(id + ": cell refers to missing palette entry " + cell);
        }
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
        this.palette = List.copyOf(palette);
        this.cells = cells.clone();
    }

    static void checkSize(String id, int sizeX, int sizeY, int sizeZ) {
        if (sizeX < 1 || sizeZ < 1 || sizeY < 1 || sizeX > MAX_HORIZONTAL || sizeZ > MAX_HORIZONTAL || sizeY > MAX_HEIGHT) {
            throw new BlueprintFormatException(id + ": size " + sizeX + "x" + sizeY + "x" + sizeZ + " is outside 1.."
                    + MAX_HORIZONTAL + " horizontally or 1.." + MAX_HEIGHT + " vertically");
        }
    }

    public String id() { return id; }
    public int sizeX() { return sizeX; }
    public int sizeY() { return sizeY; }
    public int sizeZ() { return sizeZ; }
    public List<BlockSpec> palette() { return palette; }

    public int paletteIndex(int x, int y, int z) {
        if (x < 0 || y < 0 || z < 0 || x >= sizeX || y >= sizeY || z >= sizeZ) throw new IndexOutOfBoundsException(x + "," + y + "," + z);
        return cells[(y * sizeZ + z) * sizeX + x];
    }

    public BlockSpec blockAt(int x, int y, int z) { return palette.get(paletteIndex(x, y, z)); }
}
