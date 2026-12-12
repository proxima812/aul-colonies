package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.Village;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.block.Blocks;

/**
 * Колокол у центра поселения (P11). Дочернее поселение регистрируется без колокола; пока его нет, нет сводки у колокола и
 * ванильной точки сбора. Колокол ищется по ванильной точке интереса {@code meeting} в {@link #REACH} блоках от центра
 * (колокол, поставленный игроком или жителем, регистрируется ею сам); нужные чанки должны быть уже загружены — иначе ответ
 * «не знаю» и мир не трогается.
 */
final class BellPost {
    /** Колокол считается стоящим «у центра», если он не дальше этого расстояния по горизонтали и 16 блоков по вертикали. */
    static final int REACH = 12;

    private BellPost() {}

    /** Дочернему поселению, основанному модом (P11), нужен колокол: метка основания есть, а колокола у центра нет. */
    static boolean needed(ServerLevel level, Village village) {
        return VillageFounding.founded(level, village) && missing(level, village);
    }

    /** Колокола у центра нет; {@code false} также, когда чанки вокруг центра не загружены и ответить нельзя. */
    static boolean missing(ServerLevel level, Village village) {
        return loaded(level, village) && find(level, village).isEmpty();
    }

    /**
     * Колокол у центра (B3: резиденция мэра до постройки ратуши) — первый по чанкам и порядку POI; пусто, если его нет или
     * чанки вокруг центра не загружены.
     */
    static java.util.Optional<BlockPos> find(ServerLevel level, Village village) {
        if (!loaded(level, village)) return java.util.Optional.empty();
        var center = village.center();
        var poi = level.getPoiManager();
        for (int chunkZ = (center.z() - REACH) >> 4; chunkZ <= (center.z() + REACH) >> 4; chunkZ++) {
            for (int chunkX = (center.x() - REACH) >> 4; chunkX <= (center.x() + REACH) >> 4; chunkX++) {
                var found = poi.getInChunk(type -> type.is(PoiTypes.MEETING), new net.minecraft.world.level.ChunkPos(chunkX, chunkZ), PoiManager.Occupancy.ANY)
                        .map(record -> record.getPos().immutable())
                        .filter(pos -> near(center.x(), center.y(), center.z(), pos)).findFirst();
                if (found.isPresent()) return found;
            }
        }
        return java.util.Optional.empty();
    }

    private static boolean loaded(ServerLevel level, Village village) {
        var center = village.center();
        for (int chunkZ = (center.z() - REACH) >> 4; chunkZ <= (center.z() + REACH) >> 4; chunkZ++) {
            for (int chunkX = (center.x() - REACH) >> 4; chunkX <= (center.x() + REACH) >> 4; chunkX++) {
                if (level.getChunkSource().getChunkNow(chunkX, chunkZ) == null) return false;
            }
        }
        return true;
    }

    private static boolean near(int x, int y, int z, BlockPos pos) {
        return Math.abs(pos.getX() - x) <= REACH && Math.abs(pos.getZ() - z) <= REACH && Math.abs(pos.getY() - y) <= 16;
    }

    /** Место для колокола у центра: заменяемый блок на прочной опоре, где колокол может стоять; {@code null} — места нет. */
    static BlockPos spot(ServerLevel level, Village village) {
        var state = Blocks.BELL.defaultBlockState();
        return SettlerWork.spot(level, village, pos -> state.canSurvive(level, pos));
    }
}
