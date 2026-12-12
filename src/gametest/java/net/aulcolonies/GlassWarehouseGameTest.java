package net.aulcolonies;

import net.aulcolonies.worldgen.GlassWarehousePiece;
import net.aulcolonies.worldgen.WarehouseGeometry;
import net.aulcolonies.worldgen.WarehousePieces;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

public final class GlassWarehouseGameTest {
    @GameTest(maxTicks = 240)
    public void villagerWalksThroughSingleSnowLayerOnWarehousePorch(GameTestHelper helper) {
        var level = helper.getLevel();
        var origin = helper.absolutePos(new BlockPos(1024, 2, 0));
        var piece = new GlassWarehousePiece(origin, 0, 0, GlassWarehousePiece.Palette.PLAINS);
        var forced = new java.util.HashSet<ChunkPos>();
        for (int x = 0; x <= 6; x++) for (int z = -4; z <= 6; z++) {
            var pos = origin.offset(x, 0, z);
            var chunk = new ChunkPos(pos);
            if (forced.add(chunk)) level.setChunkForced(chunk.x, chunk.z, true);
            level.getChunk(pos.getX() >> 4, pos.getZ() >> 4);
            level.setBlock(pos.below(), Blocks.STONE.defaultBlockState(), 2);
            level.setBlock(pos, Blocks.STONE.defaultBlockState(), 2);
            for (int y = 1; y <= 4; y++) level.setBlock(pos.above(y), Blocks.AIR.defaultBlockState(), 2);
        }
        for (var chunk : piece.getBoundingBox().intersectingChunks().toList()) place(helper, piece, clip(helper, chunk), chunk);
        for (int x = 2; x <= 4; x++) {
            var snow = piece.worldPosition(x, 1, -1);
            level.setBlock(snow, Blocks.SNOW.defaultBlockState(), 3);
            helper.assertTrue(level.getBlockState(snow).getCollisionShape(level, snow).isEmpty(), "One snow layer must have empty collision, independently of monitor logic");
        }
        var villager = net.minecraft.world.entity.EntityType.VILLAGER.create(level, net.minecraft.world.entity.EntitySpawnReason.STRUCTURE);
        helper.assertTrue(villager != null, "Villager must be created");
        var start = piece.worldPosition(3, 1, -3);
        villager.snapTo(start.getX() + 0.5, start.getY(), start.getZ() + 0.5, 0, 0);
        villager.setPersistenceRequired();
        level.addFreshEntity(villager);
        var target = piece.worldPosition(3, 1, 2);
        helper.assertTrue(villager.distanceToSqr(target.getX() + 0.5, target.getY(), target.getZ() + 0.5) > 16, "Movement fixture must start outside the warehouse");
        helper.onEachTick(() -> villager.getNavigation().moveTo(target.getX() + 0.5, target.getY(), target.getZ() + 0.5, 1.0));
        helper.runAtTickTime(200, () -> net.aulcolonies.core.ModConstants.LOGGER.info("AUL_SNOW_NAV_DIAG pos={} target={} noAi={} alive={} path={} chunk={}",
                villager.position(), target, villager.isNoAi(), villager.isAlive(), villager.getNavigation().getPath(), level.getChunkAt(villager.blockPosition()).getFullStatus()));
        helper.runAtTickTime(235, () -> forced.forEach(chunk -> level.setChunkForced(chunk.x, chunk.z, false)));
        helper.succeedWhen(() -> {
            helper.assertTrue(villager.distanceToSqr(target.getX() + 0.5, target.getY(), target.getZ() + 0.5) < 1,
                    "Villager must actually cross snowy porch and enter warehouse using native navigation");
            net.aulcolonies.core.ModConstants.LOGGER.info("AUL_SNOW_NAV_PASS start={} reached={} target={}", start, villager.position(), target);
            forced.forEach(chunk -> level.setChunkForced(chunk.x, chunk.z, false));
        });
    }

