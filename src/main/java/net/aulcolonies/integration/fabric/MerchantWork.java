package net.aulcolonies.integration.fabric;

import net.aulcolonies.economy.MarketPlan;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Торговец (P9): везёт излишек своей деревни в соседнюю, которой он нужен ({@link VillageTrade}), сдаёт его в её склад,
 * берёт там оплату изумрудами и приносит их на свой склад. Все предметы физически проходят через инвентарь торговца:
 * забор под резервом {@code task:trade:<UUID>} в журнале нужного поселения, путь пешком отрезками по загруженной
 * местности. Если путь не удаётся за игровой день, торговец возвращается и сдаёт груз дома. Перевозка по заказу раиса (G15)
 * идёт тем же путём, но без оплаты: сданное засчитывается в заказ недели раиса ({@link VillageStates#delivered}).
 *
 * <p><b>Груз перевозки переживает рестарт.</b> Забрав товар по заказу раиса, торговец отмечает заказ грузом в пути
 * ({@link VillageStates#loaded}: его UUID и количество во вложении {@code aul_colonies:states}) и получает тег
 * {@link #CARGO_TAG} с предметом. После рестарта (поля работы только в памяти) торговец с тегом находит свой заказ и
 * довозит груз; без заказа (неделя раиса сменилась) — сдаёт его на свой склад. Отметки снимаются доставкой или возвратом
 * груза домой, поэтому заказ не выдаётся и не засчитывается дважды.
 */
final class MerchantWork implements CitizenJob {
    static final String OWNER_PREFIX = "task:trade:";
    /** Тег торговца с грузом перевозки раиса: {@code aul_colonies.cargo:<предмет>}. */
    static final String CARGO_TAG = "aul_colonies.cargo:";
    private static final int LEG = 24;
    private static final long GIVE_UP_TICKS = 24000;
    private static final int RETRY_TICKS = 200;
    private static final int UNREACHABLE_RETRY = 1200;

    private enum Stage { IDLE, FETCH, TRAVEL, DELIVER, COLLECT, RETURN, DEPOSIT, WAIT }

    private record TradeTask(ReservationLedger ledger, String owner) implements WarehouseWithdrawal.Task {
        @Override public String placeholder(String itemId) { return ""; }
    }

    private final ConstructionSites sites;
    private Stage stage = Stage.IDLE;
    private String reason = "";
    private long retryAt;
    private long startedAt;
    private VillageTrade.Deal deal;
    /** Своя деревня текущей сделки и сколько товара было в руках перед сдачей — для учёта перевозки раиса (G15). */
    private net.aulcolonies.village.VillageId home;
    private int loaded;
    /** Груз перевозки без заказа после рестарта: сдаётся на свой склад. */
    private String stray;
    private TradeTask task;
    /** Оплата сделки: изумруды покупателя, зарезервированные ещё до похода за товаром. */
    private TradeTask payment;
    private TreeMap<String, Long> wants = new TreeMap<>();
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private final WarehouseWithdrawal withdrawal = new WarehouseWithdrawal();
    /** Груз торговца: товар текущей сделки и изумруды; что сдавать — решает стадия. */
    private final WarehouseDelivery delivery = new WarehouseDelivery(this::cargo, stack -> 0);

    MerchantWork(ConstructionSites sites) {
        this.sites = sites;
    }

    private boolean cargo(ItemStack stack) {
        var id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        if (id.equals(stray)) return true;
        if (stage == Stage.DELIVER) return deal != null && id.equals(deal.item());
        return id.equals(MarketPlan.EMERALD) || deal != null && id.equals(deal.item());
    }

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        var economy = sites.economy();
        if (economy == null) { reason = "экономика сессии не подключена"; return; }
        if (CitizenJob.offDuty(level, villager)) return;
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        if (deal != null && now - startedAt > GIVE_UP_TICKS && stage != Stage.RETURN && stage != Stage.DEPOSIT) {
            release(villager);
            stage = Stage.RETURN;
            reason = "сделка не удалась за игровой день";
        }
        switch (stage) {
            case WAIT -> { if (now >= retryAt) stage = Stage.IDLE; }
            case IDLE -> idle(level, villager, village, warehouses, economy, now);
            case FETCH -> fetch(level, villager, village, warehouses, now);
            case TRAVEL -> { if (travel(level, villager, deal.buyer())) startDeliver(level, villager, warehouses, now); }
            case DELIVER -> deliver(level, villager, warehouses, economy, now);
            case COLLECT -> collect(level, villager, warehouses, now);
            case RETURN -> { if (travel(level, villager, village)) startDeposit(level, villager, village, warehouses, now); }
            case DEPOSIT -> deposit(level, villager, village, warehouses, now);
        }
    }

    private void idle(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, VillageEconomy economy, long now) {
        if (resume(level, villager, village, warehouses, now)) return;
        if (delivery.needed(villager, 1)) { startDeposit(level, villager, village, warehouses, now); return; }
        var session = net.aulcolonies.AulColoniesMod.bootstrap().session(level.getServer());
        if (session.isEmpty() || !warehouses.writable()) { waitFor(now, "журнал складов недоступен"); return; }
        var found = VillageTrade.find(level, session.get(), economy, village);
        if (found.isEmpty()) { waitFor(now, "нет сделок с соседями"); return; }
        deal = found.get();
        startedAt = now;
        home = village.id();
        payment = null;
        // G15: перевозка по заказу раиса — внутри государства и без оплаты.
        if (!deal.transport() && !reservePayment(level, villager, warehouses, economy)) {
            deal = null;
            waitFor(now, "у соседей нет свободных изумрудов");
            return;
        }
        task = new TradeTask(economy.ledger(village.id()), OWNER_PREFIX + villager.getUUID());
        wants = new TreeMap<>(Map.of(deal.item(), (long) deal.count()));
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        TaskReservations.sync(task.ledger(), task.owner(), NeedPolicy.CONSTRUCTION_PRIORITY, wants, stock, item -> "");
        if (!withdrawal.start(level, villager, village, warehouses, task, wants, blacklist.keySet())) {
            release(villager);
            waitFor(now, "склад не отдаёт товар");
            return;
        }
        reason = "";
        stage = Stage.FETCH;
    }

    /**
     * После рестарта: торговец с тегом груза ({@link #CARGO_TAG}) довозит его по своему заказу раиса, а без заказа или без
     * груза в руках снимает отметку и сдаёт найденное на свой склад. {@code true} — работа выбрана.
     */
    private boolean resume(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var tag = villager.getTags().stream().filter(value -> value.startsWith(CARGO_TAG)).findFirst();
        if (tag.isEmpty()) return false;
        var item = tag.get().substring(CARGO_TAG.length());
        var server = level.getServer();
        var me = villager.getUUID();
        int have = carried(villager, item);
        var order = VillageStates.carried(server, village.id(), me).filter(found -> found.item().equals(item));
        var buyer = order.flatMap(found -> net.aulcolonies.AulColoniesMod.bootstrap().session(server)
                        .flatMap(session -> session.villages().find(new net.aulcolonies.village.VillageId(found.to()))))
                .filter(found -> found.state() == net.aulcolonies.village.VillageState.ACTIVE
                        && found.center().dimension().equals(village.center().dimension()));
        if (have > 0 && buyer.isPresent()) {
            deal = new VillageTrade.Deal(buyer.get(), item, have, 0, true);
            home = village.id();
            loaded = have;
            startedAt = now;
            payment = null;
            reason = "";
            stage = Stage.TRAVEL;
            return true;
        }
        VillageStates.unloaded(server, village.id(), me);
        villager.removeTag(tag.get());
        if (have <= 0) return false;
        stray = item;
        startDeposit(level, villager, village, warehouses, now);
        return true;
    }

    /** Оплату резервируем сразу у покупателя: товар не уйдёт, если изумрудов у соседей уже нет. */
    private boolean reservePayment(ServerLevel level, Villager villager, WarehouseJournal warehouses, VillageEconomy economy) {
        payment = new TradeTask(economy.ledger(deal.buyer().id()), OWNER_PREFIX + villager.getUUID());
        var buyerStock = VillageEconomy.stockById(WarehouseStock.read(level, deal.buyer(), warehouses));
        var unpaid = TaskReservations.sync(payment.ledger(), payment.owner(), NeedPolicy.CONSTRUCTION_PRIORITY,
                new TreeMap<>(Map.of(MarketPlan.EMERALD, (long) deal.price())), buyerStock, item -> "");
        if (unpaid.isEmpty()) return true;
        payment.ledger().releaseOwner(payment.owner());
        payment = null;
        return false;
    }

    private void fetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = withdrawal.target();
        switch (withdrawal.tick(level, villager, village, warehouses, task, wants)) {
            case WALKING -> {}
            case TOOK, NOTHING -> {
                task.ledger().releaseOwner(task.owner());
                withdrawal.clear();
                loaded = carried(villager, deal.item());
                if (loaded == 0) { deal = null; waitFor(now, "товар забрали раньше"); return; }
                if (deal.transport() && home != null) {
                    VillageStates.loaded(level.getServer(), home, deal.buyer().id(), deal.item(), loaded, villager.getUUID());
                    villager.addTag(CARGO_TAG + deal.item());
                }
                stage = Stage.TRAVEL;
            }
            case FAILED -> {
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                task.ledger().releaseOwner(task.owner());
                withdrawal.clear();
                deal = null;
                waitFor(now, "склад с товаром недоступен");
            }
        }
    }

    /** Шаг пути к деревне отрезками по {@link #LEG} блоков; {@code true} — житель на её территории. */
    private boolean travel(ServerLevel level, Villager villager, Village target) {
        if (CitizenController.inside(target, villager.getBlockX(), villager.getBlockZ())) return true;
        var brain = villager.getBrain();
        if (brain.hasMemoryValue(MemoryModuleType.WALK_TARGET) && level.getGameTime() % 40 != 0) return false;
        var center = target.center();
        double dx = center.x() - villager.getX(), dz = center.z() - villager.getZ();
        double length = Math.max(1, Math.sqrt(dx * dx + dz * dz));
        double step = Math.min(LEG, length);
        int x = (int) Math.floor(villager.getX() + dx / length * step), z = (int) Math.floor(villager.getZ() + dz / length * step);
        var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
        if (chunk == null) { reason = "путь через незагруженную местность"; return false; }
        brain.setMemory(MemoryModuleType.WALK_TARGET, new WalkTarget(new BlockPos(x, chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15) + 1, z), SPEED, 2));
        return false;
    }

    private void startDeliver(ServerLevel level, Villager villager, WarehouseJournal warehouses, long now) {
        stage = Stage.DELIVER;
        if (!delivery.start(level, villager, deal.buyer(), warehouses, blacklist.keySet())) {
            reason = "у соседей некуда сдать товар";
            stage = Stage.RETURN;
        }
    }

    private void deliver(ServerLevel level, Villager villager, WarehouseJournal warehouses, VillageEconomy economy, long now) {
        var chest = delivery.target();
        switch (delivery.tick(level, villager, deal.buyer(), warehouses)) {
            case WALKING -> {}
            case DELIVERED -> startCollect(level, villager, warehouses, economy, now);
            case FAILED -> {
                delivery.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                stage = Stage.RETURN;
                reason = "склад соседей не принял товар";
            }
        }
    }

    /** Товар сдан: оплата — изумруды из склада покупателя под резервом в его журнале. */
    private void startCollect(ServerLevel level, Villager villager, WarehouseJournal warehouses, VillageEconomy economy, long now) {
        stage = Stage.RETURN;
        if (deal.transport()) {
            // G15: перевозка раиса без оплаты — сданное засчитывается в заказ недели раиса.
            int given = Math.max(0, loaded - carried(villager, deal.item()));
            if (home != null) VillageStates.delivered(level.getServer(), home, deal.buyer().id(), deal.item(), given, villager.getUUID());
            clearCargo(level, villager);
            return;
        }
        // G17: сделка с поселением другой фракции улучшает отношения.
        if (home != null) VillageDiplomacy.traded(level.getServer(), home, deal.buyer().id());
        task = payment != null ? payment : new TradeTask(economy.ledger(deal.buyer().id()), OWNER_PREFIX + villager.getUUID());
        wants = new TreeMap<>(Map.of(MarketPlan.EMERALD, (long) deal.price()));
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, deal.buyer(), warehouses));
        TaskReservations.sync(task.ledger(), task.owner(), NeedPolicy.CONSTRUCTION_PRIORITY, wants, stock, item -> "");
        if (withdrawal.start(level, villager, deal.buyer(), warehouses, task, wants, blacklist.keySet())) {
            stage = Stage.COLLECT;
        } else {
            task.ledger().releaseOwner(task.owner());
            reason = "у соседей нет изумрудов для оплаты";
        }
    }

    private void collect(ServerLevel level, Villager villager, WarehouseJournal warehouses, long now) {
        var chest = withdrawal.target();
        switch (withdrawal.tick(level, villager, deal.buyer(), warehouses, task, wants)) {
            case WALKING -> {}
            case TOOK, NOTHING, FAILED -> {
                if (chest != null && carried(villager, MarketPlan.EMERALD) == 0) blacklist.put(chest, now + RETRY_TICKS);
                task.ledger().releaseOwner(task.owner());
                withdrawal.clear();
                stage = Stage.RETURN;
            }
        }
    }

    private void startDeposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (!delivery.needed(villager, 1)) { clearCargo(level, villager); finish(); return; }
        if (delivery.start(level, villager, village, warehouses, blacklist.keySet())) stage = Stage.DEPOSIT;
        else waitFor(now, "свой склад не принимает груз");
    }

    private void deposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = delivery.target();
        switch (delivery.tick(level, villager, village, warehouses)) {
            case WALKING -> {}
            case DELIVERED -> { clearCargo(level, villager); finish(); }
            case FAILED -> {
                delivery.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                waitFor(now, "свой склад не принимает груз");
            }
        }
    }

    private void finish() {
        if (payment != null) payment.ledger().releaseOwner(payment.owner());
        payment = null;
        deal = null;
        stray = null;
        stage = Stage.IDLE;
    }

    /** Груз перевозки доставлен или вернулся домой: тег торговца и отметка заказа снимаются. */
    private void clearCargo(ServerLevel level, Villager villager) {
        var tags = villager.getTags().stream().filter(value -> value.startsWith(CARGO_TAG)).toList();
        if (tags.isEmpty()) return;
        tags.forEach(villager::removeTag);
        if (home != null) VillageStates.unloaded(level.getServer(), home, villager.getUUID());
    }

    private void waitFor(long now, String why) {
        reason = why;
        retryAt = now + RETRY_TICKS;
        stage = Stage.WAIT;
    }

    private static int carried(Villager villager, String item) {
        var inventory = villager.getInventory();
        int count = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(item)) count += stack.getCount();
        }
        return count;
    }

    @Override
    public void release(Villager villager) {
        CitizenJob.super.release(villager);
        withdrawal.clear();
        delivery.clear();
        if (task != null) task.ledger().releaseOwner(task.owner());
        if (payment != null) payment.ledger().releaseOwner(payment.owner());
    }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return stage != Stage.IDLE && stage != Stage.WAIT; }

    @Override
    public String stage() {
        var text = new StringBuilder(stage.name().toLowerCase(java.util.Locale.ROOT));
        if (deal != null) text.append(' ').append(deal.item()).append(" ×").append(deal.count()).append(" → ").append(deal.buyer().id().value())
                .append(deal.transport() ? " (перевозка раиса)" : "");
        if (!reason.isEmpty()) text.append(" (").append(reason).append(')');
        return text.toString();
    }
}
