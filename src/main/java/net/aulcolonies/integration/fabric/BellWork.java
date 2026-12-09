package net.aulcolonies.integration.fabric;

import net.aulcolonies.core.ModConstants;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Колокол дочернего поселения (P11, метка {@link VillageFounding#FOUNDED}) — задание строителя без стройки, как {@link RoadWork}: если у центра поселения нет
 * колокола ({@link BellPost#missing}), а на складе есть свободный настоящий колокол (его принёс игрок: колокол в выживании
 * не крафтится, а прилавок склада покупает его по норме {@code need:bell}), строитель берёт его под резервом
 * {@code task:bell:<UUID жителя>}, идёт к центру и ставит у центра, расходуя предмет. Дальше работают сводка у колокола
 * и ванильная точка сбора. Ничего не создаётся из воздуха: колокол из инвентаря — тот же предмет, что принёс игрок;
 * {@code mob_griefing=false}, нет места, недоступный склад — пауза. Только загруженные клетки.
 */
final class BellWork {
    static final String OWNER_PREFIX = "task:bell:";
    static final String ITEM = NeedPolicy.BELL_ITEM;
    /** Как часто проверяется, нужен ли колокол, пока строитель свободен. */
    static final int RECHECK_TICKS = 200;
    static final int RETRY_TICKS = 400;
    private static final double REACH = 3.0;

    private enum Stage { IDLE, FETCH, PLACE }

    private record BellTask(ReservationLedger ledger, String owner) implements WarehouseWithdrawal.Task {
        @Override public String placeholder(String itemId) { return ""; }
    }

    private final ConstructionSites sites;
    private final WarehouseWithdrawal withdrawal = new WarehouseWithdrawal();
    private final WalkProgress walk = new WalkProgress();
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private Stage stage = Stage.IDLE;
    private BellTask task;
    private TreeMap<String, Long> wants = new TreeMap<>();
    private long checkAt;
    /** Последняя проверка нашла поселение без колокола: колокол в инвентаре строителя не сдаётся обратно на склад. */
    private boolean wanted;
    private BlockPos walkingTo;

    BellWork(ConstructionSites sites) {
        this.sites = sites;
    }

    /** Один тик; {@code true} — житель занят колоколом (идёт за ним, несёт или ставит). */
    boolean tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        if (stage == Stage.IDLE) {
            if (now < checkAt) return false;
            checkAt = now + RECHECK_TICKS;
            wanted = BellPost.needed(level, village);
            if (!wanted) return false;
            if (!level.getGameRules().get(GameRules.MOB_GRIEFING)) return false;
            if (held(villager) > 0) stage = Stage.PLACE;
            else if (start(level, villager, village, warehouses)) stage = Stage.FETCH;
            else return false;
        }
        if (stage == Stage.FETCH) {
            var chest = withdrawal.target();
            var result = withdrawal.tick(level, villager, village, warehouses, task, wants);
            if (result == WarehouseWithdrawal.Result.WALKING) return true;
            if (result == WarehouseWithdrawal.Result.FAILED && chest != null) blacklist.put(chest, now + RETRY_TICKS);
            release();
            if (held(villager) == 0) {
                stage = Stage.IDLE;
                checkAt = now + RETRY_TICKS;
                return false;
            }
            stage = Stage.PLACE;
        }
        return place(level, villager, village, now);
    }

    /** Свободный (без чужих резервов) колокол есть на складе: резерв и поход за ним. */
    private boolean start(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        var economy = sites.economy();
        if (economy == null || !warehouses.writable()) return false;
        var ledger = economy.ledger(village.id());
        task = new BellTask(ledger, OWNER_PREFIX + villager.getUUID());
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        if (stock.getOrDefault(ITEM, 0L) - TaskReservations.reservedByOthers(ledger, task.owner(), "", ITEM) <= 0) {
            release();
            return false;
        }
        wants = new TreeMap<>(Map.of(ITEM, 1L));
        TaskReservations.sync(ledger, task.owner(), NeedPolicy.CONSTRUCTION_PRIORITY, wants, stock, ignored -> "");
        if (withdrawal.start(level, villager, village, warehouses, task, wants, blacklist.keySet())) return true;
        release();
        checkAt = level.getGameTime() + RETRY_TICKS;
        return false;
    }

    /** Идёт к центру и ставит колокол; {@code true} — житель занят. */
    private boolean place(ServerLevel level, Villager villager, Village village, long now) {
        if (held(villager) == 0 || !BellPost.needed(level, village)) { finishPlacing(villager, now, 0); return false; }
        var pos = BellPost.spot(level, village);
        if (pos == null) { finishPlacing(villager, now, RETRY_TICKS); return false; }
        if (!CitizenJob.close(villager, pos, REACH)) {
            if (!pos.equals(walkingTo)) {
                walkingTo = pos;
                walk.start(level);
            }
            if (walk.failed(level, villager, pos)) {
                finishPlacing(villager, now, RETRY_TICKS);
                return false;
            }
            if (villager.getBrain().hasMemoryValue(MemoryModuleType.WALK_TARGET) && now % 20 != 0) return true;
            RoadWork.walkToward(level, villager, pos);
            return true;
        }
        CitizenJob.look(villager, pos);
        if (!take(villager)) { finishPlacing(villager, now, 0); return false; }
        var state = Blocks.BELL.defaultBlockState();
        level.setBlockAndUpdate(pos, state);
        level.playSound(null, pos, state.getSoundType().getPlaceSound(), SoundSource.BLOCKS, 1.0f, 1.0f);
        villager.swing(InteractionHand.MAIN_HAND);
        ModConstants.LOGGER.info("[AUL Colonies] Villager {} placed the bell of village {} at {}", villager.getUUID(), village.id().value(), pos);
        VillageFounding.announce(level, village.center(), player -> PlayerText.t(player,
                "В поселении " + PlayerText.village(player, village.id()) + " повесили колокол: теперь у него есть сводка и точка сбора.",
                "A bell was hung in settlement " + PlayerText.village(player, village.id()) + ": it now has a summary and a meeting point."));
        wanted = false;
        finishPlacing(villager, now, RECHECK_TICKS);
        return false;
    }

    private void finishPlacing(Villager villager, long now, int delay) {
        walkingTo = null;
        stage = Stage.IDLE;
        checkAt = now + delay;
        villager.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
        villager.getBrain().eraseMemory(MemoryModuleType.LOOK_TARGET);
    }

    /** Колокол в инвентаре держится у строителя, пока поселению он нужен; иначе сдаётся на склад как обычный груз. */
    boolean keeping(ItemStack stack) {
        return wanted && stack.is(Items.BELL);
    }

    boolean active() { return stage != Stage.IDLE; }

    private static int held(Villager villager) {
        var inventory = villager.getInventory();
        int count = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.is(Items.BELL)) count += stack.getCount();
        }
        return count;
    }

    /** Расходует один колокол из инвентаря. */
    private static boolean take(Villager villager) {
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.is(Items.BELL)) {
                stack.shrink(1);
                inventory.setChanged();
                return true;
            }
        }
        return false;
    }

    private void release() {
        if (task != null) task.ledger().releaseOwner(task.owner());
        withdrawal.clear();
        wants = new TreeMap<>();
    }

    /** Строитель уходит на стройку или теряет роль: резерв снимается, цель ходьбы сбрасывается, взятый колокол остаётся у него. */
    void stop(Villager villager) {
        release();
        if (stage != Stage.IDLE) {
            villager.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
            villager.getBrain().eraseMemory(MemoryModuleType.LOOK_TARGET);
        }
        stage = Stage.IDLE;
        walkingTo = null;
    }
}
