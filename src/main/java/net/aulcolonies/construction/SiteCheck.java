package net.aulcolonies.construction;

import java.util.ArrayList;
import java.util.List;

/**
 * Проверка площадки как чистая функция: мир передаётся через {@link SiteView}, координаты — смещения от точки установки.
 * Расчищаемые блоки допустимы (их снимет этап {@link PlacementStage#CLEAR}); защищённые блоки, занятые участки
 * и отсутствие опоры под нижним слоем делают площадку непригодной.
 */
public final class SiteCheck {
    private SiteCheck() {}

    public enum Ground {
        /** Воздух или заменяемый блок (трава, снег-слой, вода). */
        EMPTY,
        /** Обычный блок с прочной верхней гранью: опора, внутри объёма — расчистка. */
        SOLID,
        /** Обычный блок без прочной верхней грани: не опора, внутри объёма — расчистка. */
        OBSTACLE,
        /** Неразрушаемый блок или блок с содержимым (сундук и т.п.): строить нельзя. */
        PROTECTED
    }

    @FunctionalInterface
    public interface SiteView {
        Ground at(Cell offset);
    }

    /** Занятый объём (склад, другая постройка) в тех же координатах, границы включительно. */
    public record Box(Cell min, Cell max) {
        public Box {
            if (min.x() > max.x() || min.y() > max.y() || min.z() > max.z()) throw new IllegalArgumentException("min must not exceed max");
        }

        public boolean intersects(Box other) {
            return min.x() <= other.max.x() && max.x() >= other.min.x()
                    && min.y() <= other.max.y() && max.y() >= other.min.y()
                    && min.z() <= other.max.z() && max.z() >= other.min.z();
        }
    }

    public record Report(List<Cell> obstructions, List<Cell> protectedCells, List<Cell> unsupported, List<Box> reservedOverlaps) {
        public Report {
            obstructions = List.copyOf(obstructions);
            protectedCells = List.copyOf(protectedCells);
            unsupported = List.copyOf(unsupported);
            reservedOverlaps = List.copyOf(reservedOverlaps);
        }

        public boolean suitable() { return protectedCells.isEmpty() && unsupported.isEmpty() && reservedOverlaps.isEmpty(); }
    }

    public static Box bounds(Blueprint blueprint, BlueprintTransform transform) {
        return new Box(new Cell(0, 0, 0), new Cell(transform.sizeX(blueprint) - 1, blueprint.sizeY() - 1, transform.sizeZ(blueprint) - 1));
    }

    public static Report check(Blueprint blueprint, BlueprintTransform transform, List<BlockTraits> traits, SiteView view, List<Box> reserved) {
        if (traits.size() != blueprint.palette().size()) throw new IllegalArgumentException("traits must match palette");
        var bounds = bounds(blueprint, transform);
        var overlaps = reserved.stream().filter(bounds::intersects).toList();
        var obstructions = new ArrayList<Cell>();
        var protectedCells = new ArrayList<Cell>();
        var unsupported = new ArrayList<Cell>();
        for (int y = 0; y < blueprint.sizeY(); y++) {
            for (int z = 0; z < blueprint.sizeZ(); z++) {
                for (int x = 0; x < blueprint.sizeX(); x++) {
                    var target = transform.apply(new Cell(x, y, z), blueprint);
                    switch (view.at(target)) {
                        case EMPTY -> { }
                        case SOLID, OBSTACLE -> obstructions.add(target);
                        case PROTECTED -> protectedCells.add(target);
                    }
                    boolean placesBlock = traits.get(blueprint.paletteIndex(x, y, z)).stage() != PlacementStage.CLEAR;
                    if (y == 0 && placesBlock && view.at(target.offset(0, -1, 0)) != Ground.SOLID) unsupported.add(target);
                }
            }
        }
        return new Report(obstructions, protectedCells, unsupported, overlaps);
    }
}
