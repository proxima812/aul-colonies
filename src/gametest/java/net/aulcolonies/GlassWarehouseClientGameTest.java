package net.aulcolonies;

import net.aulcolonies.worldgen.GlassWarehousePiece;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

public final class GlassWarehouseClientGameTest implements FabricClientGameTest {
    @Override public void runTest(ClientGameTestContext context) {
        try (var world = context.worldBuilder().create()) {
            world.getServer().runOnServer(server -> {
                var level = server.overworld();
                var player = server.getPlayerList().getPlayers().getFirst();
                int floor = player.blockPosition().getY() - 1;
                for (int turns = 0; turns < 2; turns++) {
                    var piece = new GlassWarehousePiece(new BlockPos(turns * 12, floor, 0), turns, turns,
                            turns == 0 ? GlassWarehousePiece.Palette.PLAINS : GlassWarehousePiece.Palette.DESERT);
                    for (var chunk : piece.getBoundingBox().intersectingChunks().toList()) {
                        level.getChunk(chunk.x, chunk.z);
                        var clip = new BoundingBox(chunk.getMinBlockX(), level.getMinY(), chunk.getMinBlockZ(),
                                chunk.getMaxBlockX(), level.getMaxY(), chunk.getMaxBlockZ());
                        piece.postProcess(level, level.structureManager(), level.getChunkSource().getGenerator(),
                                RandomSource.create(1), clip, chunk, piece.origin());
                    }
                }
                player.setNoGravity(true);
                player.connection.teleport(3.5, floor + 2, -8, 0, 10);
            });
            context.runOnClient(client -> client.options.hideGui = true);
            world.getClientWorld().waitForChunksRender();
            context.waitTicks(20);
            context.takeScreenshot("warehouse-front");
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                player.connection.teleport(3.5, player.getY() - 0.5, 2.5, 0, 15);
            });
            context.waitTicks(20);
            context.takeScreenshot("warehouse-interior");
            world.getServer().runOnServer(server -> {
                var player = server.getPlayerList().getPlayers().getFirst();
                player.connection.teleport(23, player.getY() + 0.5, 3.5, 90, 10);
            });
            context.waitTicks(20);
            context.takeScreenshot("warehouse-rotated");
        }
    }
}
