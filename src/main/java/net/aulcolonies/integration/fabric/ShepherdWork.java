package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.economy.ItemSpec;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.economy.WorkOrderSource;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.AABB;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Рабочий цикл пастуха (A29) по заказам {@code SHEPHERD}: найти на территории (и в {@link #MARGIN} блоках вокруг) взрослую
 * нестриженую овцу, шерсть которой нужна заказам, → подойти → остричь ванильной стрижкой ({@link Sheep#shear}: настоящая
 * таблица лута, овца остаётся живой и обрастает, поедая траву) → собрать выпавшую шерсть в инвентарь → сдать на склад.
 * Без заказов пастух не стрижёт. При {@code mob_griefing=false} работа стоит. Работает днём. Серверный поток.
 *
 * <p>С 2026-12-09 ножницы настоящие ({@link ToolSupply}): пастух берёт их со склада, каждая стрижка изнашивает их на единицу;
 * без ножниц на складе заказы шерсти на время отдаются игроку, а план просит ножницы.
 */
final class ShepherdWork implements CitizenJob {
    static final int MARGIN = 24;
    private static final int SEARCH_COOLDOWN = 40;
    private static final int DEPOSIT_THRESHOLD = 32;
    private static final int RETRY_TICKS = 100;
    private static final int UNREACHABLE_RETRY = 400;
    private static final int WALK_TIMEOUT = 400;

    private enum Stage { SEARCH, TOOL, WALK, DEPOSIT, WAIT }

    private final WorkOrderSource orders;
    private Stage stage = Stage.SEARCH;
    private Stage resume = Stage.SEARCH;
    private String reason = "";
    private long retryAt;
    private int timer;
    private int walked;
    private UUID target;
    private final Set<Item> sheared = new HashSet<>();
    private final Map<UUID, Long> skip = new HashMap<>();
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private final WarehouseDelivery delivery = new WarehouseDelivery(stack -> sheared.contains(stack.getItem()), stack -> 0);

    private final ConstructionSites sites;
    private final ToolSupply shears = new ToolSupply(ToolSupply.Kind.SHEARS);

    ShepherdWork(ConstructionSites sites, WorkOrderSource orders) {
        this.sites = sites;
        this.orders = orders;
    }

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (CitizenJob.offDuty(level, villager)) return;
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        skip.values().removeIf(until -> until < now);
        switch (stage) {
            case WAIT -> { if (now >= retryAt) { stage = resume; reason = ""; } }
            case SEARCH -> search(level, villager, village, warehouses, now);
            case TOOL -> {
                switch (shears.tick(level, villager, village, warehouses)) {
                    case WALKING -> {}
                    case TOOK -> { stage = Stage.SEARCH; timer = 0; }
                    case MISSING -> waitFor(now, "не удалось взять ножницы", Stage.SEARCH);
                }
            }
            case WALK -> walkAndShear(level, villager, now);
            case DEPOSIT -> deposit(level, villager, village, warehouses, now);
        }
    }

    private void search(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (--timer > 0) return;
        timer = SEARCH_COOLDOWN;
        var open = orders.orders(village.id(), Profession.SHEPHERD);
        boolean covers = open.stream().anyMatch(order -> carried(villager, order.item()) >= order.count());
        if ((covers || delivery.needed(villager, DEPOSIT_THRESHOLD)) && startDeposit(level, villager, village, warehouses)) return;
        if (open.isEmpty()) {
            if (delivery.needed(villager, 1) && startDeposit(level, villager, village, warehouses)) return;
            reason = "нет заказов";
            return;
        }
        if (!level.getGameRules().get(GameRules.MOB_GRIEFING)) {
            waitFor(now, "mob_griefing=false: стричь нельзя", Stage.SEARCH);
            return;
        }
        if (shears.held(villager).isEmpty()) {
            var economy = sites.economy();
            if (economy != null && shears.start(level, villager, village, warehouses, economy.ledger(village.id()), blacklist.keySet())) {
                stage = Stage.TOOL;
                return;
            }
            if (delivery.needed(villager, 1) && startDeposit(level, villager, village, warehouses)) return;
            reason = "нет ножниц";
            // Без ножниц стричь нечем: план на время отдаст шерсть игроку и попросит ножницы (A30).
            for (var order : open) orders.unavailable(village.id(), order.item(), ToolSupply.Kind.SHEARS.missing, now);
            return;
        }
        var sheep = nearest(level, village, villager, open);
        if (sheep == null) {
            if (delivery.needed(villager, 1) && startDeposit(level, villager, village, warehouses)) return;
            reason = "нет овец для заказа " + open.getFirst().item().key();
            // План на время отдаст эту шерсть игроку (A30).
            for (var order : open) orders.unavailable(village.id(), order.item(), "нет овец", now);
            return;
        }
        reason = "";
        target = sheep.getUUID();
        walked = 0;
        stage = Stage.WALK;
    }

    /** Ближайшая к пастуху овца, готовая к стрижке, чья шерсть подходит открытому заказу. */
    private Sheep nearest(ServerLevel level, Village village, Villager villager, List<WorkOrder> open) {
        var center = village.center();
        long reach = (long) village.radius() + MARGIN;
        var box = new AABB(center.x() - reach, center.y() - 24, center.z() - reach, center.x() + reach + 1, center.y() + 24, center.z() + reach + 1);
        Sheep best = null;
        double bestDistance = Double.MAX_VALUE;
        for (var sheep : level.getEntitiesOfClass(Sheep.class, box, sheep -> sheep.isAlive() && sheep.readyForShearing())) {
            if (skip.containsKey(sheep.getUUID())) continue;
            long dx = sheep.getBlockX() - center.x(), dz = sheep.getBlockZ() - center.z();
            if (dx * dx + dz * dz > reach * reach) continue;
            String wool = itemId(wool(sheep));
            if (open.stream().noneMatch(order -> order.item().matches(wool, VillageEconomy.CATALOG))) continue;
            double distance = sheep.distanceToSqr(villager);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = sheep;
            }
        }
        return best;
    }

    private void walkAndShear(ServerLevel level, Villager villager, long now) {
        var entity = target == null ? null : level.getEntity(target);
        if (!(entity instanceof Sheep sheep) || !sheep.isAlive() || !sheep.readyForShearing()) {
            target = null;
            stage = Stage.SEARCH;
            return;
        }
        if (villager.distanceToSqr(sheep) > 2.5 * 2.5) {
            CitizenJob.walk(villager, sheep.blockPosition(), 1);
            if (++walked > WALK_TIMEOUT) {
                skip.put(sheep.getUUID(), now + UNREACHABLE_RETRY);
                target = null;
                stage = Stage.SEARCH;
            }
            return;
        }
        if (!hasRoom(villager)) {
            target = null;
            stage = Stage.SEARCH;
            timer = 0;
            if (!delivery.needed(villager, 1)) waitFor(now, "инвентарь полон чужим грузом", Stage.SEARCH);
            return;
        }
        CitizenJob.look(villager, sheep.blockPosition());
        // Ванильная стрижка: таблица лута овцы, звук, овца острижена и обрастёт сама. Выпавшую шерсть пастух подбирает.
        var tool = shears.held(villager);
        if (tool.isEmpty()) {
            target = null;
            stage = Stage.SEARCH;
            return;
        }
        sheep.shear(level, SoundSource.NEUTRAL, tool);
        ToolSupply.wear(level, villager, tool);
        villager.swing(InteractionHand.MAIN_HAND);
        collect(level, villager, sheep);
        target = null;
        stage = Stage.SEARCH;
        timer = 0;
    }

    /** Шерсть, выпавшая при стрижке в этом тике рядом с овцой, — в инвентарь пастуха; что не влезло, остаётся лежать. */
    private void collect(ServerLevel level, Villager villager, Sheep sheep) {
        for (var drop : level.getEntitiesOfClass(ItemEntity.class, sheep.getBoundingBox().inflate(2.0),
                drop -> drop.isAlive() && drop.tickCount == 0 && drop.getItem().is(ItemTags.WOOL))) {
            var stack = drop.getItem();
            sheared.add(stack.getItem());
            var rest = villager.getInventory().addItem(stack.copy());
            if (rest.isEmpty()) drop.discard();
            else drop.setItem(rest);
        }
    }

    private void deposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = delivery.target();
        switch (delivery.tick(level, villager, village, warehouses)) {
            case WALKING -> {}
            case DELIVERED -> { delivery.clear(); stage = Stage.SEARCH; timer = 0; }
            case FAILED -> {
                delivery.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                waitFor(now, "склад полон или недоступен", Stage.SEARCH);
            }
        }
    }

    private boolean startDeposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (!delivery.needed(villager, 1) || !delivery.start(level, villager, village, warehouses, blacklist.keySet())) return false;
        CitizenJob.super.release(villager);
        stage = Stage.DEPOSIT;
        return true;
    }

    /** Место хотя бы под одну стопку шерсти: стрижка даёт 1–3 клока одного цвета. */
    private static boolean hasRoom(Villager villager) {
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty() || (stack.is(ItemTags.WOOL) && stack.getCount() <= stack.getMaxStackSize() - 3)) return true;
        }
        return false;
    }

    private long carried(Villager villager, ItemSpec spec) {
        var inventory = villager.getInventory();
        long count = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.isEmpty() && sheared.contains(stack.getItem()) && spec.matches(itemId(stack.getItem()), VillageEconomy.CATALOG)) {
                count += stack.getCount();
            }
        }
        return count;
    }

    /** Шерсть цвета овцы ({@code minecraft:<цвет>_wool}). */
    private static Item wool(Sheep sheep) {
        return BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.withDefaultNamespace(sheep.getColor().getSerializedName() + "_wool"));
    }

    private void waitFor(long now, String why, Stage after) {
        reason = why;
        retryAt = now + RETRY_TICKS;
        resume = after;
        stage = Stage.WAIT;
    }

    private static String itemId(Item item) { return BuiltInRegistries.ITEM.getKey(item).toString(); }

    @Override
    public void release(Villager villager) {
        target = null;
        delivery.clear();
        shears.release();
        stage = Stage.SEARCH;
        CitizenJob.super.release(villager);
    }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return stage == Stage.DEPOSIT || delivery.target() != null; }

    @Override
    public String stage() {
        if (stage == Stage.WAIT) return "WAIT: " + reason;
        if (stage == Stage.SEARCH && !reason.isEmpty()) return reason;
        return stage.name();
    }
}