    @GameTest(maxTicks = 40)
    public void doubleChestsAllRotationsClippingAndPiecePersistence(GameTestHelper helper) {
        var level = helper.getLevel();
        var pieces = new ArrayList<GlassWarehousePiece>();
        for (int turns = 0; turns < 4; turns++) {
            int chunkX = (helper.absolutePos(BlockPos.ZERO).getX() >> 4) + 8 + turns * 3;
            int chunkZ = helper.absolutePos(BlockPos.ZERO).getZ() >> 4;
            var origin = new BlockPos(chunkX * 16 + (turns == 1 ? 11 : 14), helper.absolutePos(new BlockPos(0, 2, 0)).getY(),
                    chunkZ * 16 + (turns == 2 ? 11 : 14));
            var piece = new GlassWarehousePiece(origin, turns, turns % 3, GlassWarehousePiece.Palette.values()[turns]);
            pieces.add(piece);
            var bounds = piece.getBoundingBox();
            var chunks = new ArrayList<>(bounds.intersectingChunks().toList());
            for (var chunk : chunks) level.getChunk(chunk.x, chunk.z);
            for (int x = bounds.minX(); x <= bounds.maxX(); x++) for (int z = bounds.minZ(); z <= bounds.maxZ(); z++) {
                level.setBlock(new BlockPos(x, origin.getY() - 1, z), Blocks.STONE.defaultBlockState(), 2);
            }
            Collections.reverse(chunks);
            var firstClip = clip(helper, chunks.getFirst());
            var untouched = new HashMap<BlockPos, net.minecraft.world.level.block.state.BlockState>();
            for (int x = bounds.minX(); x <= bounds.maxX(); x++) for (int z = bounds.minZ(); z <= bounds.maxZ(); z++) {
                for (int y = bounds.minY(); y <= bounds.maxY(); y++) {
                    var position = new BlockPos(x, y, z);
                    if (!firstClip.isInside(position)) untouched.put(position, level.getBlockState(position));
                }
            }
            place(helper, piece, firstClip, chunks.getFirst());
            untouched.forEach((position, state) -> helper.assertTrue(level.getBlockState(position).equals(state), "Piece must not write outside current chunk clip"));
            for (int i = 1; i < chunks.size(); i++) place(helper, piece, clip(helper, chunks.get(i)), chunks.get(i));
            verify(helper, piece, 0);
            boolean crossesChunk = false;
            for (var chest : WarehouseGeometry.chests(0)) {
                var a = piece.worldPosition(chest.cell().x(), 1, chest.cell().z());
                var partner = chest.partner();
                var b = piece.worldPosition(partner.x(), 1, partner.z());
                if (!new ChunkPos(a).equals(new ChunkPos(b))) crossesChunk = true;
            }
            helper.assertTrue(crossesChunk, "Fixture must split at least one double chest across chunks");
            var firstChest = piece.worldPosition(1, 1, 1);
            var container = ChestBlock.getContainer((ChestBlock) Blocks.CHEST, level.getBlockState(firstChest), level, firstChest, false);
            container.setItem(0, new ItemStack(Items.STICK, 7));
            var context = StructurePieceSerializationContext.fromLevel(level);
            var reloaded = (GlassWarehousePiece) WarehousePieces.GLASS_WAREHOUSE.load(context, piece.createTag(context));
            helper.assertTrue(reloaded.origin().equals(origin) && reloaded.turns() == turns && reloaded.slot() == turns % 3
                    && reloaded.palette() == piece.palette(), "Saved piece must retain geometry and palette");
            helper.assertTrue(reloaded.getMirror() == Mirror.NONE, "Piece may not mirror chest types");
            Collections.reverse(chunks);
            for (var chunk : chunks) place(helper, reloaded, clip(helper, chunk), chunk);
            verify(helper, reloaded, 7);
        }
        helper.runAtTickTime(5, () -> {
            for (var piece : pieces) verify(helper, piece, 7);
            helper.succeed();
        });
    }

    /**
     * Регрессия приёмки соседних построек: склад не участвует в адаптации рельефа деревни.
     * Иначе Beardifier выравнивал землю вокруг склада, и ванильные дороги/поля TERRAIN_MATCHING
     * в нескольких блоках смещались по высоте. Обычный кусок с той же рамкой — положительный контроль.
     */
    @GameTest(maxTicks = 20)
    public void warehouseDoesNotReshapeVillageTerrain(GameTestHelper helper) {
        var level = helper.getLevel();
        var structure = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getOrThrow(BuiltinStructures.VILLAGE_PLAINS).value();
        helper.assertTrue(structure.terrainAdaptation() != TerrainAdjustment.NONE, "Village must use terrain adaptation in this fixture");
        var origin = helper.absolutePos(new BlockPos(2056, 2, 8));
        var warehouse = new GlassWarehousePiece(origin, 0, 0, GlassWarehousePiece.Palette.PLAINS);
        var ordinary = new StructurePiece(WarehousePieces.GLASS_WAREHOUSE, 0, warehouse.getBoundingBox()) {
            @Override protected void addAdditionalSaveData(StructurePieceSerializationContext context, CompoundTag tag) {}
            @Override public void postProcess(WorldGenLevel level, StructureManager structures, ChunkGenerator generator,
                                              RandomSource random, BoundingBox clip, ChunkPos chunk, BlockPos pivot) {}
        };
        // Две клетки от западной стены, на уровне прохода: дорога на таком расстоянии смещалась в естественных деревнях.
        var probe = origin.offset(-2, 2, 3);
        double control = beardDensity(helper, structure, ordinary, probe);
        double ours = beardDensity(helper, structure, warehouse, probe);
        helper.assertTrue(control != 0, "Fixture must be sensitive: an ordinary piece reshapes terrain, density=" + control);
        helper.assertTrue(ours == 0, "Warehouse must not reshape village terrain, density=" + ours);
        helper.succeed();
    }

