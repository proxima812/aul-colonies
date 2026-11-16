package net.aulcolonies;

import net.aulcolonies.worldgen.*;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

import java.util.List;

public final class WarehousePlannerGameTest {
    @GameTest(maxTicks = 40)
    public void threePhysicalWarehousesUsingActualGeneratorHeightAndColumns(GameTestHelper helper) {
        var level = helper.getLevel();
        int centerX = helper.absolutePos(BlockPos.ZERO).getX() + 512;
        int centerZ = helper.absolutePos(BlockPos.ZERO).getZ();
        var terrain = new GeneratorWarehouseTerrain(level.getChunkSource().getGenerator(), level, level.getChunkSource().randomState());
        var road = new WarehousePlanner.Existing(new WarehousePlanner.Box(centerX - 50, -64, centerZ - 1, centerX + 50, 319, centerZ + 1), true);
        var plan = WarehousePlanner.plan(17, centerX >> 4, centerZ >> 4, centerX, centerZ, List.of(road), terrain);
        helper.assertTrue(plan.reason() == WarehousePlanner.Reason.READY && plan.sites().size() == 3,
                "Flat generator must supply three supported sites: " + plan);
        for (var site : plan.sites()) {
            var piece = new GlassWarehousePiece(new BlockPos(site.x(), site.floorY(), site.z()), site.turns(), site.slot(), GlassWarehousePiece.Palette.PLAINS);
            var box = piece.getBoundingBox();
            helper.assertTrue(box.minX() == site.box().minX() && box.maxX() == site.box().maxX()
                    && box.minZ() == site.box().minZ() && box.maxZ() == site.box().maxZ(), "Planner and piece footprints must agree");
            for (var chunk : box.intersectingChunks().toList()) {
                level.getChunk(chunk.x, chunk.z);
                var clip = new BoundingBox(chunk.getMinBlockX(), level.getMinY(), chunk.getMinBlockZ(), chunk.getMaxBlockX(), level.getMaxY(), chunk.getMaxBlockZ());
                piece.postProcess(level, level.structureManager(), level.getChunkSource().getGenerator(), RandomSource.create(17), clip, chunk, piece.origin());
            }
            for (var chest : WarehouseGeometry.chests(0)) {
                var position = piece.worldPosition(chest.cell().x(), 1, chest.cell().z());
                var container = ChestBlock.getContainer((ChestBlock) Blocks.CHEST, level.getBlockState(position), level, position, false);
                helper.assertTrue(container != null && container.getContainerSize() == 54 && container.isEmpty(), "All three physical warehouses must contain four empty double chests");
            }
        }
        helper.succeed();
    }
}
