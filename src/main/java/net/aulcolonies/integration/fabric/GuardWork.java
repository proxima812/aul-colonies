package net.aulcolonies.integration.fabric;

import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Стражник (волна 6, первая обязанность — освещение): днём находит тёмные места территории ({@link LightingSurvey}), берёт
 * со склада факелы под резерв {@code task:light:<UUID>} и ставит их по одному, расходуя настоящий факел из инвентаря.
 * Без факелов на складе ждёт: их изготавливает ремесленник по запросу плана (палка и уголь или древесный уголь).
 * При {@code mob_griefing=false} блоки не ставятся. Когда территория освещена, несённые факелы относит на склад.
 */
final class GuardWork implements CitizenJob {
    static final String OWNER_PREFIX = "task:light:";
    /** Факелов за одну поездку на склад. */
    static final int BATCH = 16;
    static final int SEARCH_LIMIT = 64;
    private static final int SEARCH_COOLDOWN = 40;
    private static final int RETRY_TICKS = 200;
    private static final int UNREACHABLE_RETRY = 1200;
    private static final String NO_PLACEHOLDER = "";
    private static final String TORCH = "minecraft:torch";

    private enum Stage { SEARCH, FETCH, WALK, DEPOSIT, WAIT }

    private record LightTask(ReservationLedger ledger, String owner) implements WarehouseWithdrawal.Task {
        @Override public String placeholder(String itemId) { return NO_PLACEHOLDER; }
    }

    private final ConstructionSites sites;
    private Stage stage = Stage.SEARCH;
    private Stage resume = Stage.SEARCH;
    private String reason = "";
    private long retryAt;
    private int timer;
    private BlockPos target;
    private LightTask task;
    private TreeMap<String, Long> wants = new TreeMap<>();
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private final WarehouseWithdrawal withdrawal = new WarehouseWithdrawal();
    private final WarehouseDelivery delivery = new WarehouseDelivery(stack -> stack.is(Items.TORCH), stack -> 0);
    private final WalkProgress walk = new WalkProgress();

