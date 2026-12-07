package net.aulcolonies.construction;

/**
 * Отражение по оси X (запад↔восток), затем поворот по часовой стрелке на {@code turns}×90° вокруг вертикали.
 * Результат всегда лежит в [0, size) — точка установки остаётся северо-западным нижним углом.
 * Соответствует ванильным {@code Mirror.FRONT_BACK} и {@code Rotation.values()[turns]}.
 */
public record BlueprintTransform(int turns, boolean mirror) {
    public static final BlueprintTransform IDENTITY = new BlueprintTransform(0, false);

    public BlueprintTransform {
        turns = Math.floorMod(turns, 4);
    }

    public int sizeX(Blueprint blueprint) { return turns % 2 == 0 ? blueprint.sizeX() : blueprint.sizeZ(); }
    public int sizeZ(Blueprint blueprint) { return turns % 2 == 0 ? blueprint.sizeZ() : blueprint.sizeX(); }

    public Cell apply(Cell local, int sizeX, int sizeZ) {
        int x = mirror ? sizeX - 1 - local.x() : local.x();
        int z = local.z();
        return switch (turns) {
            case 0 -> new Cell(x, local.y(), z);
            case 1 -> new Cell(sizeZ - 1 - z, local.y(), x);
            case 2 -> new Cell(sizeX - 1 - x, local.y(), sizeZ - 1 - z);
            default -> new Cell(z, local.y(), sizeX - 1 - x);
        };
    }

    public Cell apply(Cell local, Blueprint blueprint) { return apply(local, blueprint.sizeX(), blueprint.sizeZ()); }
}
