package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.DeliveryPlanner;
import net.aulcolonies.citizen.FeedingRule;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Рабочий цикл курьера ({@code COURIER}): днём кормит жителей поселения, между кормлениями доставляет
 * материалы к стройкам через зарегистрированные контейнеры ({@link SiteFreight}).
 * Перепись ({@link FeedingCensus}) и правило кормления ({@link FeedingRule}) выбирают поездку — пару голодных жителей
 * или одного, который дополнит уже готового, — и ровно столько еды размножения, сколько им не хватает до порога.
 *
 * <ol>
 *   <li>Сначала груз: еда размножения в инвентаре (не отданная в прошлой поездке, после рестарта или смены роли)
 *       уходит на склад ({@link WarehouseDelivery}).</li>
 *   <li>Поездка из свободного остатка склада: остаток минус чужие резервы. Еда резервируется владельцем
 *       {@code task:feed:<UUID курьера>} и забирается общим путём {@link WarehouseWithdrawal}: из контейнера уходит не больше
 *       {@code остаток − чужие резервы}, резерв уменьшается ровно на взятое. Если склад отдал не всё, поездка отменяется,
 *       а взятое возвращается на склад.</li>
 *   <li>Курьер подходит к каждому получателю и перед передачей проверяет заново: житель жив, на территории, взрослый,
 *       не ждёт после рождения, ему не хватает еды и для поездки осталась свободная кровать
 *       ({@link FeedingRule#bedLeft}). Еда кладётся в инвентарь получателя целиком или не кладётся совсем — ровно
 *       недостаток до порога ({@link FeedingRule#gift(int, Map, int, java.util.Set)}), не трогая долю следующего
 *       получателя поездки.</li>
 *   <li>Что не удалось отдать, возвращается на склад. Без свободной кровати еда не раздаётся.</li>
 * </ol>
 *
 * Взятое и возвращённое при кормлении попадает в суточную статистику складов от имени курьера, поэтому «взято минус сдано» у курьера —
 * расход еды на кормление. Резерв курьера без живого курьера (после рестарта, смерти или смены роли) снимает любой
 * курьер поселения. Пауза — с причиной в {@link #stage()}.
 */
final class CourierWork implements CitizenJob {
    static final String OWNER_PREFIX = "task:feed:";
    static final int RETRY_TICKS = 100;
    private static final int UNREACHABLE_RETRY = 400;
    private static final double GIVE_DISTANCE = 2.5;
    /** У поездки курьера нет резерва-заглушки потребности: владельца с пустым именем в журнале не бывает. */
    private static final String NO_PLACEHOLDER = "";

    private enum Stage { IDLE, FETCH, DELIVER, DEPOSIT, WAIT }

    /** Резервы поездки курьера в журнале поселения. */
    private record FeedTask(ReservationLedger ledger, String owner) implements WarehouseWithdrawal.Task {
        @Override public String placeholder(String itemId) { return NO_PLACEHOLDER; }
    }

    private final ConstructionSites sites;
    private Stage stage = Stage.IDLE;
    private Stage resume = Stage.IDLE;
    private String reason = "";
    private long retryAt;
    private FeedTask task;
    private FeedingRule.Batch batch;
    /** Карта поездок поселения, где записана текущая поездка ({@code null} — поездки нет). */
    private java.util.Map<String, java.util.Set<String>> claimed;
    /** Номер следующей передачи в поездке. */
    private int next;
    private SortedMap<String, Long> wants = new TreeMap<>();
    private final Map<BlockPos, Long> blacklist = new HashMap<>();
    private final WarehouseWithdrawal withdrawal = new WarehouseWithdrawal();
    private final WarehouseDelivery delivery = new WarehouseDelivery(stack -> RoleHandover.isCargo(Profession.COURIER, stack), stack -> 0);
    private SiteFreight freight;
    private WorkerPickups.Trip pickup;
    private boolean collected;

    boolean collected() { return collected; }
    private final WalkProgress walk = new WalkProgress();

    CourierWork(ConstructionSites sites) {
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
        if (task == null || task.ledger() != ledger) task = new FeedTask(ledger, OWNER_PREFIX + villager.getUUID());
        if (CitizenJob.offDuty(level, villager)) return;
        long now = level.getGameTime();
        blacklist.values().removeIf(until -> until < now);
        if (pickup != null) {
            if (!warehouses.writable() || !pickup.tick(level, villager, village)) {
                pickup.release();
                pickup = null;
                CitizenJob.super.release(villager);
                collected = !RoleHandover.pending(villager).isEmpty();
            }
            return;
        }
        if (freight != null) {
            if (!freight.tick(level, villager, village, warehouses, sites)) {
                freight = null;
                CitizenJob.super.release(villager);
            }
            return;
        }
        switch (stage) {
            case IDLE -> idle(level, villager, village, warehouses, now);
            case WAIT -> {
                if (now >= retryAt) {
                    stage = resume;
                    reason = "";
                }
            }
            case FETCH -> fetch(level, villager, village, warehouses, now);
            case DELIVER -> deliver(level, villager, village, now);
            case DEPOSIT -> deposit(level, villager, village, warehouses, now);
        }
    }

    // --- выбор поездки ---

    private void idle(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (now < retryAt) return;
        reason = "";
        // Сначала груз: еда, которую не удалось отдать, или груз после рестарта и смены роли.
        if (delivery.needed(villager, 1)) {
            if (!startDeposit(level, villager, village, warehouses)) waitFor(now, "склад полон или недоступен", Stage.IDLE);
            return;
        }
        if (!warehouses.writable()) {
            waitFor(now, "журнал складов в защитном режиме", Stage.IDLE);
            return;
        }
        SiteFreight.unmark(villager);
        releaseStale(level);
        var census = FeedingCensus.take(level, village);
        if (census.isEmpty()) {
            if (startFreight(level, villager, village, warehouses)) return;
            waitFor(now, "территория поселения загружена не полностью", Stage.IDLE);
            return;
        }
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        // Несколько курьеров (R3): жители чужих поездок пропускаются, а каждая чужая поездка займёт одну свободную кровать.
        var claims = sites.economy().feedingClaims(village.id());
        claims.remove(task.owner());
        claims.keySet().removeIf(owner -> !liveCourier(level, owner));
        var taken = new java.util.HashSet<String>();
        claims.values().forEach(taken::addAll);
        var residents = census.get().residents().stream().filter(resident -> !taken.contains(resident.id())).toList();
        int freeBeds = Math.max(0, census.get().freeBeds() - claims.size());
        var plan = FeedingRule.plan(new FeedingRule.Input(residents, freeBeds, available(stock)));
        if (plan.batches().isEmpty()) {
            if (startFreight(level, villager, village, warehouses)) return;
            waitFor(now, claims.isEmpty() ? plan.reason() : plan.reason() + " (других поездок курьеров: " + claims.size() + ")", Stage.IDLE);
            return;
        }
        batch = plan.batches().getFirst();
        claimed = claims;
        var ids = new java.util.TreeSet<String>();
        for (var gift : batch.gifts()) ids.add(gift.resident());
        claims.put(task.owner(), ids);
        next = 0;
        startFetch(level, villager, village, warehouses, now);
    }

    /** Еда размножения, которую курьер может взять: остаток склада минус чужие резервы (свой резерв свободен). */
    private Map<String, Long> available(Map<String, Long> stock) {
        var result = new HashMap<String, Long>();
        for (var item : FeedingRule.FOOD_POINTS.keySet()) {
            long free = stock.getOrDefault(item, 0L) - TaskReservations.reservedByOthers(task.ledger(), task.owner(), NO_PLACEHOLDER, item);
            if (free > 0) result.put(item, free);
        }
        return result;
    }

    /**
     * Резервы курьеров, которые никому не нужны: свой (в простое поездки нет) и резервы курьеров, которых нет среди живых
     * загруженных курьеров (рестарт, смерть, смена роли).
     */
    private void releaseStale(ServerLevel level) {
        var ledger = task.ledger();
        var owners = new TreeSet<String>();
        for (var entry : ledger.reservations()) if (entry.owner().startsWith(OWNER_PREFIX)) owners.add(entry.owner());
        for (var owner : owners) {
            if (!owner.equals(task.owner()) && liveCourier(level, owner)) continue;
            ledger.releaseOwner(owner);
        }
    }

    private static boolean liveCourier(ServerLevel level, String owner) {
        UUID id;
        try {
            id = UUID.fromString(owner.substring(OWNER_PREFIX.length()));
        } catch (IllegalArgumentException e) {
            return false;
        }
        return level.getEntity(id) instanceof Villager villager && villager.isAlive()
                && CitizenRoles.get(villager).orElse(null) == Profession.COURIER;
    }

    // --- забор со склада ---

    /** Резерв доводится до того, что ещё не взято; взятое уже снято с резерва при заборе. */
    private void startFetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var carried = carried(villager.getInventory());
        wants = new TreeMap<>();
        batch.items().forEach((item, count) -> {
            long missing = count - carried.getOrDefault(item, 0L);
            if (missing > 0) wants.put(item, missing);
        });
        if (wants.isEmpty()) {
            task.ledger().releaseOwner(task.owner());
            withdrawal.clear();
            stage = Stage.DELIVER;
            walk.start(level);
            return;
        }
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        TaskReservations.sync(task.ledger(), task.owner(), NeedPolicy.FOOD_PRIORITY, wants, stock, item -> NO_PLACEHOLDER);
        if (withdrawal.start(level, villager, village, warehouses, task, wants, blacklist.keySet())) {
            stage = Stage.FETCH;
            return;
        }
        // Склад больше не отдаёт нужное (забрали раньше, пара недоступна): поездка отменяется, взятое уйдёт на склад.
        var missing = wants;
        endBatch();
        waitFor(now, "склад не отдаёт еду для поездки: не хватает " + missing, Stage.IDLE);
    }

    private void fetch(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        if (batch == null) {
            withdrawal.clear();
            stage = Stage.IDLE;
            return;
        }
        var chest = withdrawal.target();
        switch (withdrawal.tick(level, villager, village, warehouses, task, wants)) {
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

    // --- передача жителям ---

    private void deliver(ServerLevel level, Villager villager, Village village, long now) {
        if (batch == null || next >= batch.gifts().size()) {
            endBatch();
            return;
        }
        var gift = batch.gifts().get(next);
        var recipient = recipient(level, village, gift.resident());
        if (recipient == null) {
            skip(level, villager, "получатель " + shortId(gift.resident()) + " недоступен");
            return;
        }
        var pos = recipient.blockPosition();
        if (!CitizenJob.close(villager, pos, GIVE_DISTANCE)) {
            if (walk.failed(level, villager, pos)) {
                skip(level, villager, "получатель " + shortId(gift.resident()) + " недостижим");
                return;
            }
            CitizenJob.walk(villager, pos, 1);
            return;
        }
        CitizenJob.look(villager, pos);
        var problem = give(level, villager, village, recipient);
        if (problem != null) {
            skip(level, villager, problem);
            return;
        }
        next++;
        walk.start(level);
    }

    /**
     * Передача одному получателю; {@code null} — еда отдана, иначе причина, почему нет. Нет свободной кровати — поездка
     * заканчивается целиком: оставшимся получателям еда тоже не нужна.
     */
    private String give(ServerLevel level, Villager courier, Village village, Villager recipient) {
        var census = FeedingCensus.take(level, village).orElse(null);
        if (census == null) return "территория поселения загружена не полностью";
        var resident = census.resident(recipient.getUUID()).orElse(null);
        if (resident == null || !resident.eligible()) return "получатель " + shortId(recipient.getUUID().toString()) + " не может размножаться";
        if (resident.deficit() == 0) return "получатель " + shortId(resident.id()) + " уже сыт";
        var ids = new HashSet<String>();
        for (var gift : batch.gifts()) ids.add(gift.resident());
        if (!FeedingRule.bedLeft(census.residents(), census.freeBeds(), ids)) {
            next = batch.gifts().size();
            return "нет свободных кроватей";
        }
        var cargo = carried(courier.getInventory());
        // Доля следующих получателей поездки остаётся у курьера.
        var own = new HashMap<>(cargo);
        for (int index = next + 1; index < batch.gifts().size(); index++) {
            batch.gifts().get(index).items().forEach((item, count) -> own.merge(item, -(long) count, Long::sum));
        }
        own.values().removeIf(count -> count <= 0);
        var items = FeedingRule.gift(resident.deficit(), own, resident.freeSlots(), resident.food().keySet())
                .or(() -> FeedingRule.gift(resident.deficit(), cargo, resident.freeSlots(), resident.food().keySet()));
        if (items.isEmpty()) return "груза не хватает получателю " + shortId(resident.id()) + " или у него нет места";
        if (!transfer(courier.getInventory(), recipient.getInventory(), items.get())) {
            return "инвентарь получателя " + shortId(resident.id()) + " не вмещает " + items.get();
        }
        courier.swing(InteractionHand.MAIN_HAND);
        ModConstants.LOGGER.info("[AUL Colonies] Village {}: courier {} gave {} to {} (food level {}, needed {} points)",
                village.id().value(), courier.getUUID(), items.get(), recipient.getUUID(), resident.foodLevel(), resident.deficit());
        return null;
    }

    /** Житель поселения по ID: живой, загруженный и на территории; иначе {@code null}. */
    private static Villager recipient(ServerLevel level, Village village, String id) {
        UUID uuid;
        try {
            uuid = UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            return null;
        }
        return level.getEntity(uuid) instanceof Villager villager && villager.isAlive()
                && CitizenController.inside(village, villager.getBlockX(), villager.getBlockZ()) ? villager : null;
    }

    /** Получатель пропускается с причиной; его доля останется в грузе и вернётся на склад. */
    private void skip(ServerLevel level, Villager villager, String why) {
        reason = why;
        next++;
        CitizenJob.super.release(villager);
        walk.start(level);
    }

    /**
     * Переносит ровно {@code items} из инвентаря курьера получателю — целиком или ничего: сначала проверка на копиях,
     * затем перенос настоящих стопок (компоненты предметов сохраняются).
     */
    static boolean transfer(SimpleContainer from, SimpleContainer to, Map<String, Integer> items) {
        var target = copy(to);
        var source = copy(from);
        for (var entry : items.entrySet()) {
            if (!move(source, target, entry.getKey(), entry.getValue())) return false;
        }
        for (var entry : items.entrySet()) move(from, to, entry.getKey(), entry.getValue());
        from.setChanged();
        to.setChanged();
        return true;
    }

    /** Переносит {@code count} предметов по стопкам; {@code false}, если предметов не хватило или они не поместились. */
    private static boolean move(SimpleContainer from, SimpleContainer to, String item, int count) {
        int left = count;
        for (int slot = 0; slot < from.getContainerSize() && left > 0; slot++) {
            var stack = from.getItem(slot);
            if (stack.isEmpty() || !itemId(stack).equals(item)) continue;
            var part = stack.split(Math.min(left, stack.getCount()));
            int offered = part.getCount();
            var rest = to.addItem(part);
            if (!rest.isEmpty()) {
                // Не поместилось: остаток возвращается в ту же клетку, ничего не теряется.
                if (stack.isEmpty()) from.setItem(slot, rest);
                else stack.grow(rest.getCount());
                return false;
            }
            left -= offered;
        }
        return left == 0;
    }

    private static SimpleContainer copy(SimpleContainer container) {
        var copy = new SimpleContainer(container.getContainerSize());
        for (int slot = 0; slot < container.getContainerSize(); slot++) copy.setItem(slot, container.getItem(slot).copy());
        return copy;
    }

    // --- возврат груза ---

    private void deposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, long now) {
        var chest = delivery.target();
        switch (delivery.tick(level, villager, village, warehouses)) {
            case WALKING -> {}
            case DELIVERED -> stage = Stage.IDLE;
            case FAILED -> {
                delivery.clear();
                if (chest != null) blacklist.put(chest, now + UNREACHABLE_RETRY);
                waitFor(now, "склад полон или недоступен", Stage.IDLE);
            }
        }
    }

    private boolean startDeposit(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (!delivery.start(level, villager, village, warehouses, blacklist.keySet())) return false;
        CitizenJob.super.release(villager);
        stage = Stage.DEPOSIT;
        return true;
    }

    /** Конец поездки: резерв снимается, неотданное курьер относит на склад (стадия {@code IDLE} начинает с доставки). */
    private void endBatch() {
        if (task != null) task.ledger().releaseOwner(task.owner());
        unclaim();
        batch = null;
        next = 0;
        wants = new TreeMap<>();
        withdrawal.clear();
        stage = Stage.IDLE;
    }

    private void waitFor(long now, String why, Stage after) {
        reason = why;
        retryAt = now + RETRY_TICKS;
        resume = after;
        stage = Stage.WAIT;
    }

    /**
     * Житель больше не курьер (смерть, смена роли): резерв снимается, взятое остаётся у него; при смене роли его сдаёт на
     * склад общий шаг {@link RoleHandover}.
     */
    @Override
    public void release(Villager villager) {
        CitizenJob.super.release(villager);
        if (freight != null) freight.release(villager);
        freight = null;
        if (pickup != null) pickup.release();
        pickup = null;
        withdrawal.clear();
        delivery.clear();
        if (task != null) task.ledger().releaseOwner(task.owner());
        unclaim();
        batch = null;
        next = 0;
        stage = Stage.IDLE;
    }

    /** Поездка закончена или отменена: её жители свободны для других курьеров. */
    private void unclaim() {
        if (claimed != null && task != null) claimed.remove(task.owner());
        claimed = null;
    }

    private boolean startFreight(ServerLevel level, Villager worker, Village village, WarehouseJournal journal) {
        var open = sites.open(village.id());
        var pickups = sites.economy().pickups(village.id());
        var offers = new java.util.ArrayList<DeliveryPlanner.Offer>();
        pickups.offers(level, worker, offers);
        for (var site : open) {
            if (site.freight.waitingSince() >= 0) offers.add(new DeliveryPlanner.Offer(DeliveryPlanner.Kind.CONSTRUCTION,
                    site.id(), site.freight.waitingSince(), site.origin().distSqr(worker.blockPosition())));
        }
        var best = DeliveryPlanner.next(offers, level.getGameTime()).orElse(null);
        if (best == null) return false;
        if (best.kind() == DeliveryPlanner.Kind.PICKUP) {
            pickup = pickups.start(level, worker, UUID.fromString(best.id()));
            return pickup != null;
        }
        for (var site : open) {
            if (site.id().equals(best.id()) && site.freight.start(level, worker, village, journal, sites)) {
                freight = site.freight;
                return true;
            }
        }
        return false;
    }

    // --- инвентарь ---

    /** Груз курьера — еда размножения; её же сдаёт общий шаг смены роли ({@link RoleHandover}). */
    static boolean isFood(ItemStack stack) { return FeedingRule.FOOD_POINTS.containsKey(itemId(stack)); }

    /** Еда размножения в инвентаре курьера. */
    private static Map<String, Long> carried(SimpleContainer inventory) {
        var result = new HashMap<String, Long>();
        FeedingCensus.food(inventory).forEach((item, count) -> result.put(item, (long) count));
        return result;
    }

    private static String itemId(ItemStack stack) { return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(); }

    private static String shortId(String id) { return id.length() > 8 ? id.substring(0, 8) : id; }

    /** B5: шаг, который сход не прерывает (груз, захват, путь к чужой деревне). */
    @Override
    public boolean urgent() { return stage != Stage.IDLE && stage != Stage.WAIT || pickup != null || freight != null; }

    @Override
    public String stage() {
        if (pickup != null) return "PICKUP";
        if (freight != null) return freight.stage();
        var text = new StringBuilder(stage.name());
        if (batch != null) text.append(' ').append(next).append('/').append(batch.gifts().size());
        if (!reason.isEmpty()) text.append(": ").append(reason);
        return text.toString();
    }
}
