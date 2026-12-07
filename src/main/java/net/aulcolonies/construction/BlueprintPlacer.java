package net.aulcolonies.construction;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;

import java.util.List;

/**
 * Прямая установка чертежа и проверка площадки в мире. Предметы не расходуются: это инструмент проверки формата
 * и будущая финальная операция строителя, а не замена ему. Перед вызовом {@link #place} площадку проверяет вызывающий.
 */
public final class BlueprintPlacer {
    private BlueprintPlacer() {}

    public static BlockPos worldPos(BlockPos origin, Cell offset) { return origin.offset(offset.x(), offset.y(), offset.z()); }

    /** Ставит блоки в порядке {@link BuildOrder} без обновления соседей (как ванильная установка структур); возвращает число изменённых клеток. */
    public static int place(ServerLevel level, BlockPos origin, ResolvedBlueprint blueprint, BlueprintTransform transform) {
        int changed = 0;
        for (var step : blueprint.steps(transform)) {
            var pos = worldPos(origin, step.target());
            var state = blueprint.state(step.paletteIndex(), transform);
            if (level.getBlockState(pos) == state) continue;
            if (level.setBlock(pos, state, Block.UPDATE_CLIENTS)) changed++;
        }
        return changed;
    }

    public static SiteCheck.Report checkSite(ServerLevel level, BlockPos origin, ResolvedBlueprint blueprint, BlueprintTransform transform,
                                             List<SiteCheck.Box> reserved) {
        return SiteCheck.check(blueprint.blueprint(), transform, blueprint.traits(), offset -> ground(level, worldPos(origin, offset)), reserved);
    }

    public static SiteCheck.Ground ground(ServerLevel level, BlockPos pos) {
        var state = level.getBlockState(pos);
        if (state.isAir() || state.canBeReplaced()) return SiteCheck.Ground.EMPTY;
        if (state.hasBlockEntity() || state.getDestroySpeed(level, pos) < 0) return SiteCheck.Ground.PROTECTED;
        return state.isFaceSturdy(level, pos, Direction.UP) ? SiteCheck.Ground.SOLID : SiteCheck.Ground.OBSTACLE;
    }
}
