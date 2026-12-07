package net.aulcolonies;

import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintPlacer;
import net.aulcolonies.construction.PlotPlanner;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.integration.fabric.VillagePlots;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Снимки участка, выбранного в естественной снежной деревне seed 12345, с напрямую поставленным small_cottage.
 * Установка здесь — только для осмотра выбора: строитель (задача A12) этим тестом не проверяется.
 */
public final class VillagePlotClientGameTest implements FabricClientGameTest {
    @Override public void runTest(ClientGameTestContext context) {
        try (var world = context.worldBuilder().setUseConsistentSettings(false).adjustSettings(settings -> settings.setSeed("12345")).create()) {
            var chosen = new AtomicReference<PlotPlanner.Plot>();
            world.getServer().runOnServer(server -> {
                var level = server.overworld();
                var key = ResourceKey.create(Registries.STRUCTURE, Identifier.withDefaultNamespace("village_snowy"));
                var structure = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getOrThrow(key);
                var found = level.getChunkSource().getGenerator().findNearestMapStructure(level, HolderSet.direct(List.of(structure)), BlockPos.ZERO, 200, false);
                if (found == null) throw new AssertionError("Snowy village not found");
                var start = level.getChunk(found.getFirst().getX() >> 4, found.getFirst().getZ() >> 4).getStartForStructure(structure.value());
                if (start == null || !start.isValid()) throw new AssertionError("Snowy village start missing");
                var center = start.getPieces().getFirst().getBoundingBox().getCenter();
                int margin = 64 + VillagePlots.MARGIN;
                for (int x = (center.getX() - margin) >> 4; x <= (center.getX() + margin) >> 4; x++)
                    for (int z = (center.getZ() - margin) >> 4; z <= (center.getZ() + margin) >> 4; z++) {
                        level.setChunkForced(x, z, true);
                        level.getChunk(x, z);
                    }
                var session = AulColoniesMod.bootstrap().session(server).orElseThrow();
                var cottage = BlueprintLibrary.load(server.getResourceManager()).blueprints().get("aul_colonies:small_cottage");
                var plot = VillagePlots.select(level, cottage, center.getX(), center.getZ(), 64, session.warehouses(), PlotPlanner.Settings.DEFAULT)
                        .result().plot().orElseThrow(() -> new AssertionError("No plot in the snowy village"));
                BlueprintPlacer.place(level, new BlockPos(plot.x(), plot.y(), plot.z()), cottage, plot.transform());
                ModConstants.LOGGER.info("AUL_PLOT_SCREENSHOT plot={} center={}", plot, center.toShortString());
                chosen.set(plot);
                level.setDayTime(6000);
                var player = server.getPlayerList().getPlayers().getFirst();
                player.setNoGravity(true);
                var entrance = plot.entrance().orElseThrow();
                // Обзор сверху со стороны входа: дом, соседние дома и улица.
                double cx = plot.x() + plot.sizeX() / 2.0, cz = plot.z() + plot.sizeZ() / 2.0;
                double ex = entrance.x() + 0.5 - cx, ez = entrance.z() + 0.5 - cz;
                float yaw = (float) Math.toDegrees(Math.atan2(-ex, ez)) + 180;
                player.connection.teleport(cx + ex * 5, plot.y() + 22, cz + ez * 5, yaw, 50);
            });
            context.runOnClient(client -> client.options.hideGui = true);
            world.getClientWorld().waitForChunksRender();
            context.waitTicks(40);
            context.takeScreenshot("village-plot-overview");
            world.getServer().runOnServer(server -> {
                var plot = chosen.get();
                var entrance = plot.entrance().orElseThrow();
                var player = server.getPlayerList().getPlayers().getFirst();
                double cx = plot.x() + plot.sizeX() / 2.0, cz = plot.z() + plot.sizeZ() / 2.0;
                double ex = entrance.x() + 0.5 - cx, ez = entrance.z() + 0.5 - cz;
                float yaw = (float) Math.toDegrees(Math.atan2(-ex, ez)) + 180;
                // Выше соседних построек (иглу перед входом), чтобы камера не оказалась внутри блока.
                player.connection.teleport(cx + ex * 3, plot.y() + 9, cz + ez * 3, yaw, 35);
            });
            world.getClientWorld().waitForChunksRender();
            context.waitTicks(20);
            context.takeScreenshot("village-plot-entrance");
        }
    }
}
