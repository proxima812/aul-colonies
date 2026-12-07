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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/**
 * Общие адреса и правила доступа для учёта и доставки: пары сундуков сгенерированных складов
 * и вручную зарегистрированные контейнеры. Склады и контейнеры других поселений — запретная зона.
 */
record WarehouseContainers(List<Pair> pairs, List<Box> reserved, Set<BlockPos> foreign) {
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
        var foreign = new HashSet<BlockPos>();
        for (var container : journal.containers().containers()) {
            if (!container.dimension().equals(dimension)) continue;
            var blocks = container.blocks().stream().map(block -> new BlockPos(block.x(), block.y(), block.z())).toList();
            if (!container.villageId().equals(owner)) {
                foreign.addAll(blocks);
                continue;
            }
            var first = blocks.getFirst();
            if (!pairs.containsKey(first)) pairs.put(first, Pair.registered(first, blocks.getLast()));
        }
        return new WarehouseContainers(List.copyOf(pairs.values()), List.copyOf(reserved), Set.copyOf(foreign));
    }

    boolean isReserved(BlockPos pos) {
        return foreign.contains(pos) || reserved.stream().anyMatch(box -> contains(box, pos));
    }

    /** Блок входит в сгенерированный склад любого поселения (такие сундуки нельзя регистрировать вручную). */
    static boolean insideGeneratedWarehouse(WarehouseJournal journal, String dimension, BlockPos pos) {
        for (var plan : journal.plans()) {
            if (!plan.dimension().equals(dimension)) continue;
            for (var site : plan.layout().sites()) if (contains(site.box(), pos)) return true;
        }
        return false;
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
        if (pair.registered()) return openRegistered(level, pair, leftChunk, rightChunk);
        if (!validHalf(leftChunk, left, pair.facing(), ChestType.LEFT)
                || !validHalf(rightChunk, right, pair.facing(), ChestType.RIGHT)) return Access.UNAVAILABLE;
        var container = ChestBlock.getContainer((ChestBlock) Blocks.CHEST, leftChunk.getBlockState(left), level, left, false);
        return container != null && container.getContainerSize() == 54
                ? new Access(Status.AVAILABLE, container) : Access.UNAVAILABLE;
    }

    /**
     * Зарегистрированный сундук проверяется при каждом обращении: разрушенный, заменённый,
     * сундук с таблицей лута или пристроенная незарегистрированная половина дают UNAVAILABLE.
     */
    private static Access openRegistered(ServerLevel level, Pair pair, LevelChunk leftChunk, LevelChunk rightChunk) {
        var left = pair.left();
        var state = leftChunk.getBlockState(left);
        if (!usableChest(leftChunk, left)) return Access.UNAVAILABLE;
        if (pair.single()) {
            if (state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) return Access.UNAVAILABLE;
        } else {
            var right = pair.right();
            if (state.getValue(ChestBlock.TYPE) == ChestType.SINGLE || !usableChest(rightChunk, right)
                    || !left.relative(ChestBlock.getConnectedDirection(state)).equals(right)
                    || !right.relative(ChestBlock.getConnectedDirection(rightChunk.getBlockState(right))).equals(left)) {
                return Access.UNAVAILABLE;
            }
        }
        var container = ChestBlock.getContainer((ChestBlock) Blocks.CHEST, state, level, left, false);
        return container != null && container.getContainerSize() == (pair.single() ? 27 : 54)
                ? new Access(Status.AVAILABLE, container) : Access.UNAVAILABLE;
    }

    /** Ванильный сундук без неразвёрнутой таблицы лута (чтение не должно её открывать). */
    static boolean usableChest(LevelChunk chunk, BlockPos position) {
        return chunk.getBlockState(position).is(Blocks.CHEST)
                && chunk.getBlockEntity(position, LevelChunk.EntityCreationType.CHECK) instanceof ChestBlockEntity chest
                && chest.getLootTable() == null;
    }

    private static boolean validHalf(LevelChunk chunk, BlockPos position, Direction facing, ChestType type) {
        var state = chunk.getBlockState(position);
        if (!state.is(Blocks.CHEST) || state.getValue(ChestBlock.FACING) != facing || state.getValue(ChestBlock.TYPE) != type
                || !state.getFluidState().isEmpty()) return false;
        // Доступ не должен открывать таблицу лута в подменённом сундуке.
        return chunk.getBlockEntity(position, LevelChunk.EntityCreationType.CHECK) instanceof ChestBlockEntity chest
                && chest.getLootTable() == null;
    }

    /** Для зарегистрированного контейнера {@code facing == null}; у одиночного сундука {@code left == right}. */
    record Pair(BlockPos left, BlockPos right, Direction facing, boolean registered) {
        Pair(BlockPos left, BlockPos right, Direction facing) { this(left, right, facing, false); }
        static Pair registered(BlockPos first, BlockPos second) { return new Pair(first, second, null, true); }
        boolean includes(BlockPos pos) { return left.equals(pos) || right.equals(pos); }
        boolean single() { return left.equals(right); }
    }

    enum Status { AVAILABLE, UNLOADED, UNAVAILABLE }

    record Access(Status status, Container container) {
        private static final Access UNLOADED = new Access(Status.UNLOADED, null);
        private static final Access UNAVAILABLE = new Access(Status.UNAVAILABLE, null);
    }
}
