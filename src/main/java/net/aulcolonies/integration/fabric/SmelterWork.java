package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.economy.RequestPlanner;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.economy.WorkOrderSource;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * Рабочий цикл плавильщика (A27) по заказам печи {@code SMELTER} с доски заказов. Плавит сама печь игры, плавильщик только
 * переносит: выбрать заказ с наибольшим приоритетом, для которого на складе есть сырьё и топливо партии и на территории
 * есть свободная печь → зарезервировать входы {@code task:smelt:<id заказа>} → забрать со склада ({@link WarehouseWithdrawal})
 * → положить сырьё и топливо в печь → дождаться ванильной плавки → забрать результат и несгоревшее топливо → сдать на склад
 * ({@link WarehouseDelivery}).
 *
 * <p>Печь — обычная печь ({@code minecraft:furnace}) на территории поселения в загруженном чанке, все три клетки которой
 * пусты; печь с чужими предметами не берётся. В печь кладётся один вид сырья и один вид топлива: до восьми партий
 * ({@link SmeltingRecipeBook#BATCH} предметов на партию), сколько влезает в клетку. Груз в руках и содержимое занятой
 * печи — запас поселения для плана запросов ({@link #inTransit}); сделанное засчитывается заявлению по номеру публикации
 * доски, как у ремесленника (A25). Работает днём; печь плавит и ночью. Серверный поток.
 */
final class SmelterWork implements CitizenJob {
    static final String OWNER_PREFIX = RequestPlanner.SMELT_OWNER_PREFIX;
    private static final int SEARCH_TICKS = 40;
    private static final int RETRY_TICKS = 100;
    private static final int CHECK_TICKS = 20;
    private static final int UNREACHABLE_RETRY = 400;
    /** Захват заказа или печи, который плавильщик не подтверждал столько тиков (выгружен, умер), ничей. */
    static final int CLAIM_TIMEOUT = 200;
    /** Партий в одной закладке: клетка печи вмещает 64 предмета. */
    private static final int MAX_LOADS = 64 / SmeltingRecipeBook.BATCH;
    private static final String NO_PLACEHOLDER = "";

    private enum Stage { IDLE, FETCH, LOAD, SMELTING, UNLOAD, DEPOSIT, WAIT }

    /** Кто и когда подтверждал захват (заказа или печи). */
    private static final class Claim {
        UUID smelter;
        long seen;

        boolean otherAlive(UUID me, long now) { return smelter != null && !smelter.equals(me) && now - seen <= CLAIM_TIMEOUT; }
    }

    /** Заказ: захват и сделанное по номерам публикации доски (как у ремесленника, A25). */
    private static final class OrderState {
        final Claim claim = new Claim();
        final TreeMap<Long, Long> produced = new TreeMap<>();

        long producedSince(long declared) {
            long total = 0;
            for (long count : produced.tailMap(declared, true).values()) total += count;
            return total;
        }
    }

    private record Transit(long seen, Map<String, Long> items) {}

    /** Заказы по журналам резервов поселений; только память, ключ слабый. */
    private static final Map<ReservationLedger, Map<String, OrderState>> ORDERS = new WeakHashMap<>();
    /** Занятые печи: «измерение|позиция» → захват. */
    private static final Map<String, Claim> FURNACES = new HashMap<>();
    /** Груз плавильщиков и содержимое их печей по журналам поселений: для плана запросов. */
    private static final Map<ReservationLedger, Map<UUID, Transit>> TRANSIT = new WeakHashMap<>();

    /** Резервы заказа печи в журнале поселения. */
    private record OrderTask(ReservationLedger ledger, String owner) implements WarehouseWithdrawal.Task {
        @Override public String placeholder(String itemId) { return NO_PLACEHOLDER; }
    }

    /** Закладка: заказ, рецепт, сырьё и топливо (по одному виду), число партий, печь и сколько результата ждать. */
    private static final class Load {
        final WorkOrder order;
        final SmeltingRecipeBook.Entry entry;
        final OrderTask task;
        final long declared;
        final String raw;
        final String fuel;
        final int loads;
        final BlockPos furnace;
        int priority;
        boolean loaded;
        /** Сколько результата уже засчитано заказу (результат засчитывается, как только появляется в печи). */
        long recorded;

        Load(WorkOrder order, SmeltingRecipeBook.Entry entry, OrderTask task, long declared, String raw, String fuel, int loads, BlockPos furnace) {
            this.order = order;
            this.entry = entry;
            this.task = task;
            this.declared = declared;
            this.raw = raw;
            this.fuel = fuel;
            this.loads = loads;
            this.furnace = furnace;
            this.priority = order.priority();
        }

        long rawCount() { return (long) loads * SmeltingRecipeBook.BATCH; }

        long fuelCount() { return (long) loads * entry.fuel().count(); }

        long expected() { return rawCount() * entry.resultPerItem(); }

        SortedMap<String, Long> wants() {
            var result = new TreeMap<String, Long>();
            result.merge(raw, rawCount(), Long::sum);
            result.merge(fuel, fuelCount(), Long::sum);
            return result;
        }
    }

    private final ConstructionSites sites;
    private final WorkOrderSource orders;
    private SmeltingRecipeBook book;
    private Stage stage = Stage.IDLE;
    private Stage resume = Stage.IDLE;
    private String reason = "";
    private long retryAt;
    private long checkAt;
    private UUID me;
    private Load load;
    private ReservationLedger transitLedger;
    private final Set<Item> handled = new HashSet<>();
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private final WarehouseWithdrawal withdrawal = new WarehouseWithdrawal();
    private final WarehouseDelivery delivery = new WarehouseDelivery(stack -> handled.contains(stack.getItem()), stack -> 0);
    private final WalkProgress walk = new WalkProgress();

    SmelterWork(ConstructionSites sites, WorkOrderSource orders) {
        this.sites = sites;
        this.orders = orders;
    }

    @Override
    public void tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        long now = level.getGameTime();
        me = villager.getUUID();
        var economy = sites.economy();
        if (economy == null) {
            reason = "экономика сессии не подключена";
            return;
        }
        var ledger = economy.ledger(village.id());
        try {
            work(level, villager, village, warehouses, ledger, now);
        } finally {
            track(level, ledger, villager, now);
        }
    }

    private void work(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, ReservationLedger ledger, long now) {
        // Захваты подтверждаются и ночью: печь плавит без плавильщика, а он жив и загружен.
        if (load != null) renew(level, now);
        if (CitizenJob.offDuty(level, villager)) return;
        blacklist.values().removeIf(until -> until < now);
        if (book == null) book = new SmeltingRecipeBook(level.getServer());
        switch (stage) {
            case IDLE -> idle(level, villager, village, warehouses, ledger, now);
            case WAIT -> { if (now >= retryAt) { stage = resume; reason = ""; } }
            case FETCH -> fetch(level, villager, village, warehouses, now);
            case LOAD -> loadFurnace(level, villager, now);
            case SMELTING -> smelting(level, now);
            case UNLOAD -> unload(level, villager, village, warehouses, now);
            case DEPOSIT -> deposit(level, villager, village, warehouses, now);
        }
    }

    // --- выбор заказа и печи ---

    private void idle(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, ReservationLedger ledger, long now) {
        if (now < retryAt) return;
        if (delivery.needed(villager, 1)) {
            if (!startDeposit(level, villager, village, warehouses)) waitFor(now, "склад полон или недоступен", Stage.IDLE);
            return;
        }
        handled.clear();
        if (!warehouses.writable()) {
            waitFor(now, "журнал складов в защитном режиме", Stage.IDLE);
            return;
        }
        releaseUnclaimed(ledger, now);
        var list = orders.orders(village.id(), Profession.SMELTER);
        if (list.isEmpty()) {
            reason = "";
            retryAt = now + SEARCH_TICKS;
            return;
        }
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        String shortage = null;
        BlockPos furnace = null;
        boolean furnaceSearched = false;
        for (var order : list) {
            var owner = OWNER_PREFIX + order.id();
            var state = state(ledger, owner);
            if (state.claim.otherAlive(me, now)) continue;
            long declared = orders.declaredAt(village.id(), order.id());
            state.produced.headMap(declared).clear();
            long remaining = order.count() - state.producedSince(declared);
            if (remaining <= 0) continue;
            var entry = book.find(order.recipe()).orElse(null);
            if (entry == null) {
                shortage = first(shortage, "заказ " + order.id() + ": нет рецепта печи " + order.recipe());
                continue;
            }
            var free = free(stock, ledger, owner);
            String raw = best(entry.inputs(), free, SmeltingRecipeBook.BATCH);
            String fuel = best(entry.fuel().items(), free, entry.fuel().count());
            if (raw == null || fuel == null) {
                shortage = first(shortage, "не хватает " + (raw == null ? "сырья" : "топлива") + " для заказа " + order.id());
                continue;
            }
            long perLoad = (long) SmeltingRecipeBook.BATCH * entry.resultPerItem();
            long needed = Math.ceilDiv(remaining, perLoad);
            long rawLoads = free.get(raw) / SmeltingRecipeBook.BATCH;
            long fuelLoads = free.get(fuel) / entry.fuel().count();
            if (raw.equals(fuel)) rawLoads = fuelLoads = free.get(raw) / (SmeltingRecipeBook.BATCH + entry.fuel().count());
            // Результат всей закладки должен уместиться в клетку результата печи (64).
            long maxLoads = Math.max(1, MAX_LOADS / entry.resultPerItem());
            int loads = (int) Math.min(Math.min(needed, maxLoads), Math.min(rawLoads, Math.min(fuelLoads, 64 / entry.fuel().count())));
            if (loads < 1) {
                shortage = first(shortage, "не хватает на партию для заказа " + order.id());
                continue;
            }
            if (!furnaceSearched) {
                furnace = freeFurnace(level, village, villager.blockPosition(), now);
                furnaceSearched = true;
            }
            if (furnace == null) {
                shortage = first(shortage, "нет свободной печи на территории");
                break;
            }
            start(level, villager, village, warehouses, new Load(order, entry, new OrderTask(ledger, owner), declared, raw, fuel, loads, furnace), now);
            return;
        }
        if (shortage == null) retryAt = now + SEARCH_TICKS;
        else waitFor(now, shortage, Stage.IDLE);
    }

    private void start(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, Load next, long now) {
        load = next;
        var state = state(next.task.ledger(), next.task.owner());
        state.claim.smelter = me;
        state.claim.seen = now;
        var furnaceClaim = FURNACES.computeIfAbsent(key(level, next.furnace), ignored -> new Claim());
        furnaceClaim.smelter = me;
        furnaceClaim.seen = now;
        handled.add(item(next.raw));
        handled.add(item(next.fuel));
        handled.add(item(next.entry.recipe().output()));
        startFetch(level, villager, village, warehouses, now);
    }

    /** Резерв доводится до того, что ещё не взято; всё взято — к печи. */
    private void startFetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var carried = carried(villager);
        var wants = new TreeMap<String, Long>();
        load.wants().forEach((item, count) -> {
            long missing = count - carried.getOrDefault(item, 0L);
            if (missing > 0) wants.put(item, missing);
        });
        var ledger = load.task.ledger();
        if (wants.isEmpty()) {
            TaskReservations.sync(ledger, load.task.owner(), load.priority, Map.of(), Map.of(), item -> NO_PLACEHOLDER);
            stage = Stage.LOAD;
            walk.start(level);
            return;
        }
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        TaskReservations.sync(ledger, load.task.owner(), load.priority, wants, stock, item -> NO_PLACEHOLDER);
        if (withdrawal.start(level, villager, village, warehouses, load.task, new LinkedHashMap<>(wants), blacklist.keySet())) {
            stage = Stage.FETCH;
            return;
        }
        // Склад больше не отдаёт: если сырья и топлива хватает хотя бы на одну партию, закладывается взятое, иначе — отмена.
        TaskReservations.sync(ledger, load.task.owner(), load.priority, Map.of(), Map.of(), item -> NO_PLACEHOLDER);
        var stalled = load;
        end(level, false);
        waitFor(now, "склад со входами для заказа " + stalled.order.id() + " недоступен", Stage.IDLE);
    }

    private void fetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (load == null) { withdrawal.clear(); stage = Stage.IDLE; return; }
        var chest = withdrawal.target();
        var wants = new LinkedHashMap<String, Long>();
        var carried = carried(villager);
        load.wants().forEach((item, count) -> {
            long missing = count - carried.getOrDefault(item, 0L);
            if (missing > 0) wants.put(item, missing);
        });
        switch (withdrawal.tick(level, villager, village, warehouses, load.task, wants)) {
            case WALKING -> {}
            case TOOK -> startFetch(level, villager, village, warehouses, now);
            case NOTHING -> {
                if (chest != null) blacklist.put(chest, now + RETRY_TICKS);
                startFetch(level, villager, village, warehouses, now);
            }
            case FAILED -> {
                withdrawal.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                startFetch(level, villager, village, warehouses, now);
            }
        }
    }

    // --- печь ---

    private void loadFurnace(ServerLevel level, Villager villager, long now) {
        var furnace = furnace(level, load.furnace);
        if (furnace == null || !empty(furnace)) {
            // Печь сломали или заняли, пока плавильщик шёл: взятое вернётся на склад, заказ возьмётся заново.
            var gone = load;
            end(level, false);
            waitFor(now, "печь " + gone.furnace.toShortString() + " занята или сломана", Stage.IDLE);
            return;
        }
        if (!CitizenJob.close(villager, load.furnace, 2.5)) {
            CitizenJob.walk(villager, load.furnace, 1);
            if (walk.failed(level, villager, load.furnace)) {
                var unreachable = load;
                end(level, false);
                waitFor(now, "печь " + unreachable.furnace.toShortString() + " недостижима", Stage.IDLE);
            }
            return;
        }
        var inventory = villager.getInventory();
        var raw = take(inventory, load.raw, load.rawCount());
        var fuel = take(inventory, load.fuel, load.fuelCount());
        if (raw.getCount() < load.rawCount() || fuel.getCount() < load.fuelCount()) {
            // Взятое кончилось (забрали из инвентаря): возвращаем в инвентарь, партия заканчивается.
            putBack(villager, raw);
            putBack(villager, fuel);
            end(level, true);
            return;
        }
        furnace.setItem(0, raw);
        furnace.setItem(1, fuel);
        furnace.setChanged();
        villager.swing(InteractionHand.MAIN_HAND);
        load.loaded = true;
        stage = Stage.SMELTING;
        checkAt = now + CHECK_TICKS;
        CitizenJob.super.release(villager);
    }

    private void smelting(ServerLevel level, long now) {
        if (now < checkAt) return;
        checkAt = now + CHECK_TICKS;
        var furnace = furnace(level, load.furnace);
        if (furnace == null) {
            // Печь сломали: содержимое выпало в мир, ждать нечего.
            end(level, true);
            waitFor(now, "печь сломана посреди плавки", Stage.IDLE);
            return;
        }
        record(furnace);
        boolean rawDone = furnace.getItem(0).isEmpty();
        // Печь потухла без топлива, а сырьё осталось: ждать нечего, остаток вернётся на склад.
        boolean lit = level.getBlockState(load.furnace).getValueOrElse(BlockStateProperties.LIT, false);
        boolean stalled = !lit && furnace.getItem(1).isEmpty();
        if (rawDone || load.recorded >= load.expected() || stalled) {
            stage = Stage.UNLOAD;
            walk.start(level);
        }
    }

    /**
     * Засчитывает заказу результат, появившийся в печи с прошлой проверки, по текущему номеру публикации доски: с этого
     * момента он виден плану как груз ({@link #inTransit}), поэтому и засчитывается сразу.
     */
    private void record(FurnaceBlockEntity furnace) {
        var output = furnace.getItem(2);
        long count = output.is(item(load.entry.recipe().output())) ? output.getCount() : 0;
        if (count <= load.recorded) return;
        state(load.task.ledger(), load.task.owner()).produced.merge(orders.revision(), count - load.recorded, Long::sum);
        load.recorded = count;
    }

    private void unload(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var furnace = furnace(level, load.furnace);
        if (furnace == null) { end(level, true); return; }
        if (!CitizenJob.close(villager, load.furnace, 2.5)) {
            CitizenJob.walk(villager, load.furnace, 1);
            if (walk.failed(level, villager, load.furnace)) waitFor(now, "печь " + load.furnace.toShortString() + " недостижима", Stage.UNLOAD);
            return;
        }
        record(furnace);
        // Результат и несгоревшее топливо — плавильщику; несплавленное сырьё (печь потухла) — тоже: всё уйдёт на склад.
        for (int slot = 0; slot < 3; slot++) {
            var stack = furnace.getItem(slot);
            if (stack.isEmpty() || !handled.contains(stack.getItem())) continue;
            var rest = villager.getInventory().addItem(stack.copy());
            int moved = stack.getCount() - rest.getCount();
            if (slot == 2) load.recorded = Math.max(0, load.recorded - moved);
            stack.shrink(moved);
        }
        furnace.setChanged();
        villager.swing(InteractionHand.MAIN_HAND);
        if (!empty(furnace)) {
            // Инвентарь не вместил всё: сначала отнести на склад, потом вернуться к печи.
            if (!startDeposit(level, villager, village, warehouses)) waitFor(now, "склад полон или недоступен", Stage.UNLOAD);
            return;
        }
        end(level, true);
    }

    /** Свободная обычная печь на территории: в загруженном чанке, все клетки пусты, не занята другим плавильщиком. */
    private BlockPos freeFurnace(ServerLevel level, Village village, BlockPos from, long now) {
        var center = village.center();
        int radius = village.radius();
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        for (int chunkZ = (center.z() - radius) >> 4; chunkZ <= (center.z() + radius) >> 4; chunkZ++) {
            for (int chunkX = (center.x() - radius) >> 4; chunkX <= (center.x() + radius) >> 4; chunkX++) {
                var chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
                if (chunk == null) continue;
                for (var entity : chunk.getBlockEntities().values()) {
                    if (!(entity instanceof FurnaceBlockEntity furnace)) continue;
                    var pos = entity.getBlockPos();
                    if (!CitizenController.inside(village, pos.getX(), pos.getZ()) || !empty(furnace) || blacklist.containsKey(pos)) continue;
                    var claim = FURNACES.get(key(level, pos));
                    if (claim != null && claim.otherAlive(me, now)) continue;
                    double distance = pos.distSqr(from);
                    if (distance < bestDistance) {
                        bestDistance = distance;
                        best = pos.immutable();
                    }
                }
            }
        }
        return best;
    }

    /** Число обычных печей в загруженных чанках, включая занятые. */
    static int furnaceCount(ServerLevel level, Village village) {
        int count = 0;
        var center = village.center();
        int radius = village.radius();
        for (int chunkZ = (center.z() - radius) >> 4; chunkZ <= (center.z() + radius) >> 4; chunkZ++) {
            for (int chunkX = (center.x() - radius) >> 4; chunkX <= (center.x() + radius) >> 4; chunkX++) {
                var chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
                if (chunk == null) continue;
                for (var entity : chunk.getBlockEntities().values()) {
                    var pos = entity.getBlockPos();
                    if (entity instanceof FurnaceBlockEntity && CitizenController.inside(village, pos.getX(), pos.getZ())) count++;
                }
            }
        }
        return count;
    }

    private static FurnaceBlockEntity furnace(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return null;
        return level.getBlockEntity(pos) instanceof FurnaceBlockEntity furnace ? furnace : null;
    }

    private static boolean empty(FurnaceBlockEntity furnace) {
        for (int slot = 0; slot < 3; slot++) if (!furnace.getItem(slot).isEmpty()) return false;
        return true;
    }

    // --- конец закладки и доставка ---

    /** Резерв и захваты снимаются; взятое и полученное ремесленник относит на склад ({@code IDLE} начинает с доставки). */
    private void end(ServerLevel level, boolean finished) {
        if (load == null) return;
        load.task.ledger().releaseOwner(load.task.owner());
        var state = state(load.task.ledger(), load.task.owner());
        if (me != null && me.equals(state.claim.smelter)) state.claim.smelter = null;
        var claim = FURNACES.get(key(level, load.furnace));
        if (claim != null && me != null && me.equals(claim.smelter)) FURNACES.remove(key(level, load.furnace));
        load = null;
        withdrawal.clear();
        stage = Stage.IDLE;
    }

    private void deposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = delivery.target();
        if (chest == null && !startDeposit(level, villager, village, warehouses)) {
            waitFor(now, "склад полон или недоступен", load != null ? Stage.UNLOAD : Stage.IDLE);
            return;
        }
        switch (delivery.tick(level, villager, village, warehouses)) {
            case WALKING -> {}
            case DELIVERED -> {
                delivery.clear();
                stage = load != null ? Stage.UNLOAD : Stage.IDLE;
                walk.start(level);
            }
            case FAILED -> {
                delivery.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                waitFor(now, "склад полон или недоступен", load != null ? Stage.UNLOAD : Stage.IDLE);
            }
        }
    }

    private boolean startDeposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (!delivery.needed(villager, 1) || !delivery.start(level, villager, village, warehouses, blacklist.keySet())) return false;
        CitizenJob.super.release(villager);
        stage = Stage.DEPOSIT;
        return true;
    }

    private void waitFor(long now, String why, Stage after) {
        reason = why;
        retryAt = now + RETRY_TICKS;
        resume = after;
        stage = Stage.WAIT;
    }

    // --- захваты, резервы, груз ---

    private void renew(ServerLevel level, long now) {
        var state = state(load.task.ledger(), load.task.owner());
        state.claim.smelter = me;
        state.claim.seen = now;
        var claim = FURNACES.computeIfAbsent(key(level, load.furnace), ignored -> new Claim());
        claim.smelter = me;
        claim.seen = now;
    }

    /** Резерв {@code task:smelt:*} без живого захвата никому не нужен: плавильщик выгружен, умер или сервер перезапущен. */
    private void releaseUnclaimed(ReservationLedger ledger, long now) {
        var owners = new TreeSet<String>();
        for (var entry : ledger.reservations()) if (entry.owner().startsWith(OWNER_PREFIX)) owners.add(entry.owner());
        for (var owner : owners) {
            var state = orders(ledger).get(owner);
            if (state == null || !state.claim.otherAlive(me, now)) ledger.releaseOwner(owner);
        }
    }

    /**
     * Груз плавильщиков поселения и содержимое их печей — для плана запросов он будто уже на складе. Учитываются
     * плавильщики, которых видели не дольше {@link #CLAIM_TIMEOUT} тиков назад.
     */
    static SortedMap<String, Long> inTransit(ReservationLedger ledger, long now) {
        var result = new TreeMap<String, Long>();
        var smelters = TRANSIT.get(ledger);
        if (smelters == null) return result;
        smelters.values().removeIf(transit -> now - transit.seen() > CLAIM_TIMEOUT);
        for (var transit : smelters.values()) transit.items().forEach((item, count) -> result.merge(item, count, Long::sum));
        return result;
    }

    private void track(ServerLevel level, ReservationLedger ledger, Villager villager, long now) {
        if (transitLedger != null && transitLedger != ledger) forget(villager);
        var items = new TreeMap<String, Long>();
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.isEmpty() && handled.contains(stack.getItem())) items.merge(itemId(stack.getItem()), (long) stack.getCount(), Long::sum);
        }
        if (load != null && load.loaded) {
            var furnace = furnace(level, load.furnace);
            if (furnace != null) {
                for (int slot = 0; slot < 3; slot++) {
                    var stack = furnace.getItem(slot);
                    if (!stack.isEmpty() && handled.contains(stack.getItem())) items.merge(itemId(stack.getItem()), (long) stack.getCount(), Long::sum);
                }
            }
        }
        var smelters = TRANSIT.computeIfAbsent(ledger, ignored -> new HashMap<>());
        if (items.isEmpty()) smelters.remove(villager.getUUID());
        else smelters.put(villager.getUUID(), new Transit(now, Map.copyOf(items)));
        transitLedger = ledger;
    }

    private void forget(Villager villager) {
        if (transitLedger == null) return;
        var smelters = TRANSIT.get(transitLedger);
        if (smelters != null) smelters.remove(villager.getUUID());
        transitLedger = null;
    }

    /** Житель больше не плавильщик (смерть, смена роли): резерв и захваты снимаются; заложенное остаётся в печи. */
    @Override
    public void release(Villager villager) {
        me = villager.getUUID();
        forget(villager);
        CitizenJob.super.release(villager);
        withdrawal.clear();
        delivery.clear();
        if (load != null) {
            load.task.ledger().releaseOwner(load.task.owner());
            var state = orders(load.task.ledger()).get(load.task.owner());
            if (state != null && me.equals(state.claim.smelter)) state.claim.smelter = null;
            FURNACES.entrySet().removeIf(entry -> me.equals(entry.getValue().smelter));
        }
        load = null;
        stage = Stage.IDLE;
    }

    // --- вспомогательное ---

    private static Map<String, OrderState> orders(ReservationLedger ledger) {
        return ORDERS.computeIfAbsent(ledger, ignored -> new HashMap<>());
    }

    private static OrderState state(ReservationLedger ledger, String owner) {
        return orders(ledger).computeIfAbsent(owner, ignored -> new OrderState());
    }

    private static Map<String, Long> free(Map<String, Long> stock, ReservationLedger ledger, String owner) {
        var result = new HashMap<String, Long>();
        stock.forEach((item, count) -> result.put(item, Math.max(0, count - TaskReservations.reservedByOthers(ledger, owner, NO_PLACEHOLDER, item))));
        return result;
    }

    /** Предмет из списка с наибольшим свободным остатком не меньше {@code minimum}; при равенстве — первый по ID. */
    private static String best(Iterable<String> items, Map<String, Long> free, long minimum) {
        String best = null;
        long bestCount = minimum - 1;
        for (var item : items) {
            long count = free.getOrDefault(item, 0L);
            if (count > bestCount) {
                best = item;
                bestCount = count;
            }
        }
        return best;
    }

    private Map<String, Long> carried(Villager villager) {
        var result = new HashMap<String, Long>();
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.isEmpty()) result.merge(itemId(stack.getItem()), (long) stack.getCount(), Long::sum);
        }
        return result;
    }

    /** Забирает из инвентаря до {@code count} предметов одним стеком (не больше 64). */
    private static ItemStack take(net.minecraft.world.SimpleContainer inventory, String itemId, long count) {
        var target = item(itemId);
        int wanted = (int) Math.min(count, target.getDefaultMaxStackSize());
        var result = new ItemStack(target, 0);
        for (int slot = 0; slot < inventory.getContainerSize() && result.getCount() < wanted; slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.is(target) || !stack.getComponentsPatch().isEmpty()) continue;
            int moved = Math.min(stack.getCount(), wanted - result.getCount());
            stack.shrink(moved);
            result = new ItemStack(target, result.getCount() + moved);
        }
        inventory.setChanged();
        return result;
    }

    private static void putBack(Villager villager, ItemStack stack) {
        if (stack.isEmpty()) return;
        var rest = villager.getInventory().addItem(stack);
        if (!rest.isEmpty()) net.minecraft.world.level.block.Block.popResource(villager.level(), villager.blockPosition(), rest);
    }

    private static String key(ServerLevel level, BlockPos pos) { return level.dimension().identifier() + "|" + pos.asLong(); }

    private static String first(String current, String candidate) { return current != null ? current : candidate; }

    private static Item item(String itemId) { return BuiltInRegistries.ITEM.getValue(Identifier.parse(itemId)); }

    private static String itemId(Item item) { return BuiltInRegistries.ITEM.getKey(item).toString(); }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return stage != Stage.IDLE && stage != Stage.WAIT || load != null; }

    @Override
    public String stage() {
        var text = new StringBuilder(stage.name());
        if (load != null) text.append(' ').append(load.order.id()).append(' ').append(load.raw).append(" ×").append(load.rawCount());
        if (!reason.isEmpty()) text.append(": ").append(reason);
        return text.toString();
    }
}
