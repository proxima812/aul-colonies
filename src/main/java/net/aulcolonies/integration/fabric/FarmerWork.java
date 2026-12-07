package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Рабочий цикл фермера: найти созревшую культуру или пустую грядку на территории поселения → дойти →
 * собрать реальные drops в инвентарь → посадить семя из инвентаря → излишек урожая отнести на склад.
 * Без подходящих семян грядка остаётся пустой: культура не появляется бесплатно.
 */
final class FarmerWork implements CitizenJob {
    private static final int SEARCH_RADIUS = 24;
    private static final int SEARCH_COOLDOWN = 40;
    private static final int ACTION_TICKS = 10;
    private static final int WALK_TIMEOUT = 400;
    private static final int DEPOSIT_THRESHOLD = 32;
    private static final int KEEP_SEEDS = 16;
    /** Пауза перед повторной попыткой убрать культуру, урожай с которой не помещается в инвентарь. */
    private static final int NO_ROOM_RETRY = 200;
    /** Культура → семя, которым её сажают. Морковь и картофель одновременно урожай и семена. */
    private static final Map<Block, Item> SEEDS = Map.of(
            Blocks.WHEAT, Items.WHEAT_SEEDS,
            Blocks.CARROTS, Items.CARROT,
            Blocks.POTATOES, Items.POTATO,
            Blocks.BEETROOTS, Items.BEETROOT_SEEDS);
    private static final Set<Item> CARGO = Set.of(Items.WHEAT, Items.WHEAT_SEEDS, Items.CARROT, Items.POTATO,
            Items.POISONOUS_POTATO, Items.BEETROOT, Items.BEETROOT_SEEDS);

    private enum Stage { SEARCH, WALK_TO_FIELD, WORK, WALK_TO_CHEST }

