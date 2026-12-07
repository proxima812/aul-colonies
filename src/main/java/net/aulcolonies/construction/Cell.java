package net.aulcolonies.construction;

/** Локальная клетка чертежа или смещение от точки установки. */
public record Cell(int x, int y, int z) {
    public Cell offset(int dx, int dy, int dz) { return new Cell(x + dx, y + dy, z + dz); }
}
