package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.economy.Recipe;
import net.aulcolonies.economy.ReservationJournal;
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
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.level.block.Block;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * Рабочий цикл ремесленника по заказам изготовления профессии {@code CRAFTER} с доски заказов: выбрать заказ с
 * наибольшим приоритетом, который можно выполнить из свободного остатка склада → зарезервировать входы владельцем
 * {@code task:craft:<id заказа>} → забрать их со склада своего поселения ({@link WarehouseWithdrawal}) → изготовить
 * по настоящему рецепту игры (вход той же формы, {@code matches}, {@code assemble}, остатки рецепта
 * {@code getRemainingItems}) → сдать результат и остатки на склад ({@link WarehouseDelivery}). Предметы не создаются и
 * не теряются: входы превращаются в результат только вызовом рецепта игры. Нехватка входов, полный или недоступный
 * склад — пауза с причиной в {@link #stage()}. Работает днём, как другие профессии.
 */
final class CraftingWork implements CitizenJob {
    static final int CRAFT_TICKS = 10;
    /** Изготовлений в одной партии не больше, чем вмещают 8 клеток инвентаря по 64; ограничивает и огромные заказы. */
    private static final long MAX_BATCH = 8 * 64;
    static final int RETRY_TICKS = 100;
    private static final int SEARCH_TICKS = 20;
    private static final int UNREACHABLE_RETRY = 400;
    /** Захват заказа, который ремесленник не подтверждал столько тиков (выгружен, умер, сервер перезапущен), ничей. */
    static final int CLAIM_TIMEOUT = 200;
    /**
     * Резерв {@code task:craft:<id>}, заказа которого нет на доске столько тиков (два интервала пересчёта плана), сиротский:
     * его снимает держатель захвата, если у него нет входов этой партии в руках, или план, если живого захвата нет.
     */
    static final int ORPHAN_TICKS = 2 * VillageRequests.INTERVAL_TICKS;
    static final String OWNER_PREFIX = "task:craft:";
    /** У заказа изготовления нет резерва-заглушки потребности: владельца с пустым именем в журнале не бывает. */
    private static final String NO_PLACEHOLDER = "";
    private static final long NOT_MISSING = Long.MIN_VALUE;

    private enum Stage { IDLE, FETCH, CRAFT, DEPOSIT, WAIT }

    /**
     * Заказ в памяти сессии: сколько по нему изготовлено (всеми ремесленниками поселения) и кто его сейчас выполняет
     * (захват). Изготовленное помечается номером публикации доски ({@link WorkOrderSource#revision()}), а заявлению
     * засчитывается только сделанное после публикации, с которой оно действует ({@link WorkOrderSource#declaredAt}). Так
     * заказ, который план пересчитал с учётом груза ремесленника посреди партии, после сдачи не запускает повторного
     * изготовления, а повторная публикация того же заявления или смена приоритета работу не повторяют.
     */
    private static final class OrderState {
        /** Номер публикации доски на момент изготовления → сколько предметов заказа сделано. */
        final TreeMap<Long, Long> produced = new TreeMap<>();
        UUID crafter;
        long seen;

        /** Сделано после публикации {@code declared} включительно. */
        long producedSince(long declared) {
            long total = 0;
            for (long count : produced.tailMap(declared, true).values()) total += count;
            return total;
        }

        /** Заказ выполняет другой ремесленник, который подтверждал захват не дольше {@link #CLAIM_TIMEOUT} тиков назад. */
        boolean claimedByOther(UUID me, long now) {
            return crafter != null && !crafter.equals(me) && now - seen <= CLAIM_TIMEOUT;
        }
    }

    /**
     * Заказы по журналам резервов поселений: владелец резерва {@code task:craft:<id>} → счёт изготовленного и захват.
     * Только память: журнал принадлежит сессии сервера, ключ слабый, и состояние уходит вместе с сессией. Резерв
     * {@code task:craft:*} без живого захвата (после рестарта или выгрузки ремесленника) снимает ремесленник поселения при
     * выборе заказа, а если заказа нет на доске дольше {@link #ORPHAN_TICKS} — и план запросов ({@link #releaseOrphans}).
     * Серверный поток.
     */
    private static final Map<ReservationLedger, Map<String, OrderState>> STATES = new WeakHashMap<>();
    /**
     * Проверка плана ({@link #releaseOrphans}): владелец резерва {@code task:craft:*} → тик, с которого план не видит его
     * заказа на доске. Только память, ключ слабый, как у {@link #STATES}.
     */
    private static final Map<ReservationLedger, Map<String, Long>> MISSING = new WeakHashMap<>();
    /**
     * Груз ремесленников по их заказам (входы, результат, остатки рецептов) по журналам резервов поселений: житель → когда
     * видели и что несёт. План запросов считает этот груз запасом поселения ({@link #inTransit}); иначе на время партии
     * заказ пропадал с доски, а её входы снова заказывались добыче. Только память, ключ слабый, как у {@link #STATES}.
     */
    private static final Map<ReservationLedger, Map<UUID, Transit>> TRANSIT = new WeakHashMap<>();

    private record Transit(long seen, Map<String, Long> items) {}

    /** Резервы одного заказа в журнале поселения. */
    private record OrderTask(ReservationLedger ledger, String owner) implements WarehouseWithdrawal.Task {
        @Override public String placeholder(String itemId) { return NO_PLACEHOLDER; }
    }

    /**
     * Партия одного заказа: сколько изготовлений, какие предметы взять со склада и сколько уже сделано. {@code order} —
     * заявление, под которое собрана партия, {@code declared} — номер публикации, с которой оно действует;
     * {@code priority} — текущий приоритет заказа на доске (резерв входов).
     */
    private static final class Batch {
        final WorkOrder order;
        final VanillaRecipeBook.Entry entry;
        final OrderTask task;
        final SortedMap<String, Long> inputs;
        final long declared;
        long crafts;
        long crafted;
        int priority;

        Batch(WorkOrder order, VanillaRecipeBook.Entry entry, OrderTask task, long crafts, SortedMap<String, Long> inputs,
              long declared) {
            this.order = order;
            this.entry = entry;
            this.task = task;
            this.crafts = crafts;
            this.inputs = inputs;
            this.declared = declared;
            this.priority = order.priority();
        }
    }

    private final ConstructionSites sites;
    private final WorkOrderSource orders;
    private VanillaRecipeBook book;
    private Stage stage = Stage.IDLE;
    private Stage resume = Stage.IDLE;
    private Stage afterDeposit = Stage.IDLE;
    private String reason = "";
    private long retryAt;
    private int timer;
    private Batch batch;
    private SortedMap<String, Long> wants = new TreeMap<>();
    private UUID me;
    /** Журнал поселения, в учёте груза которого числится ремесленник ({@link #TRANSIT}); {@code null} — не числится. */
    private ReservationLedger transitLedger;
    private String claimed;
    private ReservationLedger claimLedger;
    /** С какого тика заказа текущей партии нет на доске, пока входов в руках нет; {@link #NOT_MISSING} — заказ на месте. */
    private long missingSince = NOT_MISSING;
    /** Предметы заказов этого ремесленника: уходят на склад, даже если ванильный житель считает их своей едой. */
    private final Set<Item> handled = new HashSet<>();
    /** Сколько каких предметов оставить себе при доставке посреди партии (входы); пусто — отдать всё. */
    private Map<String, Integer> keep = Map.of();
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private final WarehouseWithdrawal withdrawal = new WarehouseWithdrawal();
    private final WarehouseDelivery delivery = new WarehouseDelivery(this::isCargo,
            stack -> keep.getOrDefault(VanillaRecipeBook.itemId(stack.getItem()), 0));

    CraftingWork(ConstructionSites sites, WorkOrderSource orders) {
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
            // Груз — после всех действий тика: изготовленное в этом тике план, пересчитанный позже в том же тике, уже видит.
            // Житель несёт груз и ночью, поэтому учёт идёт и тогда, когда работа стоит.
            track(ledger, villager, now);
        }
    }

    private void work(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, ReservationLedger ledger,
                      long now) {
        // Захват подтверждается и ночью: ремесленник жив и загружен, просто не работает.
        if (claimed != null && !renew(ledger, now)) lose(villager);
        // Резерв входов есть только во время забора; ночью ремесленник стоит, но сиротский резерв всё равно снимается.
        if (batch != null && stage == Stage.FETCH) watchOrder(villager, village, now);
        if (CitizenJob.offDuty(level, villager)) return;
        blacklist.values().removeIf(until -> until < now);
        if (book == null) book = new VanillaRecipeBook(level.getServer());
        switch (stage) {
            case IDLE -> idle(level, villager, village, warehouses, ledger, now);
            case WAIT -> {
                if (now >= retryAt) {
                    stage = resume;
                    reason = "";
                }
            }
            case FETCH -> fetch(level, villager, village, warehouses, now);
            case CRAFT -> craft(level, villager, village, warehouses, now);
            case DEPOSIT -> deposit(level, villager, village, warehouses, now);
        }
    }

    // --- выбор заказа ---

    private void idle(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, ReservationLedger ledger,
                      long now) {
        if (now < retryAt) return;
        // Сначала всё, что несёт житель: результат прошлой партии, груз после рестарта или смены роли.
        if (delivery.needed(villager, 1)) {
            afterDeposit = Stage.IDLE;
            keep = Map.of();
            if (!startDeposit(level, villager, village, warehouses)) waitFor(now, "склад полон или недоступен", Stage.IDLE);
            return;
        }
        handled.clear();
        if (!warehouses.writable()) {
            waitFor(now, "журнал складов в защитном режиме", Stage.IDLE);
            return;
        }
        var next = choose(level, villager, village, warehouses, ledger, now);
        if (next != null) {
            start(level, villager, village, warehouses, next, now);
            return;
        }
        if (reason.isEmpty()) retryAt = now + SEARCH_TICKS;
        else waitFor(now, reason, Stage.IDLE);
    }

    /**
     * Заказ с наибольшим приоритетом, который можно начать из свободного остатка: остаток склада минус чужие резервы.
     * Заказ, захваченный живым ремесленником, пропускается. Нет такого заказа — {@code null} и причина в {@link #reason}
     * (пустая, если заказов нет совсем).
     */
    private Batch choose(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, ReservationLedger ledger,
                         long now) {
        var list = orders.orders(village.id(), Profession.CRAFTER);
        var states = states(ledger);
        var onBoard = new HashSet<String>();
        for (var order : list) onBoard.add(OWNER_PREFIX + order.id());
        // Истёкший захват ничей; исчезнувший с доски заказ, который никто не выполняет, забывается вместе со счётом.
        states.entrySet().removeIf(entry -> {
            var state = entry.getValue();
            if (state.crafter != null && !entry.getKey().equals(claimed) && now - state.seen > CLAIM_TIMEOUT) state.crafter = null;
            return state.crafter == null && !onBoard.contains(entry.getKey());
        });
        // Резерв заказа без живого захвата никому не нужен: ремесленник выгружен, умер или сервер перезапущен.
        var owners = new TreeSet<String>();
        for (var entry : ledger.reservations()) if (entry.owner().startsWith(OWNER_PREFIX)) owners.add(entry.owner());
        for (var owner : owners) {
            if (owner.equals(claimed)) continue;
            var state = states.get(owner);
            if (state == null || state.crafter == null || state.crafter.equals(me)) {
                ledger.releaseOwner(owner);
                if (state != null) state.crafter = null;
            }
        }
        reason = "";
        if (list.isEmpty()) {
            releaseClaim(true);
            return null;
        }
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        int freeSlots = freeSlots(villager.getInventory());
        String shortage = null;
        for (var order : list) {
            var owner = OWNER_PREFIX + order.id();
            var state = state(ledger, order);
            if (state.claimedByOther(me, now)) continue;
            long declared = orders.declaredAt(village.id(), order.id());
            // Сделанное до текущего заявления план уже видит на складе или в грузе ремесленника: заявлению оно не засчитывается.
            state.produced.headMap(declared).clear();
            long remaining = order.count() - state.producedSince(declared);
            if (remaining <= 0) continue;
            if (owner.length() > ReservationJournal.MAX_OWNER_LENGTH) {
                // Такой владелец резерва не записался бы в сохранение (схема 4): заказ не берётся.
                shortage = first(shortage, "заказ " + order.id().substring(0, 32) + "…: слишком длинный ID");
                continue;
            }
            if (!order.item().exact()) {
                shortage = first(shortage, "заказ " + order.id() + ": нужен точный предмет, а не " + order.item());
                continue;
            }
            var candidates = recipes(order);
            if (candidates.isEmpty()) {
                shortage = first(shortage, "заказ " + order.id() + ": нет рецепта "
                        + (order.recipe().isEmpty() ? "для " + order.item() : order.recipe() + " для " + order.item()));
                continue;
            }
            var free = free(stock, ledger, owner);
            for (var entry : candidates) {
                long needed = Math.ceilDiv(remaining, (long) entry.recipe().outputCount());
                long crafts = batchSize(entry, needed, free, freeSlots);
                if (crafts > 0) {
                    var inputs = CraftingInputs.allocate(entry.recipe().inputs(), crafts, free).orElseThrow();
                    return new Batch(order, entry, new OrderTask(ledger, owner), crafts, inputs, declared);
                }
                shortage = first(shortage, shortage(order, entry, needed, free));
            }
        }
        reason = shortage == null ? "" : shortage;
        // Свой заказ продолжить нельзя (нехватка, заказ изменился или исчез): захват не держится впустую.
        releaseClaim(true);
        return null;
    }

    private List<VanillaRecipeBook.Entry> recipes(WorkOrder order) {
        var item = order.item().id();
        if (order.recipe().isEmpty()) return book.entries(item);
        return book.find(order.recipe()).filter(entry -> entry.recipe().output().equals(item)).map(List::of).orElse(List.of());
    }

    /** Свободный остаток для заказа: собственный резерв заказа свободен, чужие — нет. */
    private static Map<String, Long> free(Map<String, Long> stock, ReservationLedger ledger, String owner) {
        var result = new HashMap<String, Long>();
        stock.forEach((item, count) ->
                result.put(item, Math.max(0, count - TaskReservations.reservedByOthers(ledger, owner, NO_PLACEHOLDER, item))));
        return result;
    }

    /**
     * Изготовлений в партии: не больше нужного, по свободному остатку и так, чтобы входы, результат и остатки рецепта
     * поместились в инвентарь одновременно (оценка с запасом: входы расходуются по ходу изготовления).
     */
    private static long batchSize(VanillaRecipeBook.Entry entry, long needed, Map<String, Long> free, int freeSlots) {
        var inputs = entry.recipe().inputs();
        long low = 0;
        long high = CraftingInputs.maxCrafts(inputs, Math.min(needed, MAX_BATCH), free);
        while (low < high) {
            long middle = low + (high - low + 1) / 2;
            var taken = CraftingInputs.allocate(inputs, middle, free);
            if (taken.isPresent() && slots(entry, taken.get(), middle) <= freeSlots) low = middle;
            else high = middle - 1;
        }
        return low;
    }

    private static long slots(VanillaRecipeBook.Entry entry, Map<String, Long> inputs, long crafts) {
        long total = 0;
        for (var input : inputs.entrySet()) total += stacks(input.getKey(), input.getValue());
        total += stacks(entry.recipe().output(), (long) entry.recipe().outputCount() * crafts);
        var remainders = new TreeMap<String, Long>();
        for (var stack : entry.remainders()) remainders.merge(VanillaRecipeBook.itemId(stack.getItem()), (long) stack.getCount(), Long::sum);
        for (var remainder : remainders.entrySet()) total += stacks(remainder.getKey(), remainder.getValue() * crafts);
        return total;
    }

    private static long stacks(String itemId, long count) {
        long size = Math.max(1, item(itemId).getDefaultMaxStackSize());
        return (count + size - 1) / size;
    }

    private static String shortage(WorkOrder order, VanillaRecipeBook.Entry entry, long needed, Map<String, Long> free) {
        var inputs = entry.recipe().inputs();
        if (CraftingInputs.maxCrafts(inputs, 1, free) > 0) {
            return "инвентарь не вмещает изготовление по " + entry.recipe().id() + " для заказа " + order.id();
        }
        var parts = new ArrayList<String>();
        for (var input : inputs) {
            long have = 0;
            for (var item : input.items()) have += free.getOrDefault(item, 0L);
            long need = input.count() * Math.min(needed, Long.MAX_VALUE / 64);
            if (have < need) parts.add(label(input) + " ×" + (need - have));
        }
        return "не хватает: " + (parts.isEmpty() ? "входов " + entry.recipe().id() : String.join(", ", parts)) + " для заказа " + order.id();
    }

    private static String label(Recipe.Ingredient input) {
        var items = input.items();
        if (items.size() <= 2) return String.join("|", items);
        return items.get(0) + "|" + items.get(1) + "|…";
    }

    private static String first(String current, String candidate) { return current != null ? current : candidate; }

    private static Map<String, OrderState> states(ReservationLedger ledger) {
        return STATES.computeIfAbsent(ledger, ignored -> new HashMap<>());
    }

    /** Состояние заказа (счёт изготовленного и захват). Счёт не сбрасывается: заявления делит номер публикации. */
    private static OrderState state(ReservationLedger ledger, WorkOrder order) {
        return states(ledger).computeIfAbsent(OWNER_PREFIX + order.id(), ignored -> new OrderState());
    }

    /** Сколько всеми ремесленниками изготовлено по заказу после публикации {@code declared}, с которой действует заявление. */
    private static long produced(ReservationLedger ledger, String owner, long declared) {
        var state = states(ledger).get(owner);
        return state == null ? 0 : state.producedSince(declared);
    }

    // --- сиротские резервы ---

    /**
     * Заказ текущей партии на доске, пока ремесленник забирает входы (только тогда у партии есть резерв). Тот же заказ с
     * новым приоритетом — та же работа: резерв входов получает новый приоритет. Заказа нет на доске
     * {@link #ORPHAN_TICKS} тиков подряд, а входов партии в руках нет — резерв сиротский: партия прекращается, резерв
     * снимается. Если входы уже в руках, партия доводится до конца: план не видит предметов в руках, и заказ на это время
     * часто пропадает с доски; изготовленное и остатки уходят на склад.
     */
    private void watchOrder(Villager villager, Village village, long now) {
        WorkOrder current = null;
        for (var order : orders.orders(village.id(), Profession.CRAFTER)) {
            if (order.id().equals(batch.order.id())) {
                current = order;
                break;
            }
        }
        if (current != null) {
            missingSince = NOT_MISSING;
            if (current.priority() != batch.priority) {
                batch.priority = current.priority();
                batch.task.ledger().reprioritize(batch.task.owner(), current.priority());
            }
            return;
        }
        if (!carriedInputs(villager.getInventory()).isEmpty()) {
            missingSince = NOT_MISSING;
            return;
        }
        if (missingSince == NOT_MISSING) missingSince = now;
        if (now - missingSince < ORPHAN_TICKS) return;
        var gone = batch.order.id();
        CitizenJob.super.release(villager);
        endBatch(false);
        waitFor(now, "заказ " + gone + " снят с доски, входы не взяты: резерв снят", Stage.IDLE);
    }

    /**
     * Проверка плана запросов после публикации заказов: резерв {@code task:craft:<id>}, заказа которого нет на доске
     * {@code board} не меньше {@link #ORPHAN_TICKS} тиков и который не держит живой ремесленник, снимается. Так резерв не
     * переживает свой заказ и в поселении без ремесленника: после рестарта (захваты живут только в памяти), смерти или
     * выгрузки ремесленника, а также резерв старого формата ID с приоритетом из сохранения. Живой захват решает сам
     * ремесленник ({@link #watchOrder}). Возвращает снятых владельцев по алфавиту. Серверный поток.
     */
    static List<String> releaseOrphans(ReservationLedger ledger, Collection<WorkOrder> board, long now) {
        var onBoard = new HashSet<String>();
        for (var order : board) onBoard.add(OWNER_PREFIX + order.id());
        var owners = new TreeSet<String>();
        for (var entry : ledger.reservations()) if (entry.owner().startsWith(OWNER_PREFIX)) owners.add(entry.owner());
        var missing = MISSING.computeIfAbsent(ledger, ignored -> new HashMap<>());
        missing.keySet().retainAll(owners);
        var released = new ArrayList<String>();
        for (var owner : owners) {
            if (onBoard.contains(owner)) {
                missing.remove(owner);
                continue;
            }
            long since = missing.computeIfAbsent(owner, ignored -> now);
            if (now - since < ORPHAN_TICKS || held(ledger, owner, now)) continue;
            ledger.releaseOwner(owner);
            missing.remove(owner);
            released.add(owner);
        }
        return released;
    }

    /** Заказ выполняет живой ремесленник: захват подтверждался не дольше {@link #CLAIM_TIMEOUT} тиков назад. */
    private static boolean held(ReservationLedger ledger, String owner, long now) {
        var state = states(ledger).get(owner);
        return state != null && state.crafter != null && now - state.seen <= CLAIM_TIMEOUT;
    }

    // --- партия ---

    /** Заказ захвачен этим ремесленником до выполнения или паузы: другой ремесленник его не возьмёт. */
    private void start(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, Batch next, long now) {
        if (claimed != null && !claimed.equals(next.task.owner())) releaseClaim(true);
        var state = state(next.task.ledger(), next.order);
        state.crafter = me;
        state.seen = now;
        claimed = next.task.owner();
        claimLedger = next.task.ledger();
        batch = next;
        missingSince = NOT_MISSING;
        handled.add(item(next.entry.recipe().output()));
        next.inputs.keySet().forEach(id -> handled.add(item(id)));
        next.entry.remainders().forEach(stack -> handled.add(stack.getItem()));
        startFetch(level, villager, village, warehouses, now);
    }

    /** Резерв доводится до того, что ещё не взято; взятое уже снято с резерва при заборе. */
    private void startFetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var carried = carriedInputs(villager.getInventory());
        wants = new TreeMap<>();
        batch.inputs.forEach((item, count) -> {
            long missing = count - carried.getOrDefault(item, 0L);
            if (missing > 0) wants.put(item, missing);
        });
        if (wants.isEmpty()) {
            TaskReservations.sync(batch.task.ledger(), batch.task.owner(), batch.priority, Map.of(), Map.of(), item -> NO_PLACEHOLDER);
            beginCrafting();
            return;
        }
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        TaskReservations.sync(batch.task.ledger(), batch.task.owner(), batch.priority, wants, stock, item -> NO_PLACEHOLDER);
        if (withdrawal.start(level, villager, village, warehouses, batch.task, wants, blacklist.keySet())) {
            stage = Stage.FETCH;
            return;
        }
        // Склад больше ничего не отдаёт: делаем столько, на сколько хватает взятого.
        long possible = CraftingInputs.maxCrafts(batch.entry.recipe().inputs(), batch.crafts - batch.crafted, carried);
        TaskReservations.sync(batch.task.ledger(), batch.task.owner(), batch.priority, Map.of(), Map.of(), item -> NO_PLACEHOLDER);
        if (possible > 0) {
            batch.crafts = batch.crafted + possible;
            beginCrafting();
            return;
        }
        var stalled = batch;
        endBatch(false);
        waitFor(now, "склад с входами для заказа " + stalled.order.id() + " недоступен", Stage.IDLE);
    }

    private void beginCrafting() {
        stage = Stage.CRAFT;
        timer = CRAFT_TICKS;
    }

    private void fetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (batch == null) {
            withdrawal.clear();
            stage = Stage.IDLE;
            return;
        }
        var chest = withdrawal.target();
        switch (withdrawal.tick(level, villager, village, warehouses, batch.task, wants)) {
            case WALKING -> {}
            case TOOK -> startFetch(level, villager, village, warehouses, now);
            case NOTHING -> {
                // Предметы забрали раньше или их некуда положить: эта пара не выбирается до следующей проверки.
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

    /**
     * Одно изготовление за {@link #CRAFT_TICKS} тиков. Вход собирается из взятых предметов в форме рецепта; рецепт игры
     * проверяет его ({@code matches}), даёт результат ({@code assemble}) и остатки ({@code getRemainingItems}). Входы
     * списываются только после успешной проверки и только если результат и остатки помещаются в инвентарь.
     */
    private void craft(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (batch == null) {
            stage = Stage.IDLE;
            return;
        }
        if (batch.crafted >= batch.crafts || produced(batch.task.ledger(), batch.task.owner(), batch.declared) >= batch.order.count()) {
            endBatch(true);
            return;
        }
        if (timer > 0) {
            timer--;
            return;
        }
        timer = CRAFT_TICKS;
        var inventory = villager.getInventory();
        var samples = new HashMap<String, ItemStack>();
        var available = new HashMap<String, Integer>();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty()) continue;
            var id = VanillaRecipeBook.itemId(stack.getItem());
            if (!batch.inputs.containsKey(id)) continue;
            samples.putIfAbsent(id, stack);
            available.merge(id, stack.getCount(), Integer::sum);
        }
        var entry = batch.entry;
        var kinds = new TreeSet<>(available.keySet());
        var cells = new ArrayList<List<String>>();
        for (var cell : entry.slots()) {
            if (cell.isEmpty()) cells.add(List.of());
            else cells.add(kinds.stream().filter(id -> cell.get().test(samples.get(id))).toList());
        }
        var arrangement = CraftingInputs.arrange(cells, available);
        if (arrangement.isEmpty()) {
            // Взятые входы кончились раньше плана (например, их забрали из инвентаря): партия заканчивается.
            endBatch(true);
            return;
        }
        var grid = new ArrayList<ItemStack>();
        var used = new TreeMap<String, Integer>();
        for (var id : arrangement.get()) {
            grid.add(id == null ? ItemStack.EMPTY : samples.get(id).copyWithCount(1));
            if (id != null) used.merge(id, 1, Integer::sum);
        }
        var input = CraftingInput.of(entry.width(), entry.height(), grid);
        var recipe = entry.holder().value();
        if (!recipe.matches(input, level)) {
            var failed = batch;
            endBatch(false);
            waitFor(now, "рецепт " + failed.entry.recipe().id() + " не принял вход для заказа " + failed.order.id(), Stage.IDLE);
            return;
        }
        var result = recipe.assemble(input, level.registryAccess());
        var produced = new ArrayList<ItemStack>();
        if (!result.isEmpty()) produced.add(result);
        for (var remainder : recipe.getRemainingItems(input)) if (!remainder.isEmpty()) produced.add(remainder);
        if (!fitsAfterCraft(inventory, used, produced)) {
            // Результату нет места: готовое уходит на склад, входы остаются у ремесленника, затем изготовление продолжается.
            keep = new HashMap<>(available);
            afterDeposit = Stage.CRAFT;
            if (startDeposit(level, villager, village, warehouses)) return;
            // Отдавать нечего, а места нет (инвентарь занят вещами самого жителя): партия заканчивается, взятое уйдёт на склад.
            keep = Map.of();
            afterDeposit = Stage.IDLE;
            endBatch(true);
            return;
        }
        used.forEach((id, count) -> remove(inventory, id, count));
        for (var stack : produced) {
            handled.add(stack.getItem());
            var rest = inventory.addItem(stack.copy());
            // Место проверено заранее; на случай расхождения остаток не пропадает, а ложится рядом.
            if (!rest.isEmpty()) Block.popResource(level, villager.blockPosition(), rest);
        }
        inventory.setChanged();
        batch.crafted++;
        var state = states(batch.task.ledger()).get(batch.task.owner());
        // Сделанное помечается номером публикации доски: заявлению засчитывается только сделанное после его публикации.
        if (state != null && VanillaRecipeBook.itemId(result.getItem()).equals(batch.order.item().id())) {
            state.produced.merge(orders.revision(), (long) result.getCount(), Long::sum);
        }
        villager.swing(InteractionHand.MAIN_HAND);
    }

    /**
     * Конец партии: остаток резерва снимается, взятое и изготовленное ремесленник относит на склад (стадия {@code IDLE}
     * начинает с доставки). Захват заказа остаётся, пока заказ не выполнен и партия закончилась штатно.
     */
    private void endBatch(boolean keepClaim) {
        batch.task.ledger().releaseOwner(batch.task.owner());
        boolean done = produced(batch.task.ledger(), batch.task.owner(), batch.declared) >= batch.order.count();
        if (done || !keepClaim) releaseClaim(true);
        batch = null;
        missingSince = NOT_MISSING;
        wants = new TreeMap<>();
        withdrawal.clear();
        timer = 0;
        stage = Stage.IDLE;
    }

    // --- доставка ---

    private void deposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = delivery.target();
        switch (delivery.tick(level, villager, village, warehouses)) {
            case WALKING -> {}
            case DELIVERED -> {
                keep = Map.of();
                stage = afterDeposit;
                if (stage == Stage.CRAFT) timer = CRAFT_TICKS;
            }
            case FAILED -> {
                delivery.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                waitFor(now, "склад полон или недоступен", afterDeposit);
            }
        }
    }

    private boolean startDeposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (!delivery.needed(villager, 1) || !delivery.start(level, villager, village, warehouses, blacklist.keySet())) return false;
        CitizenJob.super.release(villager);
        stage = Stage.DEPOSIT;
        return true;
    }

    /** Груз ремесленника — всё, кроме еды и семян ванильного жителя, но предметы его заказов уходят на склад всегда. */
    private boolean isCargo(ItemStack stack) {
        return !stack.is(ItemTags.VILLAGER_PICKS_UP) || handled.contains(stack.getItem());
    }

    private void waitFor(long now, String why, Stage after) {
        reason = why;
        retryAt = now + RETRY_TICKS;
        resume = after;
        stage = Stage.WAIT;
    }

    // --- захват заказа ---

    /** Подтверждает свой захват; {@code false} — захват истёк и его уже взял другой ремесленник. */
    private boolean renew(ReservationLedger ledger, long now) {
        if (ledger != claimLedger) return false;
        var state = states(ledger).computeIfAbsent(claimed, ignored -> new OrderState());
        if (state.claimedByOther(me, now)) return false;
        state.crafter = me;
        state.seen = now;
        return true;
    }

    /** Захват перешёл другому ремесленнику: резерв теперь его, а взятое этот ремесленник относит на склад. */
    private void lose(Villager villager) {
        claimed = null;
        claimLedger = null;
        batch = null;
        wants = new TreeMap<>();
        withdrawal.clear();
        if (stage != Stage.DEPOSIT) {
            CitizenJob.super.release(villager);
            stage = Stage.IDLE;
        }
        afterDeposit = Stage.IDLE;
        keep = Map.of();
    }

    /** Снимает свой захват; счёт изготовленного по заказу остаётся для других ремесленников. */
    private void releaseClaim(boolean dropReservation) {
        if (claimed != null && claimLedger != null) {
            var state = states(claimLedger).get(claimed);
            if (state != null && me != null && me.equals(state.crafter)) state.crafter = null;
            if (dropReservation) claimLedger.releaseOwner(claimed);
        }
        claimed = null;
        claimLedger = null;
    }

    /** Житель больше не ремесленник (смерть, смена роли): резерв и захват снимаются, взятое остаётся у него. */
    @Override
    public void release(Villager villager) {
        me = villager.getUUID();
        forget(villager);
        CitizenJob.super.release(villager);
        withdrawal.clear();
        delivery.clear();
        if (batch != null) batch.task.ledger().releaseOwner(batch.task.owner());
        batch = null;
        releaseClaim(true);
        stage = Stage.IDLE;
    }

    // --- груз в плане ---

    /**
     * Груз ремесленников поселения по их заказам — для плана запросов он будто уже на складе. Учитываются ремесленники,
     * которых видели не дольше {@link #CLAIM_TIMEOUT} тиков назад: выгруженный житель свой груз в учёте не держит.
     * Серверный поток.
     */
    static SortedMap<String, Long> inTransit(ReservationLedger ledger, long now) {
        var result = new TreeMap<String, Long>();
        var crafters = TRANSIT.get(ledger);
        if (crafters == null) return result;
        crafters.values().removeIf(transit -> now - transit.seen() > CLAIM_TIMEOUT);
        for (var transit : crafters.values()) transit.items().forEach((item, count) -> result.merge(item, count, Long::sum));
        return result;
    }

    /** Предметы своих заказов в руках ремесленника; без них житель в учёте груза не числится. */
    private void track(ReservationLedger ledger, Villager villager, long now) {
        if (transitLedger != null && transitLedger != ledger) forget(villager);
        var items = new TreeMap<String, Long>();
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.isEmpty() && handled.contains(stack.getItem())) {
                items.merge(VanillaRecipeBook.itemId(stack.getItem()), (long) stack.getCount(), Long::sum);
            }
        }
        var crafters = TRANSIT.computeIfAbsent(ledger, ignored -> new HashMap<>());
        if (items.isEmpty()) crafters.remove(villager.getUUID());
        else crafters.put(villager.getUUID(), new Transit(now, Map.copyOf(items)));
        transitLedger = ledger;
    }

    private void forget(Villager villager) {
        if (transitLedger == null) return;
        var crafters = TRANSIT.get(transitLedger);
        if (crafters != null) crafters.remove(villager.getUUID());
        transitLedger = null;
    }

    // --- инвентарь ---

    private Map<String, Long> carriedInputs(SimpleContainer inventory) {
        var result = new HashMap<String, Long>();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty()) continue;
            var id = VanillaRecipeBook.itemId(stack.getItem());
            if (batch.inputs.containsKey(id)) result.merge(id, (long) stack.getCount(), Long::sum);
        }
        return result;
    }

    private static int freeSlots(SimpleContainer inventory) {
        int free = 0;
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) if (inventory.getItem(slot).isEmpty()) free++;
        return free;
    }

    private static void remove(SimpleContainer inventory, String item, int count) {
        int left = count;
        for (int slot = 0; slot < inventory.getContainerSize() && left > 0; slot++) {
            var stack = inventory.getItem(slot);
            if (stack.isEmpty() || !VanillaRecipeBook.itemId(stack.getItem()).equals(item)) continue;
            int taken = Math.min(left, stack.getCount());
            stack.shrink(taken);
            left -= taken;
        }
    }

    /** Поместятся ли результат и остатки после списания входов, не изменяя инвентарь. */
    private static boolean fitsAfterCraft(SimpleContainer inventory, Map<String, Integer> used, List<ItemStack> produced) {
        var copy = new SimpleContainer(inventory.getContainerSize());
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) copy.setItem(slot, inventory.getItem(slot).copy());
        used.forEach((id, count) -> remove(copy, id, count));
        for (var stack : produced) {
            if (!copy.addItem(stack.copy()).isEmpty()) return false;
        }
        return true;
    }

    private static Item item(String itemId) {
        return BuiltInRegistries.ITEM.getValue(Identifier.parse(itemId));
    }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return stage != Stage.IDLE && stage != Stage.WAIT || batch != null; }

    @Override
    public String stage() {
        var text = new StringBuilder(stage.name());
        if (batch != null) text.append(' ').append(batch.order.id()).append(' ').append(batch.crafted).append('/').append(batch.crafts);
        if (!reason.isEmpty()) text.append(": ").append(reason);
        return text.toString();
    }
}