    GuardWork(ConstructionSites sites) {
        this.sites = sites;
    }

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        var economy = sites.economy();
        if (economy == null) {
            reason = "экономика сессии не подключена";
            return;
        }
        var ledger = economy.ledger(village.id());
        if (task == null || task.ledger() != ledger) task = new LightTask(ledger, OWNER_PREFIX + villager.getUUID());
        if (CitizenJob.offDuty(level, villager)) return;
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        switch (stage) {
            case WAIT -> { if (now >= retryAt) { stage = resume; reason = ""; } }
            case SEARCH -> search(level, villager, village, warehouses, now);
            case FETCH -> fetch(level, villager, village, warehouses, now);
            case WALK -> walkAndPlace(level, villager, now);
            case DEPOSIT -> deposit(level, villager, village, warehouses, now);
        }
    }

    private void search(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (--timer > 0) return;
        timer = SEARCH_COOLDOWN;
        if (!level.getGameRules().get(GameRules.MOB_GRIEFING)) {
            waitFor(now, "mob_griefing=false: ставить факелы нельзя", Stage.SEARCH);
            return;
        }
        var spots = LightingSurvey.darkSpots(level, village, SEARCH_LIMIT).stream().filter(spot -> !blacklist.containsKey(spot)).toList();
        int carried = torches(villager);
        if (spots.isEmpty()) {
            task.ledger().releaseOwner(task.owner());
            if (carried > 0 && delivery.start(level, villager, village, warehouses, blacklist.keySet())) {
                stage = Stage.DEPOSIT;
                return;
            }
            reason = "территория освещена";
            return;
        }
        if (carried > 0) {
            var from = villager.blockPosition();
            target = spots.stream().min(java.util.Comparator.comparingDouble(spot -> spot.distSqr(from))).orElseThrow();
            walk.start(level);
            reason = "";
            stage = Stage.WALK;
            return;
        }
        if (!warehouses.writable()) {
            waitFor(now, "журнал складов в защитном режиме", Stage.SEARCH);
            return;
        }
        wants = new TreeMap<>(Map.of(TORCH, (long) Math.min(BATCH, spots.size())));
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        TaskReservations.sync(task.ledger(), task.owner(), NeedPolicy.CONSTRUCTION_PRIORITY, wants, stock, item -> NO_PLACEHOLDER);
        if (withdrawal.start(level, villager, village, warehouses, task, wants, blacklist.keySet())) {
            stage = Stage.FETCH;
            return;
        }
        task.ledger().releaseOwner(task.owner());
        waitFor(now, "нет факелов на складе: тёмных мест " + spots.size(), Stage.SEARCH);
    }

    private void fetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = withdrawal.target();
        switch (withdrawal.tick(level, villager, village, warehouses, task, wants)) {
            case WALKING -> {}
            case TOOK, NOTHING -> {
                if (chest != null && torches(villager) == 0) blacklist.put(chest, now + RETRY_TICKS);
                endFetch();
            }
            case FAILED -> {
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                endFetch();
            }
        }
    }

    private void endFetch() {
        task.ledger().releaseOwner(task.owner());
        withdrawal.clear();
        stage = Stage.SEARCH;
        timer = 0;
    }

    private void walkAndPlace(ServerLevel level, Villager villager, long now) {
        if (target == null || !LightingSurvey.stillDark(level, target)) {
            target = null;
            stage = Stage.SEARCH;
            timer = 0;
            return;
        }
        if (!CitizenJob.close(villager, target, 2.5)) {
            CitizenJob.walk(villager, target, 1);
            if (walk.failed(level, villager, target)) {
                blacklist.put(target, now + UNREACHABLE_RETRY);
                target = null;
                stage = Stage.SEARCH;
            }
            return;
        }
        if (!take(villager)) {
            target = null;
            stage = Stage.SEARCH;
            return;
        }
        CitizenJob.look(villager, target);
        level.setBlockAndUpdate(target, Blocks.TORCH.defaultBlockState());
        level.playSound(null, target, SoundEvents.WOOD_PLACE, SoundSource.BLOCKS, 1.0f, 1.0f);
        villager.swing(InteractionHand.MAIN_HAND);
        target = null;
        stage = Stage.SEARCH;
        timer = 0;
    }

    private void deposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = delivery.target();
        switch (delivery.tick(level, villager, village, warehouses)) {
            case WALKING -> {}
            case DELIVERED -> stage = Stage.SEARCH;
            case FAILED -> {
                delivery.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                waitFor(now, "склад не принимает факелы", Stage.SEARCH);
            }
        }
    }

    private void waitFor(long now, String why, Stage after) {
        reason = why;
        retryAt = now + RETRY_TICKS;
        resume = after;
        stage = Stage.WAIT;
    }

    private static int torches(Villager villager) {
        var inventory = villager.getInventory();
        int count = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.is(Items.TORCH)) count += stack.getCount();
        }
        return count;
    }

    /** Расходует один настоящий факел из инвентаря. */
    private static boolean take(Villager villager) {
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            ItemStack stack = inventory.getItem(slot);
            if (stack.is(Items.TORCH)) {
                stack.shrink(1);
                inventory.setChanged();
                return true;
            }
        }
        return false;
    }

    /** Житель больше не стражник: резерв снимается, факелы сдаст общий шаг смены роли. */
    @Override
    public void release(Villager villager) {
        CitizenJob.super.release(villager);
        withdrawal.clear();
        delivery.clear();
        if (task != null) task.ledger().releaseOwner(task.owner());
        target = null;
        stage = Stage.SEARCH;
    }

    @Override
    public String stage() {
        var text = new StringBuilder(stage.name().toLowerCase(java.util.Locale.ROOT));
        if (target != null) text.append(' ').append(target.toShortString());
        if (!reason.isEmpty()) text.append(" (").append(reason).append(')');
        return text.toString();
    }
}
