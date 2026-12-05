package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.aulcolonies.worldgen.WarehouseGeometry;
import net.aulcolonies.worldgen.WarehousePlanner.Box;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Общие адреса и правила доступа для учёта и доставки. */
record WarehouseContainers(List<Pair> pairs, List<Box> reserved) {
    static WarehouseContainers forVillage(Village village, WarehouseJournal journal) {
        var pairs = new LinkedHashMap<BlockPos, Pair>();
        var reserved = new ArrayList<Box>();
        var owner = village.id().value();
        var dimension = village.center().dimension();
        for (var plan : journal.plans()) {
            if (!plan.dimension().equals(dimension)) continue;
            boolean owned = plan.villageId().filter(owner::equals).isPresent();
            for (var site : plan.layout().sites()) {
                if (!owned) {
                    reserved.add(site.box());
                    continue;
                }
                var origin = new BlockPos(site.x(), site.floorY(), site.z());
                for (var socket : WarehouseGeometry.chests(site.turns())) {
                    if (!socket.left()) continue;
                    var cell = socket.cell();
                    var partner = socket.partner();
                    var left = origin.offset(cell.x(), cell.y(), cell.z());
                    var right = origin.offset(partner.x(), partner.y(), partner.z());
                    pairs.putIfAbsent(left, new Pair(left, right, Direction.valueOf(socket.facing().name())));
                }
            }
        }
        return new WarehouseContainers(List.copyOf(pairs.values()), List.copyOf(reserved));
    }

    boolean isReserved(BlockPos pos) {
        return reserved.stream().anyMatch(box -> contains(box, pos));
    }

    static boolean contains(Box box, BlockPos pos) {
        return pos.getX() >= box.minX() && pos.getX() <= box.maxX()
                && pos.getY() >= box.minY() && pos.getY() <= box.maxY()
                && pos.getZ() >= box.minZ() && pos.getZ() <= box.maxZ();
    }

    Access open(ServerLevel level, Pair pair) {
        var left = pair.left();
        var right = pair.right();
        if (isReserved(left) || isReserved(right)) return Access.UNAVAILABLE;
        var leftChunk = level.getChunkSource().getChunkNow(left.getX() >> 4, left.getZ() >> 4);
        var rightChunk = level.getChunkSource().getChunkNow(right.getX() >> 4, right.getZ() >> 4);
        if (leftChunk == null || rightChunk == null) return Access.UNLOADED;
        if (!validHalf(leftChunk, left, pair.facing(), ChestType.LEFT)
                || !validHalf(rightChunk, right, pair.facing(), ChestType.RIGHT)) return Access.UNAVAILABLE;
        var container = ChestBlock.getContainer((ChestBlock) Blocks.CHEST, leftChunk.getBlockState(left), level, left, false);
        return container != null && container.getContainerSize() == 54
                ? new Access(Status.AVAILABLE, container) : Access.UNAVAILABLE;
    }

    private static boolean validHalf(LevelChunk chunk, BlockPos position, Direction facing, ChestType type) {
        var state = chunk.getBlockState(position);
        if (!state.is(Blocks.CHEST) || state.getValue(ChestBlock.FACING) != facing || state.getValue(ChestBlock.TYPE) != type
                || !state.getFluidState().isEmpty()) return false;
        // Доступ не должен открывать таблицу лута в подменённом сундуке.
        return chunk.getBlockEntity(position, LevelChunk.EntityCreationType.CHECK) instanceof ChestBlockEntity chest
                && chest.getLootTable() == null;
    }

    record Pair(BlockPos left, BlockPos right, Direction facing) {
        boolean includes(BlockPos pos) { return left.equals(pos) || right.equals(pos); }
    }

    enum Status { AVAILABLE, UNLOADED, UNAVAILABLE }

    record Access(Status status, Container container) {
        private static final Access UNLOADED = new Access(Status.UNLOADED, null);
        private static final Access UNAVAILABLE = new Access(Status.UNAVAILABLE, null);
    }
}
