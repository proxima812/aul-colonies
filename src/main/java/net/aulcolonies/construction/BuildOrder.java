package net.aulcolonies.construction;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Порядок установки блоков чертежа; чистая функция над чертежом, преобразованием и свойствами палитры. */
public final class BuildOrder {
    private BuildOrder() {}

    /** Один шаг: клетка уже в преобразованных координатах относительно точки установки. */
    public record Step(Cell target, int paletteIndex, PlacementStage stage) {}

    public static List<Step> steps(Blueprint blueprint, BlueprintTransform transform, List<BlockTraits> traits) {
        if (traits.size() != blueprint.palette().size()) throw new IllegalArgumentException("traits must match palette");
        int sizeX = transform.sizeX(blueprint);
        var steps = new ArrayList<Step>(blueprint.sizeX() * blueprint.sizeY() * blueprint.sizeZ());
        for (int y = 0; y < blueprint.sizeY(); y++) {
            for (int z = 0; z < blueprint.sizeZ(); z++) {
                for (int x = 0; x < blueprint.sizeX(); x++) {
                    int index = blueprint.paletteIndex(x, y, z);
                    steps.add(new Step(transform.apply(new Cell(x, y, z), blueprint), index, traits.get(index).stage()));
                }
            }
        }
        // Расчистка сверху вниз (ничего не падает на рабочего), установка — снизу вверх, чтобы у каждого слоя была опора.
        Comparator<Step> order = Comparator.<Step>comparingInt(step -> step.stage().ordinal())
                .thenComparingInt(step -> step.stage() == PlacementStage.CLEAR ? -step.target().y() : step.target().y())
                .thenComparingInt(step -> step.target().z() * sizeX + step.target().x());
        steps.sort(order);
        return List.copyOf(steps);
    }
}
