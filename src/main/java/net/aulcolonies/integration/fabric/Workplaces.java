package net.aulcolonies.integration.fabric;

import net.aulcolonies.construction.QuarryPit;
import net.aulcolonies.village.Village;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.List;

/** Снимок мест для сбора ресурсов. Источники истины — грядки, метки завершённых построек и метки карьеров. */
record Workplaces(List<BlockPos> fields, List<BlockPos> mills, List<QuarryPit> quarries) {
    Workplaces {
        fields = List.copyOf(fields);
        mills = List.copyOf(mills);
        quarries = List.copyOf(quarries);
    }

    int farmers() { return Math.max(1, fields.size()); }
    int lumberjacks() { return 1 + 2 * mills.size(); }
    /** Место каменотёса — на каждый карьер (R10); первое есть и без карьера: его место выбирает сам каменотёс. */
    int quarrymen() { return Math.max(1, quarries.size()); }

    /** Тот же снимок с ещё одним карьером, открытым планом развития до следующего обхода. */
    Workplaces withQuarry(QuarryPit pit) {
        var all = new ArrayList<>(quarries);
        all.add(pit);
        return new Workplaces(fields, mills, all);
    }

    static final String SAWMILL = "aul_colonies:sawmill";
    static final Workplaces INITIAL = new Workplaces(List.of(), List.of(), List.of());

    static Workplaces survey(ServerLevel level, Village village) {
        var mills = new ArrayList<BlockPos>();
        var fields = new ArrayList<BlockPos>();
        for (var building : BuildingMarkers.of(level, village)) {
            if (!SAWMILL.equals(building.blueprint())) continue;
            // Центральный верстак остаётся на месте при любом повороте и отражении чертежа 5×5.
            var bench = building.origin().offset(2, 1, 2);
            if (level.isLoaded(bench) && level.getBlockState(bench).is(Blocks.CRAFTING_TABLE)) mills.add(bench);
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
                if (chunk.getBlockState(cursor.set(x, y, z)).is(Blocks.FARMLAND) && plots++ % 81 == 0)
                    fields.add(cursor.above());
            }
        }
        if (fields.isEmpty()) {
            for (var zone : zones) {
                if (!CitizenController.inside(village, zone.x(), zone.z()) || !ZoneBanners.field(level, zone)) continue;
                var chunk = level.getChunkSource().getChunkNow(zone.x() >> 4, zone.z() >> 4);
                if (chunk == null) continue;
                int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, zone.x() & 15, zone.z() & 15);
                fields.add(new BlockPos(zone.x(), y + 1, zone.z()));
                break;
            }
        }
        // Первый фермер может расширять малое поле, первый лесоруб добывает материал для лесопилки.
        return new Workplaces(fields, mills, QuarryWork.quarries(level, village));
    }
}
