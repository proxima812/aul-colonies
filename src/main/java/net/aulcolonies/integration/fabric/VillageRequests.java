package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.FeedingRule;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.PriorityTable;
import net.aulcolonies.economy.ProducerCatalog;
import net.aulcolonies.economy.Request;
import net.aulcolonies.economy.RequestPlanner;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageState;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * План запросов поселений в мире. Раз в {@link #INTERVAL_TICKS} тиков для каждого активного поселения: остатки, сверка
 * резервов задач и потребности ({@link VillageEconomy#evaluate}), запросы — нехватка открытой стройки и нормы запаса с
 * приоритетами поселения, план {@link RequestPlanner} и публикация заказов на доску сессии под источником {@link #SOURCE}.
 * Пока склады загружены не полностью, план не публикуется: прежние заказы остаются, а план помечается устаревшим.
 * Последний план хранится только в памяти (для {@code /aul village requests}); после рестарта он вычисляется заново.
 */
public final class VillageRequests {
    public static final int INTERVAL_TICKS = 100;
    /** Источник заказов плана на доске сессии. */
    public static final String SOURCE = "plan";
    /** Профессия заказов изготовления: их выполняет ремесленник ({@code CraftingWork}) по рецептам {@code VanillaRecipeBook}. */
    public static final Profession CRAFTING = Profession.CRAFTER;

    /** Опубликованный план: игровой тик расчёта, число жителей для норм, разбивка и заказы. */
    public record Snapshot(long tick, int population, RequestPlanner.Plan plan) {}

    /** Последняя неудачная попытка пересчёта: тик и причина. Прежний план (если был) при этом не менялся. */
    public record Stale(long tick, String reason) {}

    private final Map<VillageId, Snapshot> plans = new LinkedHashMap<>();
    private final Map<VillageId, Stale> stale = new LinkedHashMap<>();
    private long ticks;

    public Optional<Snapshot> plan(VillageId village) { return Optional.ofNullable(plans.get(village)); }

    /** Пусто, если последний пересчёт удался. */
    public Optional<Stale> stale(VillageId village) { return Optional.ofNullable(stale.get(village)); }

    public void tick(MinecraftServer server, ServerSession session, VillageEconomy economy) {
        if (++ticks % INTERVAL_TICKS != 0) return;
        if (!session.citizens().enabled() || !session.villages().writable() || !session.warehouses().writable()) return;
        for (var village : session.villages().villages()) {
            if (village.state() != VillageState.ACTIVE) continue;
            try {
                evaluate(server, session, economy, village);
            } catch (RuntimeException e) {
                // Ошибка плана одного поселения не останавливает сервер и остальные поселения.
                stale.put(village.id(), new Stale(server.overworld().getGameTime(), "ошибка плана: " + e.getMessage()));
                ModConstants.LOGGER.error("[AUL Colonies] Request plan failed for village {}", village.id().value(), e);
            }
        }
    }

    /**
     * Один пересчёт поселения. Пусто, если план не опубликован: измерение недоступно или часть складов выгружена (тогда
     * на доске остаются прежние заказы).
     */
    public Optional<Snapshot> evaluate(MinecraftServer server, ServerSession session, VillageEconomy economy, Village village) {
        var level = CitizenController.level(server, village);
        if (level == null) {
            stale.put(village.id(), new Stale(server.overworld().getGameTime(), "измерение " + village.center().dimension() + " недоступно"));
            return Optional.empty();
        }
        var priorities = session.priorities().table(village.id());
        var report = economy.evaluate(level, village, session.warehouses(), priorities);
        if (!report.stockComplete()) {
            stale.put(village.id(), new Stale(level.getGameTime(), "склады загружены не полностью (выгружено " + report.stock().unloaded()
                    + "), заказы не пересчитаны"));
            return Optional.empty();
        }
        var requests = new ArrayList<Request>(NeedPolicy.norms(report.population(), priorities));
        requests.addAll(construction(session, economy, village, priorities));
        requests.addAll(breeding(session, level, village, report, priorities));
        var settings = new RequestPlanner.Settings(economy.recipes(), ProducerCatalog.DEFAULT, VillageEconomy.CATALOG, CRAFTING);
        var plan = RequestPlanner.plan(requests, VillageEconomy.stockById(report.stock()), report.ledger(), settings);
        session.citizens().orders().publish(village.id(), SOURCE, plan.orders());
        var snapshot = new Snapshot(level.getGameTime(), report.population(), plan);
        plans.put(village.id(), snapshot);
        stale.remove(village.id());
        return Optional.of(snapshot);
    }

    /**
     * Еда для размножения по переписи поселения ({@link FeedingCensus}): хлеб, которого не хватает жителям до порога при
     * свободных кроватях ({@link FeedingRule#breadDemand}), за вычетом хлеба, который курьеры уже несут или зарезервировали.
     * Заодно сообщает планировщику рабочей силы, есть ли работа курьеру: кого кормить и чем из свободного остатка склада.
     * Без переписи (территория загружена не полностью) запроса нет и курьер не нужен.
     */
    private static List<Request> breeding(ServerSession session, ServerLevel level, Village village, VillageEconomy.Report report,
                                          PriorityTable priorities) {
        var census = FeedingCensus.take(level, village).orElse(null);
        if (census == null) {
            session.citizens().feedingNeeded(village.id(), false);
            return List.of();
        }
        var stock = VillageEconomy.stockById(report.stock());
        var ledger = report.ledger();
        var available = new HashMap<String, Long>();
        for (var item : FeedingRule.FOOD_POINTS.keySet()) {
            long free = stock.getOrDefault(item, 0L) - ledger.reserved(item) + courierReserved(ledger, item);
            if (free > 0) available.put(item, free);
        }
        var plan = FeedingRule.plan(new FeedingRule.Input(census.residents(), census.freeBeds(), available));
        session.citizens().feedingNeeded(village.id(), !plan.batches().isEmpty());
        long bread = FeedingRule.breadDemand(census.residents(), census.freeBeds()) - census.courierBread()
                - courierReserved(ledger, FeedingRule.BREAD);
        return bread > 0 ? List.of(NeedPolicy.breeding(bread, priorities)) : List.of();
    }

    /** Сколько предмета зарезервировали курьеры под свои поездки ({@code task:feed:*}). */
    private static long courierReserved(ReservationLedger ledger, String item) {
        long total = 0;
        for (var entry : ledger.reservations()) {
            if (entry.owner().startsWith(CourierWork.OWNER_PREFIX) && entry.itemId().equals(item)) total += entry.count();
        }
        return total;
    }

    /** Нехватка открытой стройки как запросы расхода; владелец — задача стройки {@code task:build:<id>}. */
    private static List<Request> construction(ServerSession session, VillageEconomy economy, Village village, PriorityTable priorities) {
        var site = session.citizens().constructions().active(village.id());
        var result = new ArrayList<Request>();
        for (var material : economy.construction(village.id())) {
            boolean own = site != null && material.id().equals(site.requestId(material.itemId()));
            result.add(NeedPolicy.request(material, own ? site.owner() : material.toNeed().owner(), priorities));
        }
        return result;
    }
}
