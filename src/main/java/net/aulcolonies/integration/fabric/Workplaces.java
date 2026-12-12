package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.Village;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;

/** Снимок мест для сбора ресурсов. Источники истины — грядки и метки завершённых построек. */
record Workplaces(int farmers, int lumberjacks) {
    static final String SAWMILL = "aul_colonies:sawmill";
    static final Workplaces INITIAL = new Workplaces(1, 1);

    static Workplaces survey(ServerLevel level, Village village) {
        int mills = 0;
        for (var building : BuildingMarkers.of(level, village)) {
            if (!SAWMILL.equals(building.blueprint())) continue;
            // Центральный верстак остаётся на месте при любом повороте и отражении чертежа 5×5.
            var bench = building.origin().offset(2, 1, 2);
            if (level.isLoaded(bench) && level.getBlockState(bench).is(Blocks.CRAFTING_TABLE)) mills++;
        }
        int plots = 0;
        var center = village.center();
        var cursor = new BlockPos.MutableBlockPos();
        int radius = Math.min(64, village.radius());
        var zones = ZoneBanners.of(level, village);
        for (int x = center.x() - radius; x <= center.x() + radius; x++) {
            for (int z = center.z() - radius; z <= center.z() + radius; z++) {
                if (!CitizenController.inside(village, x, z) || net.aulcolonies.village.Zone.noCut(zones, x, z)) continue;
                var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                if (chunk == null) continue;
                int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15);
                if (chunk.getBlockState(cursor.set(x, y, z)).is(Blocks.FARMLAND)) plots++;
            }
        }
        // Первый фермер может расширять малое поле, первый лесоруб добывает материал для лесопилки.
        return new Workplaces(Math.max(1, (plots + 80) / 81), 1 + 2 * mills);
    }
}