    private Stage stage = Stage.SEARCH;
    private BlockPos target;
    private int timer;
    private int cooldown;
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private final WarehouseDelivery delivery = new WarehouseDelivery(stack -> CARGO.contains(stack.getItem()),
            stack -> SEEDS.containsValue(stack.getItem()) ? KEEP_SEEDS : 0);

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (CitizenJob.offDuty(level, villager)) return;
        // Как у ванильного фермера: без mob_griefing житель не меняет блоки, но доставка остаётся.
        boolean mayFarm = level.getGameRules().get(GameRules.MOB_GRIEFING);
        if (!mayFarm && (stage == Stage.WALK_TO_FIELD || stage == Stage.WORK)) {
            release(villager);
            target = null;
            cooldown = 0;
            stage = Stage.SEARCH;
        }
        switch (stage) {
            case SEARCH -> search(level, villager, village, warehouses, mayFarm);
            case WALK_TO_FIELD -> walkToField(level, villager);
            case WORK -> work(level, villager);
            case WALK_TO_CHEST -> walkToChest(level, villager, village, warehouses);
        }
    }

    private void search(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, boolean mayFarm) {
        if (cooldown > 0) { cooldown--; return; }
        cooldown = SEARCH_COOLDOWN;
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        // Склад полон или недоступен: урожай остаётся в инвентаре, а работа на поле продолжается, пока он помещается.
        if (delivery.needed(villager, DEPOSIT_THRESHOLD) && startDeposit(level, villager, village, warehouses)) return;
        var plot = mayFarm ? findPlot(level, villager, village) : null;
        if (plot != null) { target = plot; timer = 0; stage = Stage.WALK_TO_FIELD; return; }
        if (delivery.needed(villager, 1)) startDeposit(level, villager, village, warehouses);
    }

    private void walkToField(ServerLevel level, Villager villager) {
        if (!workable(level, villager, target)) { next(); return; }
        if (CitizenJob.close(villager, target, 1.5)) { timer = ACTION_TICKS; stage = Stage.WORK; return; }
        if (++timer > WALK_TIMEOUT) { giveUp(level, target); return; }
        CitizenJob.walk(villager, target, 0);
    }

    private void work(ServerLevel level, Villager villager) {
        if (!workable(level, villager, target)) { next(); return; }
        CitizenJob.look(villager, target);
        if (--timer > 0) return;
        var state = level.getBlockState(target);
        if (state.getBlock() instanceof CropBlock) {
            var drops = Block.getDrops(state, level, target, null, villager, ItemStack.EMPTY);
            // Урожай, который не помещается, упал бы на землю и пропал; культура остаётся на грядке.
            if (!fits(villager.getInventory(), drops)) {
                blacklist.put(target, level.getGameTime() + NO_ROOM_RETRY);
                next();
                return;
            }
            villager.swing(InteractionHand.MAIN_HAND);
            harvest(level, villager, target, drops);
        } else {
            villager.swing(InteractionHand.MAIN_HAND);
        }
        plant(level, villager, target);
        next();
    }

    private void walkToChest(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        var chest = delivery.target();
        switch (delivery.tick(level, villager, village, warehouses)) {
            case WALKING -> {}
            case DELIVERED -> stage = Stage.SEARCH;
            case FAILED -> { delivery.clear(); giveUp(level, chest); }
        }
    }

    /** Сразу ищем следующую грядку: соседние участки поля обрабатываются подряд. */
    private void next() {
        target = null;
        cooldown = 0;
        stage = Stage.SEARCH;
    }

    private void giveUp(ServerLevel level, BlockPos failed) {
        if (failed != null) blacklist.put(failed, level.getGameTime() + 2400);
        target = null;
        stage = Stage.SEARCH;
    }

    private boolean startDeposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (!delivery.start(level, villager, village, warehouses, blacklist.keySet())) return false;
        stage = Stage.WALK_TO_CHEST;
        return true;
    }

    // --- поле ---

    private BlockPos findPlot(ServerLevel level, Villager villager, Village village) {
        var origin = villager.blockPosition();
        BlockPos best = null;
        long bestDistance = Long.MAX_VALUE;
        var cursor = new BlockPos.MutableBlockPos();
        for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx++) {
            for (int dz = -SEARCH_RADIUS; dz <= SEARCH_RADIUS; dz++) {
                int x = origin.getX() + dx, z = origin.getZ() + dz;
                for (int dy = -4; dy <= 4; dy++) {
                    long distance = (long) dx * dx + (long) dz * dz + (long) dy * dy;
                    if (distance >= bestDistance) continue;
                    if (!CitizenController.inside(village, x, z)) break;
                    if (level.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) break;
                    cursor.set(x, origin.getY() + dy, z);
                    if (blacklist.containsKey(cursor) || !workable(level, villager, cursor)) continue;
                    best = cursor.immutable();
                    bestDistance = distance;
                }
            }
        }
        return best;
    }

    /** Созревшая культура или пустая грядка, для которой у жителя есть семя. */
    private static boolean workable(ServerLevel level, Villager villager, BlockPos pos) {
        if (!level.isLoaded(pos) || !level.getBlockState(pos.below()).is(Blocks.FARMLAND)) return false;
        var state = level.getBlockState(pos);
        if (state.getBlock() instanceof CropBlock crop) return crop.isMaxAge(state) && SEEDS.containsKey(crop);
        return state.isAir() && seedSlot(villager, level, pos) >= 0;
    }

    private static void harvest(ServerLevel level, Villager villager, BlockPos pos, List<ItemStack> drops) {
        level.destroyBlock(pos, false, villager);
        for (var drop : drops) {
            var rest = villager.getInventory().addItem(drop);
            if (!rest.isEmpty()) Block.popResource(level, villager.blockPosition(), rest);
        }
    }

    /** Поместятся ли все drops в инвентарь, не изменяя его. */
    private static boolean fits(SimpleContainer inventory, List<ItemStack> drops) {
        var copy = new SimpleContainer(inventory.getContainerSize());
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) copy.setItem(slot, inventory.getItem(slot).copy());
        for (var drop : drops) {
            if (!copy.addItem(drop.copy()).isEmpty()) return false;
        }
        return true;
    }

    private static void plant(ServerLevel level, Villager villager, BlockPos pos) {
        if (!level.getBlockState(pos).isAir()) return;
        int slot = seedSlot(villager, level, pos);
        if (slot < 0) return;
        var inventory = villager.getInventory();
        var stack = inventory.getItem(slot);
        var crop = ((BlockItem) stack.getItem()).getBlock().defaultBlockState();
        level.setBlockAndUpdate(pos, crop);
        level.gameEvent(GameEvent.BLOCK_PLACE, pos, GameEvent.Context.of(villager, crop));
        stack.shrink(1);
        inventory.setChanged();
    }

    /** Слот с семенем, которое приживётся на этой грядке; -1, если такого нет. */
    private static int seedSlot(Villager villager, ServerLevel level, BlockPos pos) {
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty() || !SEEDS.containsValue(stack.getItem()) || !(stack.getItem() instanceof BlockItem item)) continue;
            if (item.getBlock().defaultBlockState().canSurvive(level, pos)) return slot;
        }
        return -1;
    }

    @Override
    public String stage() { return stage.name(); }
}