    private static double beardDensity(GameTestHelper helper, Structure structure, StructurePiece piece, BlockPos probe) {
        var level = helper.getLevel();
        var chunkPos = new ChunkPos(piece.getBoundingBox().getCenter());
        var chunk = level.getChunk(chunkPos.x, chunkPos.z);
        var starts = new HashMap<>(chunk.getAllStarts());
        var references = new HashMap<Structure, LongSet>();
        chunk.getAllReferences().forEach((key, value) -> references.put(key, new LongOpenHashSet(value)));
        try {
            chunk.setStartForStructure(structure, new StructureStart(structure, chunkPos, 0, new PiecesContainer(List.of(piece))));
            chunk.addReferenceForStructure(structure, chunkPos.toLong());
            return Beardifier.forStructuresInChunk(level.structureManager(), chunkPos)
                    .compute(new DensityFunction.SinglePointContext(probe.getX(), probe.getY(), probe.getZ()));
        } finally {
            chunk.setAllStarts(starts);
            chunk.setAllReferences(references);
        }
    }

    private static void verify(GameTestHelper helper, GlassWarehousePiece piece, int sticks) {
        var level = helper.getLevel();
        int count = 0;
        for (var chest : WarehouseGeometry.chests(0)) {
            var position = piece.worldPosition(chest.cell().x(), 1, chest.cell().z());
            var state = level.getBlockState(position);
            helper.assertTrue(state.is(Blocks.CHEST), "All eight chest blocks must exist");
            var partner = chest.partner();
            var expectedPartner = piece.worldPosition(partner.x(), 1, partner.z());
            helper.assertTrue(ChestBlock.getConnectedBlockPos(position, state).equals(expectedPartner), "Chest partner must match rotated geometry");
            helper.assertTrue(!ChestBlock.isChestBlockedAt(level, position), "Chest lid must not be blocked");
            var container = ChestBlock.getContainer((ChestBlock) Blocks.CHEST, state, level, position, false);
            helper.assertTrue(container != null && container.getContainerSize() == 54, "Every pair must be a real 54-slot container");
            if (chest.left()) {
                for (int slot = 0; slot < container.getContainerSize(); slot++) {
                    var stack = container.getItem(slot);
                    if (!stack.isEmpty()) {
                        helper.assertTrue(stack.is(Items.STICK), "No generated loot may appear");
                        count += stack.getCount();
                    }
                }
            }
            var front = chest.cell().offset(chest.facing().dx, 0, chest.facing().dz);
            helper.assertTrue(level.getBlockState(piece.worldPosition(front.x(), 1, front.z())).isAir()
                    && level.getBlockState(piece.worldPosition(front.x(), 2, front.z())).isAir(), "Every chest must have an accessible front");
        }
        helper.assertTrue(count == sticks, "Generation/replay must not add or erase inventory contents");
        helper.assertTrue(level.getBlockState(piece.worldPosition(3, 1, 0)).isAir()
                && level.getBlockState(piece.worldPosition(3, 2, 0)).isAir(), "Entrance must be open");
        for (int x = 0; x < 7; x++) for (int z = 0; z < 7; z++) for (int y = 0; y <= piece.top(); y++) {
            var expected = piece.expectedState(x, y, z);
            if (expected.is(Blocks.CHEST) || expected.is(Blocks.LANTERN)) continue;
            helper.assertTrue(level.getBlockState(piece.worldPosition(x, y, z)).is(expected.getBlock()), "Shell must match style at " + x + "," + y + "," + z);
        }
        var lantern = piece.worldPosition(3, 3, 3);
        helper.assertTrue(level.getBlockState(lantern).is(Blocks.LANTERN)
                && level.getBlockState(lantern).canSurvive(level, lantern), "Light must have valid support");
    }

    private static BoundingBox clip(GameTestHelper helper, ChunkPos chunk) {
        return new BoundingBox(chunk.getMinBlockX(), helper.getLevel().getMinY(), chunk.getMinBlockZ(),
                chunk.getMaxBlockX(), helper.getLevel().getMaxY(), chunk.getMaxBlockZ());
    }

    private static void place(GameTestHelper helper, GlassWarehousePiece piece, BoundingBox clip, ChunkPos chunk) {
        var level = helper.getLevel();
        piece.postProcess(level, level.structureManager(), level.getChunkSource().getGenerator(), RandomSource.create(1), clip, chunk, piece.origin());
    }
}
