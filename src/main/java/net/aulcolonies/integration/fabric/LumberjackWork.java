package net.aulcolonies.integration.fabric;

import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/**
 * Рабочий цикл лесоруба: найти дерево → дойти → срубить (реальные drops в инвентарь жителя)
 * → посадить саженец → отнести брёвна в сундук склада. Движение идёт через штатную память WALK_TARGET,
 * поэтому ванильный мозг жителя сам строит путь. Работает только днём и только в загруженных чанках.
 */
final class LumberjackWork implements CitizenJob {
    private static final int SEARCH_RADIUS = 20;
    private static final int SEARCH_COOLDOWN = 60;
    private static final int CHOP_TICKS = 60;
    private static final int MAX_LOGS = 128;
    private static final int MAX_LEAVES = 384;
    private static final int DEPOSIT_LOGS = 48;
    private static final int KEEP_SAPLINGS = 4;
    private static final TagKey<Block> BUILDING_BLOCKS = TagKey.create(Registries.BLOCK,
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "lumberjack_building_blocks"));

    private enum Stage { SEARCH, WALK_TO_TREE, CHOP, WALK_TO_CHEST }

    private Stage stage = Stage.SEARCH;
    private BlockPos target;
    private int timer;
    private final WalkProgress walk = new WalkProgress();
    private int cooldown;
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private final WarehouseDelivery delivery = new WarehouseDelivery(LumberjackWork::isCargo,
            stack -> stack.is(ItemTags.SAPLINGS) ? KEEP_SAPLINGS : 0);

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (CitizenJob.offDuty(level, villager)) return;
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
        if (delivery.needed(villager, DEPOSIT_LOGS)) { startDeposit(level, villager, village, warehouses); return; }
        var tree = mayHarvest ? findTree(level, villager.blockPosition(), village) : null;
        if (tree != null) { target = tree; walk.start(level); stage = Stage.WALK_TO_TREE; return; }
        if (delivery.needed(villager, 1)) startDeposit(level, villager, village, warehouses);
    }

    private void walkToTree(ServerLevel level, Villager villager) {
        if (!isTreeBase(level, target)) { stage = Stage.SEARCH; return; }
        if (CitizenJob.close(villager, target, 3.0)) { timer = CHOP_TICKS; stage = Stage.CHOP; return; }
        if (walk.failed(level, villager, target)) { release(villager); giveUp(level, target); return; }
        CitizenJob.walk(villager, target, 1);
    }

    private void chop(ServerLevel level, Villager villager) {
        if (!isTreeBase(level, target)) { stage = Stage.SEARCH; return; }
        CitizenJob.look(villager, target);
        if (timer % 10 == 0) villager.swing(InteractionHand.MAIN_HAND);
        if (--timer > 0) return;
        if (!fell(level, villager, target)) { giveUp(level, target); return; }
        replant(level, villager, target);
        target = null;
        cooldown = 0;
        stage = Stage.SEARCH;
    }

    private void walkToChest(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        var chest = delivery.target();
        switch (delivery.tick(level, villager, village, warehouses)) {
            case WALKING -> {}
            case DELIVERED -> stage = Stage.SEARCH;
            case FAILED -> { delivery.clear(); giveUp(level, chest); }
        }
    }

    private void giveUp(ServerLevel level, BlockPos failed) {
        if (failed != null) blacklist.put(failed, level.getGameTime() + 2400);
        target = null;
        stage = Stage.SEARCH;
    }

    private void startDeposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (delivery.start(level, villager, village, warehouses, blacklist.keySet())) stage = Stage.WALK_TO_CHEST;
    }

    private static boolean isCargo(ItemStack stack) {
        return stack.is(ItemTags.LOGS) || stack.is(ItemTags.SAPLINGS) || stack.is(Items.STICK) || stack.is(Items.APPLE);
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
                    if (blacklist.containsKey(base) || ProtectedBlocks.isProtected(level, base) || !isTreeBase(level, base)) continue;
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
            if (logs.size() >= MAX_LOGS || ProtectedBlocks.isProtected(level, pos) || touchesBuilding(level, pos)) return false;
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

    @Override
    public String stage() { return stage.name(); }
}
