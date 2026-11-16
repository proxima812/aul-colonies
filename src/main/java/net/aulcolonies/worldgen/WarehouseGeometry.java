package net.aulcolonies.worldgen;

import java.util.List;

/** Оригинальная геометрия; повороты без отражений сохраняют сторону двойного сундука. */
public final class WarehouseGeometry {
    public static final int SIZE = 7;
    public static final int HEIGHT = 5;
    private static final List<Chest> CHESTS = List.of(
            new Chest(new Cell(1, 1, 1), Facing.EAST, true, 0), new Chest(new Cell(1, 1, 2), Facing.EAST, false, 0),
            new Chest(new Cell(1, 1, 4), Facing.EAST, true, 1), new Chest(new Cell(1, 1, 5), Facing.EAST, false, 1),
            new Chest(new Cell(5, 1, 2), Facing.WEST, true, 2), new Chest(new Cell(5, 1, 1), Facing.WEST, false, 2),
            new Chest(new Cell(5, 1, 5), Facing.WEST, true, 3), new Chest(new Cell(5, 1, 4), Facing.WEST, false, 3));

    private WarehouseGeometry() {}

    public static Cell rotate(Cell cell, int turns) {
        return switch (Math.floorMod(turns, 4)) {
            case 0 -> cell;
            case 1 -> new Cell(SIZE - 1 - cell.z, cell.y, cell.x);
            case 2 -> new Cell(SIZE - 1 - cell.x, cell.y, SIZE - 1 - cell.z);
            default -> new Cell(cell.z, cell.y, SIZE - 1 - cell.x);
        };
    }

    public static List<Chest> chests(int turns) {
        return CHESTS.stream().map(chest -> new Chest(rotate(chest.cell, turns), chest.facing.rotate(turns), chest.left, chest.pair)).toList();
    }

    public record Cell(int x, int y, int z) {
        public Cell offset(int x, int y, int z) { return new Cell(this.x + x, this.y + y, this.z + z); }
    }

    public enum Facing {
        NORTH(0, -1), EAST(1, 0), SOUTH(0, 1), WEST(-1, 0);
        public final int dx;
        public final int dz;
        Facing(int dx, int dz) { this.dx = dx; this.dz = dz; }
        public Facing rotate(int turns) { return values()[Math.floorMod(ordinal() + turns, 4)]; }
    }

    public record Chest(Cell cell, Facing facing, boolean left, int pair) {
        public Cell partner() {
            var direction = facing.rotate(left ? 1 : -1);
            return cell.offset(direction.dx, 0, direction.dz);
        }
    }
}
