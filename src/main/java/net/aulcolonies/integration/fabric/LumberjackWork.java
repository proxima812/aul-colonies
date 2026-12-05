package net.aulcolonies.integration.fabric;

import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.aulcolonies.worldgen.WarehousePlanner.Box;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ai.behavior.BlockPosTracker;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Рабочий цикл лесоруба: найти дерево → дойти → срубить (реальные drops в инвентарь жителя)
 * → посадить саженец → отнести брёвна в сундук склада. Движение идёт через штатную память WALK_TARGET,
 * поэтому ванильный мозг жителя сам строит путь. Работает только днём и только в загруженных чанках.
 */
final class LumberjackWork {
    private static final int SEARCH_RADIUS = 20;
    private static final int SEARCH_COOLDOWN = 60;
    private static final int CHOP_TICKS = 60;
    private static final int WALK_TIMEOUT = 600;
    private static final int MAX_LOGS = 128;
    private static final int MAX_LEAVES = 384;
    private static final int DEPOSIT_LOGS = 48;
    private static final int KEEP_SAPLINGS = 4;
    private static final float SPEED = 0.6f;
    private static final TagKey<Block> BUILDING_BLOCKS = TagKey.create(Registries.BLOCK,
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "lumberjack_building_blocks"));

    private enum Stage { SEARCH, WALK_TO_TREE, CHOP, WALK_TO_CHEST }

    private Stage stage = Stage.SEARCH;
    private BlockPos target;
    private int timer;
    private int cooldown;
    private final Map<BlockPos, Long> blacklist = new HashMap<>();

    void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        long time = level.getDayTime() % 24000;
        if (villager.isSleeping() || time > 11500 || villager.isTrading()) return;
        boolean mayHarvest = level.getGameRules().get(GameRules.MOB_GRIEFING);
        if (!mayHarvest && (stage == Stage.WALK_TO_TREE || stage == Stage.CHOP)) {
            release(villager);
            target = null;
            cooldown = 0;
            stage = Stage.SEARCH;
        }
        switch (stage) {
            case SEARCH -> search(level, villager, village, warehouses, mayHarvest);
            case WALK_TO_TREE -> walkToTree(level, villager);
            case CHOP -> chop(level, villager);
            case WALK_TO_CHEST -> walkToChest(level, villager, village, warehouses);
        }
    }

    private void search(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, boolean mayHarvest) {
        if (cooldown > 0) { cooldown--; return; }
        cooldown = SEARCH_COOLDOWN;
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        if (needsDeposit(villager, false)) { startDeposit(level, villager, village, warehouses); return; }
        var tree = mayHarvest ? findTree(level, villager.blockPosition(), village) : null;
        if (tree != null) { target = tree; timer = 0; stage = Stage.WALK_TO_TREE; return; }
        if (needsDeposit(villager, true)) startDeposit(level, villager, village, warehouses);
    }

    private void walkToTree(ServerLevel level, Villager villager) {
        if (!isTreeBase(level, target)) { stage = Stage.SEARCH; return; }
        if (close(villager, target, 3.0)) { timer = CHOP_TICKS; stage = Stage.CHOP; return; }
        if (++timer > WALK_TIMEOUT) { giveUp(level); return; }
        walk(villager, target, 1);
    }

    private void chop(ServerLevel level, Villager villager) {
        if (!isTreeBase(level, target)) { stage = Stage.SEARCH; return; }
        look(villager, target);
        if (timer % 10 == 0) villager.swing(InteractionHand.MAIN_HAND);
        if (--timer > 0) return;
        if (!fell(level, villager, target)) { giveUp(level); return; }
        replant(level, villager, target);
        target = null;
        cooldown = 0;
        stage = Stage.SEARCH;
    }

    private void walkToChest(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (close(villager, target, 2.5)) {
            var container = WarehouseChests.atDestination(level, target, village, warehouses);
            if (container == null || !deposit(villager, container)) { giveUp(level); return; }
            look(villager, target);
            villager.swing(InteractionHand.MAIN_HAND);
            target = null;
            stage = Stage.SEARCH;
            return;
        }
        if (++timer > WALK_TIMEOUT || accessibleChest(level, target) == null) { giveUp(level); return; }
        walk(villager, target, 1);
    }

    private void giveUp(ServerLevel level) {
        if (target != null) blacklist.put(target, level.getGameTime() + 2400);
        target = null;
        stage = Stage.SEARCH;
    }

    private void startDeposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        var chest = WarehouseChests.nearestFree(level, villager.blockPosition(), village, warehouses, blacklist.keySet());
        if (chest == null) return;
        target = chest;
        timer = 0;
        stage = Stage.WALK_TO_CHEST;
    }

    private static Container accessibleChest(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return null;
        var state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof ChestBlock chest)) return null;
        boolean paired = state.getValue(ChestBlock.TYPE) != ChestType.SINGLE;
        if (paired && !level.isLoaded(pos.relative(ChestBlock.getConnectedDirection(state)))) return null;
        var container = ChestBlock.getContainer(chest, state, level, pos, false);
        return paired && container != null && container.getContainerSize() != 54 ? null : container;
    }

    // --- деревья ---

    private BlockPos findTree(ServerLevel level, BlockPos origin, Village village) {
        BlockPos best = null;
        long bestDistance = Long.MAX_VALUE;
        var cursor = new BlockPos.MutableBlockPos();
        for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx++) {
            for (int dz = -SEARCH_RADIUS; dz <= SEARCH_RADIUS; dz++) {
                int x = origin.getX() + dx, z = origin.getZ() + dz;
                long distance = (long) dx * dx + (long) dz * dz;
                if (distance >= bestDistance || distance > (long) SEARCH_RADIUS * SEARCH_RADIUS) continue;
                if (!CitizenController.inside(village, x, z) && !nearEdge(village, x, z)) continue;
                if (level.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) continue;
                for (int dy = -6; dy <= 8; dy++) {
                    cursor.set(x, origin.getY() + dy, z);
                    if (!level.getBlockState(cursor).is(BlockTags.LOGS)) continue;
                    var base = cursor.immutable();
                    if (blacklist.containsKey(base) || !isTreeBase(level, base)) continue;
                    best = base;
                    bestDistance = distance;
                    break;
                }
            }
        }
        return best;
    }

    /** Лес вокруг деревни тоже годится: до 24 блоков за границей территории. */
    private static boolean nearEdge(Village village, int x, int z) {
        long dx = (long) village.center().x() - x, dz = (long) village.center().z() - z;
        long r = village.radius() + 24L;
        return dx * dx + dz * dz <= r * r;
    }

    /** Бревно под естественной листвой на подходящем грунте — кандидат на проверку перед рубкой. */
    static boolean isTreeBase(ServerLevel level, BlockPos base) {
        if (!level.isLoaded(base) || !level.getBlockState(base).is(BlockTags.LOGS)) return false;
        if (!level.getBlockState(base.below()).is(BlockTags.DIRT)) return false;
        var top = base;
        for (int i = 0; i < 32 && level.getBlockState(top.above()).is(BlockTags.LOGS); i++) top = top.above();
        for (var pos : BlockPos.betweenClosed(top.offset(-2, -2, -2), top.offset(2, 2, 2))) {
            if (!level.isLoaded(pos)) return false;
            var state = level.getBlockState(pos);
            if (state.getBlock() instanceof LeavesBlock && !state.getValue(LeavesBlock.PERSISTENT)) return true;
        }
        return false;
    }

    private static boolean fell(ServerLevel level, Villager villager, BlockPos base) {
        var logs = new ArrayList<BlockPos>();
        var seen = new HashSet<BlockPos>();
        var queue = new ArrayDeque<BlockPos>();
        queue.add(base);
        seen.add(base);
        while (!queue.isEmpty()) {
            var pos = queue.removeFirst();
            if (logs.size() >= MAX_LOGS || touchesBuilding(level, pos)) return false;
            logs.add(pos);
            for (var next : BlockPos.betweenClosed(pos.offset(-1, -1, -1), pos.offset(1, 1, 1))) {
                var immutable = next.immutable();
                if (!seen.add(immutable)) continue;
                if (!level.isLoaded(immutable)) return false;
                if (!level.getBlockState(immutable).is(BlockTags.LOGS)) continue;
                if (immutable.getY() < base.getY() || Math.abs(immutable.getX() - base.getX()) > 6
                        || Math.abs(immutable.getZ() - base.getZ()) > 6) return false;
                queue.add(immutable);
            }
        }
        var leaves = new ArrayList<BlockPos>();
        var leafQueue = new ArrayDeque<BlockPos>();
        var leafDepth = new HashMap<BlockPos, Integer>();
        for (var log : logs) { leafQueue.add(log); leafDepth.put(log, 0); }
        while (!leafQueue.isEmpty() && leaves.size() < MAX_LEAVES) {
            var pos = leafQueue.removeFirst();
            int depth = leafDepth.get(pos);
            if (depth >= 5) continue;
            for (var direction : Direction.values()) {
                var next = pos.relative(direction);
                if (leafDepth.containsKey(next) || !level.isLoaded(next)) continue;
                var state = level.getBlockState(next);
                if (state.getBlock() instanceof LeavesBlock && !state.getValue(LeavesBlock.PERSISTENT)) {
                    leafDepth.put(next, depth + 1);
                    leaves.add(next);
                    leafQueue.add(next);
                }
            }
        }
        for (var pos : logs) harvest(level, villager, pos);
        for (var pos : leaves) harvest(level, villager, pos);
        return true;
    }

    private static boolean touchesBuilding(ServerLevel level, BlockPos log) {
        for (var direction : Direction.values()) {
            var neighbor = log.relative(direction);
            if (!level.isLoaded(neighbor)) return true;
            var state = level.getBlockState(neighbor);
            if (state.is(BUILDING_BLOCKS) || state.hasBlockEntity()
                    || (state.getBlock() instanceof LeavesBlock && state.getValue(LeavesBlock.PERSISTENT))) return true;
        }
        return false;
    }

    private static void harvest(ServerLevel level, Villager villager, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) return;
        var drops = Block.getDrops(state, level, pos, level.getBlockEntity(pos), villager, ItemStack.EMPTY);
        level.destroyBlock(pos, false, villager);
        for (var drop : drops) {
            var rest = villager.getInventory().addItem(drop);
            if (!rest.isEmpty()) Block.popResource(level, villager.blockPosition(), rest);
        }
    }

    private static void replant(ServerLevel level, Villager villager, BlockPos base) {
        if (!level.getBlockState(base).isAir() || !level.getBlockState(base.below()).is(BlockTags.DIRT)) return;
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.is(ItemTags.SAPLINGS) || !(stack.getItem() instanceof BlockItem item)) continue;
            var sapling = item.getBlock().defaultBlockState();
            if (!sapling.canSurvive(level, base)) continue;
            level.setBlockAndUpdate(base, sapling);
            stack.shrink(1);
            inventory.setChanged();
            return;
        }
    }

    // --- склад ---

    private static boolean needsDeposit(Villager villager, boolean anyLogs) {
        var inventory = villager.getInventory();
        int logs = 0;
        boolean full = true;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty()) full = false;
            else if (stack.is(ItemTags.LOGS)) logs += stack.getCount();
        }
        return anyLogs ? logs > 0 : logs >= DEPOSIT_LOGS || full;
    }

    /** Всё, кроме нескольких саженцев и еды, уходит в сундук; что не влезло — остаётся у жителя. */
    private static boolean deposit(Villager villager, Container container) {
        var inventory = villager.getInventory();
        int saplings = 0;
        boolean delivered = false;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty()) continue;
            int before = stack.getCount();
            if (stack.is(ItemTags.SAPLINGS) && saplings < KEEP_SAPLINGS) {
                int keep = Math.min(stack.getCount(), KEEP_SAPLINGS - saplings);
                saplings += keep;
                if (keep == stack.getCount()) continue;
                var moved = stack.split(stack.getCount() - keep);
                var rest = HopperBlockEntity.addItem(inventory, container, moved, null);
                if (!rest.isEmpty()) stack.grow(rest.getCount());
                delivered |= stack.getCount() < before;
                continue;
            }
            if (!stack.is(ItemTags.LOGS) && !stack.is(ItemTags.SAPLINGS) && !stack.is(net.minecraft.world.item.Items.STICK)
                    && !stack.is(net.minecraft.world.item.Items.APPLE)) continue;
            var rest = HopperBlockEntity.addItem(inventory, container, stack, null);
            inventory.setItem(slot, rest);
            delivered |= rest.getCount() < before;
        }
        if (delivered) {
            inventory.setChanged();
            container.setChanged();
        }
        return delivered;
    }

    // --- движение ---

    private static void walk(Villager villager, BlockPos pos, int closeEnough) {
        villager.getBrain().setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(pos, SPEED, closeEnough));
        look(villager, pos);
    }

    private static void look(Villager villager, BlockPos pos) {
        villager.getBrain().setMemory(MemoryModuleType.LOOK_TARGET, new BlockPosTracker(pos));
    }

    private static boolean close(Villager villager, BlockPos pos, double distance) {
        return villager.distanceToSqr(pos.getX() + 0.5, villager.getY(), pos.getZ() + 0.5) <= distance * distance
                && Math.abs(villager.getY() - pos.getY()) <= 3;
    }

    void release(Villager villager) {
        villager.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
    }

    /** Связанные склады или временная зона доставки рядом с центром поселения. */
    static final class WarehouseChests {
        private WarehouseChests() {}

        static BlockPos nearestFree(ServerLevel level, BlockPos from, Village village, WarehouseJournal warehouses, Set<BlockPos> skip) {
            if (!warehouses.writable()) return null;
            var storage = WarehouseContainers.forVillage(village, warehouses);
            if (!storage.pairs().isEmpty()) return nearestPair(level, from, storage, skip);
            var box = fallbackArea(village);
            BlockPos best = null;
            double bestDistance = Double.MAX_VALUE;
            for (var pos : BlockPos.betweenClosed(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ())) {
                double distance = pos.distSqr(from);
                if (distance >= bestDistance || skip.contains(pos) || !allowedFallback(level, pos, box, storage)) continue;
                var container = accessibleChest(level, pos);
                if (container == null || !hasSpace(container)) continue;
                best = pos.immutable();
                bestDistance = distance;
            }
            return best;
        }

        private static BlockPos nearestPair(ServerLevel level, BlockPos from, WarehouseContainers storage, Set<BlockPos> skip) {
            BlockPos best = null;
            double bestDistance = Double.MAX_VALUE;
            for (var pair : storage.pairs()) {
                double leftDistance = skip.contains(pair.left()) ? Double.POSITIVE_INFINITY : pair.left().distSqr(from);
                double rightDistance = skip.contains(pair.right()) ? Double.POSITIVE_INFINITY : pair.right().distSqr(from);
                double distance = Math.min(leftDistance, rightDistance);
                if (distance >= bestDistance) continue;
                var container = storage.open(level, pair).container();
                if (container == null || !hasSpace(container)) continue;
                best = leftDistance <= rightDistance ? pair.left() : pair.right();
                bestDistance = distance;
            }
            return best;
        }

        private static Container atDestination(ServerLevel level, BlockPos pos, Village village, WarehouseJournal journal) {
            if (!journal.writable()) return null;
            var storage = WarehouseContainers.forVillage(village, journal);
            if (!storage.pairs().isEmpty()) {
                for (var pair : storage.pairs()) {
                    if (pair.includes(pos)) return storage.open(level, pair).container();
                }
                return null;
            }
            return allowedFallback(level, pos, fallbackArea(village), storage) ? accessibleChest(level, pos) : null;
        }

        private static Box fallbackArea(Village village) {
            var center = village.center();
            return new Box(center.x() - 12, center.y() - 4, center.z() - 12,
                    center.x() + 12, center.y() + 6, center.z() + 12);
        }

        private static boolean allowedFallback(ServerLevel level, BlockPos pos, Box box, WarehouseContainers storage) {
            if (!level.isLoaded(pos) || !WarehouseContainers.contains(box, pos) || storage.isReserved(pos)) return false;
            var state = level.getBlockState(pos);
            if (!state.is(Blocks.CHEST)) return false;
            if (state.getValue(ChestBlock.TYPE) == ChestType.SINGLE) return true;
            var other = pos.relative(ChestBlock.getConnectedDirection(state));
            return WarehouseContainers.contains(box, other) && !storage.isReserved(other);
        }

        private static boolean hasSpace(Container container) {
            for (int slot = 0; slot < container.getContainerSize(); slot++) {
                var stack = container.getItem(slot);
                if (stack.isEmpty() || stack.getCount() < stack.getMaxStackSize()) return true;
            }
            return false;
        }
    }

    String stage() { return stage.name(); }
}
