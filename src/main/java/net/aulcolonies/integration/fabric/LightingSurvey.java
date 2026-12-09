package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.Village;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Тёмные места территории для стражника: клетки над природной землёй, где свет блоков равен нулю — с 1.18 враждебные мобы
 * появляются только при нулевом свете блоков. Решётка с шагом {@link #STEP}: факел светит на 13 блоков по манхэттенскому
 * расстоянию, поэтому соседняя точка решётки после установки факела гаснет как кандидат. Только загруженные чанки.
 */
public final class LightingSurvey {
    public static final int STEP = 4;

    private LightingSurvey() {}

    /** Не больше {@code limit} мест, ближайшие к центру поселения первыми (затем по координатам). */
    public static List<BlockPos> darkSpots(ServerLevel level, Village village, int limit) {
        var center = village.center();
        int radius = village.radius();
        var spots = new ArrayList<BlockPos>();
        var torch = Blocks.TORCH.defaultBlockState();
        for (int x = center.x() - radius; x <= center.x() + radius; x += STEP) {
            for (int z = center.z() - radius; z <= center.z() + radius; z += STEP) {
                if (!CitizenController.inside(village, x, z)) continue;
                var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                if (chunk == null) continue;
                // ChunkAccess.getHeight — Y верхнего блока колонны, клетка для факела — над ним.
                int top = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1;
                var spot = new BlockPos(x, top, z);
                if (!natural(chunk.getBlockState(spot.below())) || !chunk.getBlockState(spot).isAir()) continue;
                if (level.getBrightness(LightLayer.BLOCK, spot) > 0 || !torch.canSurvive(level, spot)) continue;
                spots.add(spot);
            }
        }
        long cx = center.x(), cz = center.z();
        spots.sort(Comparator.comparingLong((BlockPos pos) -> (pos.getX() - cx) * (pos.getX() - cx) + (pos.getZ() - cz) * (pos.getZ() - cz))
                .thenComparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ));
        return List.copyOf(spots.subList(0, Math.min(limit, spots.size())));
    }

    /** Земля, на которую факел ставить уместно: не крыши, не грядки, не дорожки. */
    static boolean natural(BlockState ground) {
        return ground.is(BlockTags.DIRT) || ground.is(BlockTags.SAND) || ground.is(Blocks.GRAVEL)
                || ground.is(BlockTags.BASE_STONE_OVERWORLD) || ground.is(Blocks.SNOW_BLOCK);
    }

    /** Место всё ещё тёмное и пригодно для факела (проверка перед установкой). */
    static boolean stillDark(ServerLevel level, BlockPos spot) {
        return level.getBlockState(spot).isAir() && natural(level.getBlockState(spot.below()))
                && level.getBrightness(LightLayer.BLOCK, spot) == 0 && Blocks.TORCH.defaultBlockState().canSurvive(level, spot);
    }
}
