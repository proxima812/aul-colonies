package net.aulcolonies;

import net.aulcolonies.core.ModConstants;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.worldgen.GlassWarehousePiece;
import net.aulcolonies.worldgen.WarehouseGeometry;
import net.aulcolonies.worldgen.WarehousePlanPiece;
import net.aulcolonies.worldgen.WarehousePlanner;
import net.aulcolonies.worldgen.VillageWarehouseGeneration;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Test-mod only: реальные новые чанки одноразового мира, затем отдельная JVM. */
public final class WarehouseProcessProbe implements ModInitializer {
    private boolean ran;

    @Override public void onInitialize() {
        String phase = System.getProperty("aul.warehouseProbe");
        if (phase == null) return;
        if (!phase.equals("generate") && !phase.equals("reload") && !phase.equals("old")) throw new IllegalArgumentException("Unknown warehouse probe phase");
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (ran) return;
            ran = true;
            var level = server.overworld();
            var forced = new ArrayList<ChunkPos>();
            try {
                var config = AulColoniesMod.bootstrap().config();
                if (!config.general().enabled() || !config.worldGeneration().glassWarehouses()) throw new AssertionError("Warehouse probe requires explicit enabled config");
                Path oracleFile = Path.of("warehouse-probe-oracle.nbt");
                CompoundTag oracle = phase.equals("reload") ? NbtIo.readCompressed(oracleFile, NbtAccounter.create(1_048_576)) : null;
                BlockPos target = phase.equals("old") ? new BlockPos(160, 0, 880)
                        : oracle == null ? locateVillage(level)
                        : new BlockPos(oracle.getInt("x").orElseThrow(), 0, oracle.getInt("z").orElseThrow());
                if (target == null) throw new AssertionError("No village located");
                var chunkPos = new ChunkPos(target);
                level.setChunkForced(chunkPos.x, chunkPos.z, true); forced.add(chunkPos);
                var chunk = level.getChunk(chunkPos.x, chunkPos.z);
                var starts = chunk.getAllStarts().values().stream().filter(start -> start.isValid()
                        && level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.STRUCTURE)
                        .wrapAsHolder(start.getStructure()).is(StructureTags.VILLAGE)).toList();
                if (starts.size() != 1) throw new AssertionError("Expected one native village start at " + target + ", got " + starts.size());
                var start = starts.getFirst();
                var markers = start.getPieces().stream().filter(WarehousePlanPiece.class::isInstance).map(WarehousePlanPiece.class::cast).toList();
                var warehouses = start.getPieces().stream().filter(GlassWarehousePiece.class::isInstance).map(GlassWarehousePiece.class::cast).toList();
                if (phase.equals("old")) {
                    if (!markers.isEmpty() || !warehouses.isEmpty()) throw new AssertionError("Old village was retrofitted");
                    ModConstants.LOGGER.info("AUL_WAREHOUSE_PROBE_PASS phase=old target={} warehouses=0 plans=0 nativePieces={}", target, start.getPieces().size());
                    return;
                }
                if (markers.size() != 1) throw new AssertionError("Expected one native warehouse plan, got " + markers.size());
                var marker = markers.getFirst();
                ModConstants.LOGGER.info("AUL_WAREHOUSE_PLAN id={} type={} start={} result={}", marker.id(), marker.structure(), chunkPos, marker.result());
                var expectedType = System.getProperty("aul.warehouseVillageType");
                if (expectedType != null && !marker.structure().equals(Identifier.withDefaultNamespace("village_" + expectedType))) {
                    throw new AssertionError("Unexpected village type: " + marker.structure());
                }
                if (marker.result().reason() != WarehousePlanner.Reason.READY || warehouses.size() != 3) throw new AssertionError("Natural fixture must yield exactly three warehouses");
                var context = StructurePieceSerializationContext.fromLevel(level);
                var holder = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.STRUCTURE).wrapAsHolder(start.getStructure());
                var repeated = VillageWarehouseGeneration.augment(start, holder, level.dimension(), level.getChunkSource().getGenerator(),
                        level.getChunkSource().randomState(), level, level.getSeed(), config);
                if (repeated != start) throw new AssertionError("Already planned start was augmented again");
                // Контроль отказа: настоящий ванильный town center без дорог, без записи блоков.
                var townCenterOnly = new StructureStart(start.getStructure(), start.getChunkPos(), start.getReferences(),
                        new PiecesContainer(List.of(start.getPieces().getFirst())));
                var disabled = new AulConfig(config.schemaVersion(), config.general(), config.villages(), config.citizens(),
                        config.economy(), config.construction(), new AulConfig.WorldGeneration(false));
                if (VillageWarehouseGeneration.augment(townCenterOnly, holder, level.dimension(), level.getChunkSource().getGenerator(),
                        level.getChunkSource().randomState(), level, level.getSeed(), disabled) != townCenterOnly) throw new AssertionError("Disabled hook changed native start");
                var incomplete = VillageWarehouseGeneration.augment(townCenterOnly, holder, level.dimension(), level.getChunkSource().getGenerator(),
                        level.getChunkSource().randomState(), level, level.getSeed(), config);
                if (incomplete.getPieces().size() != 2 || incomplete.getPieces().getFirst() != townCenterOnly.getPieces().getFirst()
                        || !(incomplete.getPieces().getLast() instanceof WarehousePlanPiece rejected)
                        || rejected.result().reason() != WarehousePlanner.Reason.NO_ENTRANCE || !rejected.result().sites().isEmpty()) {
                    throw new AssertionError("Incomplete plan must retain native piece and add zero buildings");
                }
                var rejectedReloaded = new WarehousePlanPiece(rejected.createTag(context));
                if (!rejectedReloaded.result().equals(rejected.result())) throw new AssertionError("Incomplete plan changed on NBT reload");
                if (VillageWarehouseGeneration.augment(incomplete, holder, level.dimension(), level.getChunkSource().getGenerator(),
                        level.getChunkSource().randomState(), level, level.getSeed(), config) != incomplete) throw new AssertionError("Incomplete plan was retried");
                var markerTag = marker.createTag(context);
                var restored = new WarehousePlanPiece(markerTag);
                if (!restored.id().equals(marker.id()) || !restored.result().equals(marker.result())) throw new AssertionError("Plan NBT round-trip changed data");
                var badVersion = markerTag.copy(); badVersion.putInt("aulVersion", 2);
                try { new WarehousePlanPiece(badVersion); throw new AssertionError("Future piece version was accepted"); }
                catch (IllegalArgumentException expected) { /* Protected by native piece loader; not a migration. */ }
                if (oracle != null && !oracle.getCompound("plan").orElseThrow().equals(markerTag)) throw new AssertionError("Native plan changed across JVM restart");
                var allChunks = new ArrayList<>(warehouses.stream().flatMap(piece -> piece.getBoundingBox().intersectingChunks()).distinct().toList());
                if (oracle != null) Collections.reverse(allChunks);
                for (var position : allChunks) {
                    level.setChunkForced(position.x, position.z, true); forced.add(position);
                    level.getChunk(position.x, position.z);
                }
                int containers = 0, totalSticks = 0;
                for (var piece : warehouses) {
                    for (var chest : WarehouseGeometry.chests(0)) {
                        var position = piece.worldPosition(chest.cell().x(), 1, chest.cell().z());
                        var state = level.getBlockState(position);
                        if (!state.is(Blocks.CHEST)) throw new AssertionError("Missing native chest at " + position + ": " + state);
                        var container = ChestBlock.getContainer((ChestBlock) Blocks.CHEST, state, level, position, false);
                        if (container == null || container.getContainerSize() != 54) throw new AssertionError("Double chest blocked or unpaired at " + position);
                        if (chest.left()) {
                            containers++;
                            for (int slot = 0; slot < container.getContainerSize(); slot++) {
                                var stack = container.getItem(slot);
                                if (!stack.isEmpty() && !stack.is(Items.STICK)) throw new AssertionError("Unexpected loot/item: " + stack);
                                if (stack.is(Items.STICK)) totalSticks += stack.getCount();
                            }
                        }
                        if (!level.getBlockState(position.above()).isAir()) throw new AssertionError("Chest lid blocked");
                    }
                    if (!level.getBlockState(piece.worldPosition(3, 1, 0)).isAir()
                            || !level.getBlockState(piece.worldPosition(3, 2, 0)).isAir()) throw new AssertionError("Warehouse doorway blocked");
                }
                if (containers != 12 || totalSticks != (oracle == null ? 0 : 7)) throw new AssertionError("Container/item conservation failed: " + containers + "/" + totalSticks);
                if (oracle == null) {
                    var piece = warehouses.getFirst();
                    var socket = WarehouseGeometry.chests(0).getFirst().cell();
                    ((ChestBlockEntity) level.getBlockEntity(piece.worldPosition(socket.x(), 1, socket.z()))).setItem(0, new ItemStack(Items.STICK, 7));
                    oracle = new CompoundTag(); oracle.putInt("x", target.getX()); oracle.putInt("z", target.getZ()); oracle.put("plan", markerTag);
                    NbtIo.writeCompressed(oracle, oracleFile);
                }
                ModConstants.LOGGER.info("AUL_WAREHOUSE_PROBE_PASS phase={} type={} target={} plan={} warehouses=3 doubleChests=12 sticks={}",
                        phase, marker.structure(), target, marker.id(), totalSticks);
            } catch (Exception | AssertionError e) {
                ModConstants.LOGGER.error("AUL_WAREHOUSE_PROBE_FAILED " + phase, e);
            } finally {
                for (var chunk : forced) level.setChunkForced(chunk.x, chunk.z, false);
                server.saveEverything(false, true, true);
                server.halt(false);
            }
        });
    }

    private static BlockPos locateVillage(ServerLevel level) {
        var type = System.getProperty("aul.warehouseVillageType");
        if (type == null) return level.findNearestMapStructure(StructureTags.VILLAGE, BlockPos.ZERO, 100, false);
        var key = ResourceKey.create(Registries.STRUCTURE, Identifier.withDefaultNamespace("village_" + type));
        var structure = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getOrThrow(key);
        var result = level.getChunkSource().getGenerator().findNearestMapStructure(
                level, HolderSet.direct(List.of(structure)), BlockPos.ZERO, 100, false);
        return result == null ? null : result.getFirst();
    }
}
