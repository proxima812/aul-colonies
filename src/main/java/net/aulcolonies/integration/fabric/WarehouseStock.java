package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.aulcolonies.worldgen.WarehouseGeometry;
import net.aulcolonies.worldgen.WarehousePlanner.Box;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/** Текущие остатки зарегистрированных пар. Чтение без сохранения и принудительной загрузки. */
public final class WarehouseStock {
    private WarehouseStock() {}

    public record Snapshot(int available, int unloaded, int unavailable, Map<Identifier, Long> items) {
        public Snapshot { items = Map.copyOf(items); }
    }

    public static Snapshot read(ServerLevel level, Village village, WarehouseJournal journal) {
        if (!journal.writable()) throw new IllegalStateException("Warehouse journal is protected");
        var dimension = level.dimension().identifier().toString();
        if (!dimension.equals(village.center().dimension())) throw new IllegalArgumentException("Wrong village dimension");
        var plans = journal.plans().stream().filter(plan -> plan.dimension().equals(dimension)).toList();
        var owner = village.id().value();
        var reserved = plans.stream().filter(plan -> plan.villageId().filter(owner::equals).isEmpty())
                .flatMap(plan -> plan.layout().sites().stream()).map(site -> site.box()).toList();
        var seen = new HashSet<BlockPos>();
        var items = new HashMap<Identifier, Long>();
        int available = 0;
        int unloaded = 0;
        int unavailable = 0;
        for (var plan : plans) {
            if (plan.villageId().filter(owner::equals).isEmpty()) continue;
            for (var site : plan.layout().sites()) {
                for (var socket : WarehouseGeometry.chests(site.turns())) {
                    if (!socket.left()) continue;
                    var left = position(site.x(), site.floorY(), site.z(), socket.cell());
                    var right = position(site.x(), site.floorY(), site.z(), socket.partner());
                    if (!seen.add(left)) continue;
                    if (reserved.stream().anyMatch(box -> contains(box, left) || contains(box, right))) {
                        unavailable++;
                        continue;
                    }
                    var leftChunk = level.getChunkSource().getChunkNow(left.getX() >> 4, left.getZ() >> 4);
                    var rightChunk = level.getChunkSource().getChunkNow(right.getX() >> 4, right.getZ() >> 4);
                    if (leftChunk == null || rightChunk == null) {
                        unloaded++;
                        continue;
                    }
                    var direction = Direction.valueOf(socket.facing().name());
                    var first = chest(leftChunk, left, direction, ChestType.LEFT);
                    var second = chest(rightChunk, right, direction, ChestType.RIGHT);
                    if (first == null || second == null || ChestBlock.isChestBlockedAt(level, left)
                            || ChestBlock.isChestBlockedAt(level, right)) {
                        unavailable++;
                        continue;
                    }
                    count(first, items);
                    count(second, items);
                    available++;
                }
            }
        }
        return new Snapshot(available, unloaded, unavailable, items);
    }

    private static BlockPos position(int x, int y, int z, WarehouseGeometry.Cell cell) {
        return new BlockPos(x + cell.x(), y + cell.y(), z + cell.z());
    }

    private static boolean contains(Box box, BlockPos pos) {
        return pos.getX() >= box.minX() && pos.getX() <= box.maxX()
                && pos.getY() >= box.minY() && pos.getY() <= box.maxY()
                && pos.getZ() >= box.minZ() && pos.getZ() <= box.maxZ();
    }

    private static ChestBlockEntity chest(LevelChunk chunk, BlockPos position, Direction facing, ChestType type) {
        var state = chunk.getBlockState(position);
        if (!state.is(Blocks.CHEST) || state.getValue(ChestBlock.FACING) != facing || state.getValue(ChestBlock.TYPE) != type
                || !state.getFluidState().isEmpty()) return null;
        // Чтение запасов не должно открывать чужую таблицу лута в подменённом сундуке.
        return chunk.getBlockEntity(position, LevelChunk.EntityCreationType.CHECK) instanceof ChestBlockEntity chest
                && chest.getLootTable() == null ? chest : null;
    }

    private static void count(ChestBlockEntity chest, Map<Identifier, Long> items) {
        for (int slot = 0; slot < chest.getContainerSize(); slot++) {
            var stack = chest.getItem(slot);
            if (!stack.isEmpty()) items.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()), (long) stack.getCount(), Long::sum);
        }
    }
}
