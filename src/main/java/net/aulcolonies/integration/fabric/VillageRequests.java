package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.FeedingRule;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.ItemSpec;
import net.aulcolonies.economy.NeedKind;
import net.aulcolonies.economy.PriorityTable;
import net.aulcolonies.economy.ProducerCatalog;
import net.aulcolonies.economy.Recipe;
import net.aulcolonies.economy.RecipeBook;
import net.aulcolonies.economy.Request;
import net.aulcolonies.economy.RequestAging;
import net.aulcolonies.economy.RequestPlanner;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageState;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * План запросов поселений в мире. Раз в {@link #INTERVAL_TICKS} тиков для каждого активного поселения: остатки, сверка
 * резервов задач и потребности ({@link VillageEconomy#evaluate}), запросы — нехватка открытой стройки и нормы запаса с
 * приоритетами поселения и надбавкой за ожидание ({@link RequestAging}), план {@link RequestPlanner} и публикация заказов
 * на доску сессии под источником {@link #SOURCE}. После публикации снимаются сиротские резервы ремесленников
 * ({@code CraftingWork.releaseOrphans}).
 * Пока склады загружены не полностью, план не публикуется: прежние заказы остаются, а план помечается устаревшим.
 * Последний план и возраст запросов хранятся только в памяти (для {@code /aul village requests}); после рестарта они
 * вычисляются заново.
 */
public final class VillageRequests {
    public static final int INTERVAL_TICKS = 100;
    /** Источник заказов плана на доске сессии. */
    public static final String SOURCE = "plan";
    /** Профессия заказов изготовления: их выполняет ремесленник ({@code CraftingWork}) по рецептам {@code VanillaRecipeBook}. */
    public static final Profession CRAFTING = Profession.CRAFTER;

    /**
     * Опубликованный план: игровой тик расчёта, число жителей для норм, разбивка и заказы, надбавки за ожидание по ID
     * запросов верхнего уровня (только ненулевые; приоритет запроса в плане уже включает надбавку) и груз ремесленников,
     * который план посчитал запасом поселения (уже входит в «склад» разбивки).
     */
    public record Snapshot(long tick, int population, RequestPlanner.Plan plan, SortedMap<String, Integer> aging,
                           SortedMap<String, Long> transit, SortedMap<String, String> unavailable) {
        public Snapshot {
            aging = Collections.unmodifiableSortedMap(new TreeMap<>(aging));
            transit = Collections.unmodifiableSortedMap(new TreeMap<>(transit));
            unavailable = Collections.unmodifiableSortedMap(new TreeMap<>(unavailable));
        }
    }

    /** Последняя неудачная попытка пересчёта: тик и причина. Прежний план (если был) при этом не менялся. */
    public record Stale(long tick, String reason) {}

    private final Map<VillageId, Snapshot> plans = new LinkedHashMap<>();
    private final Map<VillageId, Stale> stale = new LinkedHashMap<>();
    /** Поселения без печи, которым понадобилась бы плавка (A31): спрос на мастерскую для плана развития; только память. */
    private final java.util.Set<VillageId> workshops = new java.util.HashSet<>();
    /** Возраст запросов по поселениям; только память сессии. */
    private final Map<VillageId, RequestAging> aging = new HashMap<>();
    private long agingPeriod = RequestAging.PERIOD_TICKS;
    private long ticks;

    public Optional<Snapshot> plan(VillageId village) { return Optional.ofNullable(plans.get(village)); }

    /**
     * Части разбивки запроса — склад, изготовление, добыча, игрок, только ненулевые: {@code /aul village requests} и книга
     * планов ратуши (B4).
     */
    public static List<String> parts(RequestPlanner.Resolution resolution, boolean ru) {
        var parts = new ArrayList<String>();
        if (resolution.fromStock() > 0) parts.add((ru ? "склад " : "stock ") + resolution.fromStock()
                + stockDetail(resolution.stock(), resolution.request().item().key()));
        resolution.craft().ifPresent(craft -> parts.add((ru ? "изготовление " : "craft ") + resolution.crafted() + (ru ? " (рецепт " : " (recipe ")
                + craft.recipe().id() + (ru ? ", изготовлений " : ", crafts ") + craft.crafts() + (ru ? ", можно начать " : ", ready ") + craft.ready() + ")"));
        resolution.producer().ifPresent(profession -> parts.add((ru ? "добыча " : "gather ") + resolution.mined() + " — " + profession.id()));
        if (resolution.player() > 0) parts.add((ru ? "игроку " : "player ") + resolution.player());
        return parts;
    }

    /** Приоритет категории и надбавка за ожидание: {@code 100} или {@code 100 +50 за ожидание} (итог в плане — 150). */
    public static String priority(int effective, int bonus, boolean ru) {
        return bonus > 0 ? (effective - bonus) + " +" + bonus + (ru ? " за ожидание" : " for waiting") : String.valueOf(effective);
    }

    /** Состав со склада, если он не сводится к самому запрошенному предмету (тег, категория, варианты входа). */
    private static String stockDetail(Map<String, Long> stock, String item) {
        if (stock.size() == 1 && stock.containsKey(item)) return "";
        return " (" + String.join(", ", stock.entrySet().stream().map(entry -> entry.getKey() + " " + entry.getValue()).toList()) + ")";
    }

    /** Заказ работы: {@code предмет ×N [приоритет] по рецепту}. */
    public static String order(net.aulcolonies.economy.WorkOrder order, boolean ru) {
        return order.item().key() + " ×" + order.count() + " [" + order.priority() + "]"
                + (order.recipe().isEmpty() ? "" : (ru ? " по " : " via ") + order.recipe());
    }

    /** Печи на территории нет, а план использовал бы рецепты печи — нужна мастерская (последний пересчёт). */
    public boolean workshopNeeded(VillageId village) { return workshops.contains(village); }

    /** В разбивке запроса есть изготовление в печи (на любом уровне входов). */
    private static boolean smelts(RequestPlanner.Resolution resolution) {
        return resolution.craft().map(craft -> craft.recipe().station() == Recipe.Station.SMELTING
                || craft.inputs().stream().anyMatch(VillageRequests::smelts)).orElse(false);
    }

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
        // Приоритеты поселения (переопределения игрока) с дневными поправками мэра (G1).
        var priorities = economy.governance().apply(village.id(), session.priorities().table(village.id()));
        var report = economy.evaluate(level, village, session.warehouses(), priorities);
        var residents = CitizenController.residents(level, village);
        economy.pickups(village.id()).refresh(level, residents, report.stockComplete() && report.stock().available() > 0);
        var open = session.citizens().constructions().open(village.id());
        long freeChests = report.stock().items().getOrDefault(net.minecraft.resources.Identifier.parse(SiteDepot.ITEM), 0L)
                - report.ledger().reserved(SiteDepot.ITEM);
        for (var site : open) site.freight.refresh(level, village, session.warehouses(), open, freeChests);
        session.citizens().keeperNeeded(village.id(), report.stockComplete() && report.stock().capacity().low()
                && KeeperWork.canCompact(level, village, session.warehouses()));
        // Разведчик нужен для обхода окрестностей (J4) и пока идёт поход основания: он ведёт его впереди (J5).
        session.citizens().scoutNeeded(village.id(), VillageSurvey.needed(level, village, residents.size())
                || residents.size() >= net.aulcolonies.village.VillageTier.VILLAGE.residents() && VillageFounding.expedition(session.villages().villages(), session.warehouses(), village, level.getGameTime(),
                        VillageFounding.EXPEDITION_REACH).isPresent());
        if (!report.stockComplete()) {
            stale.put(village.id(), new Stale(level.getGameTime(), "склады загружены не полностью (выгружено " + report.stock().unloaded()
                    + "), заказы не пересчитаны"));
            return Optional.empty();
        }
        var requests = new ArrayList<Request>(NeedPolicy.norms(report.population(), priorities));
        long depots = open.stream().filter(site -> site.freight.needsChest()).count();
        if (depots > 0 && session.config().citizens().couriersPerVillage() > 0) {
            requests.add(Request.stockNorm(SiteDepot.OWNER, NeedKind.CONSTRUCTION, ItemSpec.item(SiteDepot.ITEM),
                    depots, priorities.priority(NeedKind.CONSTRUCTION)));
        }
        requests.addAll(construction(session, economy, village, priorities));
        requests.addAll(breeding(session, level, village, report, priorities));
        requests.addAll(lighting(session, level, village, report, priorities));
        requests.addAll(bell(session, level, village, report, priorities));
        requests.addAll(stable(session, level, village, report, priorities));
        requests.addAll(archery(session, level, village, report, residents, priorities));
        requests.addAll(gear(session, level, village, report, residents, priorities));
        // Основание дочерней деревни (P11): пока деревня к нему готова, норма одного сундука для склада переселенца.
        var developer = net.aulcolonies.AulColoniesMod.bootstrap().development(server);
        var development = developer.flatMap(last -> last.plan(village.id()));
        if (VillageFounding.ready(level, village, development)) requests.add(NeedPolicy.expedition(priorities));
        // Ратуша (B3): план развития ждёт только кафедру — норма одной кафедры, пока она не появится на складе.
        if (developer.map(value -> value.lecternWanted(village.id())).orElse(false)) requests.add(NeedPolicy.townHall(priorities));
        long now = level.getGameTime();
        // Что работники сейчас не могут добыть (A30): план отдаёт это игроку, пока отметка не истечёт.
        var unavailable = session.citizens().orders().unavailable(village.id(), now);
        requests.addAll(tools(level, village, report, priorities, unavailable,
                !economy.construction(village.id()).isEmpty() || !session.citizens().housed(village.id()),
                session.citizens().constructions().roads()));
        // Алхимия (M6): зелья склада по виду, нормы входов варки (нехватку покажет план запросов) и спрос на алхимика.
        var potions = AlchemistWork.potions(level, village, session.warehouses());
        var alchemy = AlchemistWork.survey(level, village, VillageEconomy.stockById(report.stock()), potions, report.ledger());
        session.citizens().alchemistNeeded(village.id(), alchemy.workable());
        alchemy.norms().forEach((item, count) -> requests.add(NeedPolicy.alchemy(item, count, priorities)));
        var aged = aging(village.id()).apply(requests, now);
        // Рецепты печи — только если на территории есть печь (A31); иначе плавка недоступна, и план её не заказывает.
        int furnaces = SmelterWork.furnaceCount(level, village);
        boolean furnace = furnaces > 0;
        session.citizens().furnaces(village.id(), furnaces);
        var recipes = furnace ? economy.recipes() : RecipeBook.only(economy.recipes(), Recipe.Station.CRAFTING);
        // J3: без квоты шахтёров (minersPerVillage = 0) план не заказывает его добычу: уголь — из древесного, железо — у игрока.
        var blocked = new java.util.TreeSet<>(unavailable.keySet());
        if (session.config().citizens().minersPerVillage() == 0) {
            ProducerCatalog.DEFAULT.products(Profession.MINER).forEach(spec -> blocked.add(spec.key()));
        }
        var settings = new RequestPlanner.Settings(recipes, ProducerCatalog.DEFAULT, VillageEconomy.CATALOG, CRAFTING,
                Profession.SMELTER, blocked);
        // Груз начатых партий ремесленников — запас поселения: он уже взят со склада или изготовлен и вернётся туда.
        var transit = new TreeMap<>(CraftingWork.inTransit(report.ledger(), now));
        SmelterWork.inTransit(report.ledger(), now).forEach((item, count) -> transit.merge(item, count, Long::sum));
        var stock = new HashMap<>(VillageEconomy.stockById(report.stock()));
        session.citizens().mineNeeded(village.id(), MinerWork.find(level, village) != null);
        long apples = stock.getOrDefault("minecraft:golden_apple", 0L);
        long healing = potions.getOrDefault(HealerWork.HEALING_POTION, 0L);
        session.citizens().healerNeeded(village.id(), HealerWork.needed(residents, apples, healing));
        // Воины (M3): спрос не больше оружия ближнего боя на складе и в руках воинов.
        session.citizens().weapons(village.id(), session.config().citizens().warriorsPerVillage() > 0
                ? CombatWork.weapons(Profession.WARRIOR, stock, residents) : 0);
        // Маг (M7): нужен, пока его взрывные зелья есть на складе (учёт по видам) или в руках мага.
        session.citizens().mageNeeded(village.id(), PotionStyle.stocked(potions) > 0 || residents.stream().anyMatch(
                v -> CitizenRoles.get(v).orElse(null) == Profession.MAGE && PotionStyle.INSTANCE.armed(v)));
        transit.forEach((item, count) -> stock.merge(item, count, Long::sum));
        var plan = RequestPlanner.plan(aged.requests(), stock, report.ledger(), settings);
        // Печи нет: понадобилась бы плавка — поселению нужна мастерская с печами (план развития её построит).
        boolean workshop = false;
        if (!furnace) {
            var full = new RequestPlanner.Settings(economy.recipes(), ProducerCatalog.DEFAULT, VillageEconomy.CATALOG, CRAFTING,
                    Profession.SMELTER, blocked);
            workshop = RequestPlanner.plan(aged.requests(), stock, report.ledger(), full).requests().stream().anyMatch(VillageRequests::smelts);
        }
        if (furnace && furnaces < session.config().citizens().smeltersPerVillage()) {
            int adults = (int) CitizenController.residents(level, village).stream()
                    .filter(v -> !CitizenController.isNitwit(v) && !VillageMigration.migrating(v)).count();
            long orders = plan.orders().stream().filter(order -> order.profession() == Profession.SMELTER).count();
            workshop = Math.min(orders, session.citizens().smelterQuota(adults)) > furnaces;
        }
        if (workshop) workshops.add(village.id());
        else workshops.remove(village.id());
        session.citizens().orders().publish(village.id(), SOURCE, plan.orders());
        // Торговля с соседями (P9): излишек этой деревни нужен соседней, у которой есть изумруды.
        if (session.config().citizens().merchantsPerVillage() > 0) {
            session.citizens().tradeNeeded(village.id(), VillageTrade.find(level, session, economy, village).isPresent());
        }
        afterPublish(session, village, report.ledger(), plan, now);
        releaseOrphans(level.getServer(), report.ledger(), village);
        var snapshot = new Snapshot(now, report.population(), plan, aged.bonuses(), transit, unavailable);
        plans.put(village.id(), snapshot);
        stale.remove(village.id());
        return Optional.of(snapshot);
    }

    /**
     * Колокол центра (P11): дочернее поселение основано без колокола — пока у центра колокола нет, норма одного колокола
     * ({@code need:bell}); изготовить его нельзя, поэтому он запрашивается у игрока (прилавок склада купит). Колокол на складе
     * или в руках строителя — спрос на строителя ({@link BellWork}); пока колокол несут, новый не запрашивается.
     */
    private static List<Request> bell(ServerSession session, ServerLevel level, Village village, VillageEconomy.Report report,
                                      PriorityTable priorities) {
        if (!BellPost.needed(level, village)) {
            session.citizens().bellNeeded(village.id(), false);
            return List.of();
        }
        boolean carried = CitizenController.residents(level, village).stream()
                .anyMatch(villager -> villager.getInventory().hasAnyOf(java.util.Set.of(net.minecraft.world.item.Items.BELL)));
        boolean stocked = VillageEconomy.stockById(report.stock()).getOrDefault(NeedPolicy.BELL_ITEM, 0L) > 0;
        session.citizens().bellNeeded(village.id(), stocked || carried);
        return carried ? List.of() : List.of(NeedPolicy.bell(priorities));
    }

    /**
     * Конюшня (M8): пока у деревни есть достроенная конюшня, нужен животновод, а склад держит сёдла — по одному на
     * приручённую взрослую лошадь деревни без седла — и, пока стадо меньше предела, две золотые моркови на пару. Седло и
     * морковь, которые жители уже несут, из нормы вычитаются. Изготовить их может ремесленник, иначе их приносит игрок.
     */
    private static List<Request> stable(ServerSession session, ServerLevel level, Village village, VillageEconomy.Report report,
                                        PriorityTable priorities) {
        var stables = VillageHorses.stables(level, village);
        session.citizens().herderNeeded(village.id(), !stables.isEmpty());
        if (stables.isEmpty()) return List.of();
        var herd = VillageHorses.herd(level, village);
        var residents = CitizenController.residents(level, village);
        long carriedSaddles = residents.stream().mapToLong(v -> v.getInventory().countItem(net.minecraft.world.item.Items.SADDLE)).sum();
        long carriedFood = residents.stream().mapToLong(v -> v.getInventory().countItem(net.minecraft.world.item.Items.GOLDEN_CARROT)).sum();
        var result = new ArrayList<Request>();
        long saddles = herd.stream().filter(horse -> horse.isTamed() && !horse.isBaby() && !horse.isSaddled()).count() - carriedSaddles;
        if (saddles > 0) result.add(NeedPolicy.stable("minecraft:saddle", saddles, priorities));
        long tamed = herd.stream().filter(horse -> horse.isTamed() && !horse.isBaby()).count();
        long food = 2 - carriedFood;
        if (herd.size() < VillageHorses.capacity(stables) && tamed >= 2 && food > 0) {
            result.add(NeedPolicy.stable("minecraft:golden_carrot", food, priorities));
        }
        return result;
    }

    /**
     * Снаряжение войск (M4): нормы меча воина и брони бойцов по лучшему уровню, на который хватает материала на складе и в
     * начатых партиях ремесленников и плавильщиков ({@link CombatGear#requests}). Желаемое число воинов — спрос M3 без
     * верха по оружию и без рейда, но не больше квоты с учётом населения. Квота воинов 0 — войск нет, норм нет.
     */
    private static List<Request> gear(ServerSession session, ServerLevel level, Village village, VillageEconomy.Report report,
                                      List<net.minecraft.world.entity.npc.villager.Villager> residents, PriorityTable priorities) {
        int quota = session.config().citizens().warriorsPerVillage();
        if (quota <= 0) return List.of();
        int adults = (int) residents.stream().filter(v -> !CitizenController.isNitwit(v) && !VillageMigration.migrating(v)).count();
        int wanted = Math.min(net.aulcolonies.citizen.WorkforcePlanner.warriors(adults, false, Long.MAX_VALUE),
                net.aulcolonies.citizen.WorkforcePlanner.quota(quota, adults, net.aulcolonies.citizen.WorkforcePlanner.ADULTS_PER_WORKER));
        long now = level.getGameTime();
        var stock = VillageEconomy.stockById(report.stock());
        var materials = new HashMap<>(stock);
        CraftingWork.inTransit(report.ledger(), now).forEach((item, count) -> materials.merge(item, count, Long::sum));
        SmelterWork.inTransit(report.ledger(), now).forEach((item, count) -> materials.merge(item, count, Long::sum));
        return CombatGear.requests(residents, wanted, stock, materials, priorities);
    }

    /**
     * Лучники (M5): луки поселения на складе и в руках лучников — верх спроса на лучников; пока луки есть, склад держит
     * стрелы — по партии лучника ({@link BowStyle#ARROW_BATCH}) на каждый лук, но не больше квоты. Стрелы делает ремесленник.
     * Пока лучников хочется больше, чем луков (спрос без верха по лукам и без рейда, не больше квоты с учётом населения),
     * склад держит недостающие луки — норма {@code need:combat/bow}, как меч воина в M4: лук делает ремесленник, а нить, если
     * её нет, план запросов просит у игрока. Квота лучников 0 — ни спроса, ни норм.
     */
    private static List<Request> archery(ServerSession session, ServerLevel level, Village village, VillageEconomy.Report report,
                                         List<net.minecraft.world.entity.npc.villager.Villager> residents, PriorityTable priorities) {
        int quota = session.config().citizens().archersPerVillage();
        var stock = VillageEconomy.stockById(report.stock());
        long bows = quota > 0 ? CombatWork.weapons(Profession.ARCHER, stock, residents) : 0;
        session.citizens().bows(village.id(), bows);
        if (quota <= 0) return List.of();
        var result = new ArrayList<Request>();
        int adults = (int) residents.stream().filter(v -> !CitizenController.isNitwit(v) && !VillageMigration.migrating(v)).count();
        int wanted = Math.min(net.aulcolonies.citizen.WorkforcePlanner.archers(adults, false, Long.MAX_VALUE),
                net.aulcolonies.citizen.WorkforcePlanner.quota(quota, adults, net.aulcolonies.citizen.WorkforcePlanner.ADULTS_PER_WORKER));
        if (wanted > bows) {
            // Норма — запас именно луков: что уже лежит, плюс недостающее.
            var bow = CombatGear.id(net.minecraft.world.item.Items.BOW);
            result.add(NeedPolicy.combat(bow, stock.getOrDefault(bow, 0L) + (wanted - bows), priorities));
        }
        if (bows > 0) result.add(NeedPolicy.arrows(Math.min(bows, quota) * (long) BowStyle.ARROW_BATCH, priorities));
        return result;
    }

    /**
     * Освещение (стражник): пока на территории есть тёмные места, норма запаса факелов — по одному на место, не больше партии
     * стражника. Факел изготавливает ремесленник из палки и угля или древесного угля. Стражник нужен, когда есть тёмные места
     * и факелы на складе или в руках стражников.
     */
    private static List<Request> lighting(ServerSession session, ServerLevel level, Village village, VillageEconomy.Report report,
                                          PriorityTable priorities) {
        var stock = VillageEconomy.stockById(report.stock());
        var result = new ArrayList<Request>();
        // Голем (стражник): пока големов меньше нужного, норма четырёх железных блоков и тыквы; стражник нужен, когда они есть.
        boolean golem = false;
        if (session.config().citizens().guardsPerVillage() > 0 && GuardWork.golems(level, village) > 0) {
            result.add(NeedPolicy.golem(GuardWork.IRON_BLOCK, net.aulcolonies.citizen.GolemRule.IRON_BLOCKS, priorities));
            result.add(NeedPolicy.golem(GuardWork.PUMPKIN, 1, priorities));
            golem = stock.getOrDefault(GuardWork.IRON_BLOCK, 0L) >= net.aulcolonies.citizen.GolemRule.IRON_BLOCKS
                    && stock.getOrDefault(GuardWork.PUMPKIN, 0L) >= 1;
        }
        // Квота стражников 0 — освещение выключено: факелы никто не поставит, склад под них не копится.
        if (session.config().citizens().guardsPerVillage() <= 0) {
            session.citizens().lightingNeeded(village.id(), false);
            return result;
        }
        var spots = LightingSurvey.darkSpots(level, village, GuardWork.SEARCH_LIMIT);
        if (spots.isEmpty()) {
            session.citizens().lightingNeeded(village.id(), golem);
            return result;
        }
        long stocked = stock.getOrDefault(NeedPolicy.LIGHT_ITEM, 0L);
        boolean carried = CitizenController.residents(level, village).stream()
                .filter(villager -> CitizenRoles.get(villager).orElse(null) == Profession.GUARD)
                .anyMatch(villager -> villager.getInventory().hasAnyOf(java.util.Set.of(net.minecraft.world.item.Items.TORCH)));
        session.citizens().lightingNeeded(village.id(), stocked > 0 || carried || golem);
        result.add(NeedPolicy.lighting(Math.min(GuardWork.BATCH, spots.size()), priorities));
        return result;
    }

    /** Владельцы резервов работ, которые держит один житель: стражник, поход за инструментом, торговец, переселенец, колокол. */
    private static final List<String> WORKER_OWNERS = List.of(GuardWork.OWNER_PREFIX, ToolSupply.OWNER_PREFIX, MerchantWork.OWNER_PREFIX,
            SettlerWork.OWNER_PREFIX, RoadWork.OWNER_PREFIX, BellWork.OWNER_PREFIX, JobSupply.OWNER, AlchemistWork.OWNER_PREFIX);

    /**
     * Резервы жителей, которых нет среди живых загруженных (смерть, выгрузка, рестарт): снимаются, как сиротские резервы
     * курьера. Работа после рестарта начинается заново, поэтому резерв без живого владельца никому не нужен.
     */
    private static void releaseOrphans(MinecraftServer server, ReservationLedger ledger, Village village) {
        var owners = new java.util.TreeSet<String>();
        for (var entry : ledger.reservations()) {
            for (var prefix : WORKER_OWNERS) if (entry.owner().startsWith(prefix)) owners.add(entry.owner());
        }
        for (var owner : owners) {
            java.util.UUID id;
            try {
                id = java.util.UUID.fromString(owner.substring(owner.lastIndexOf(':') + 1));
            } catch (IllegalArgumentException e) {
                ledger.releaseOwner(owner);
                continue;
            }
            boolean alive = false;
            for (var level : server.getAllLevels()) {
                if (level.getEntity(id) instanceof net.minecraft.world.entity.npc.villager.Villager villager && villager.isAlive()) alive = true;
            }
            if (!alive) {
                ledger.releaseOwner(owner);
                ModConstants.LOGGER.info("[AUL Colonies] Village {}: released orphaned reservation {}", village.id().value(), owner);
            }
        }
    }

    /** Кому какой инструмент нужен: каменотёсу — кирка, пастуху — ножницы, лесорубу — топор. */
    private static final Map<Profession, ToolSupply.Kind> TOOLS = Map.of(
            Profession.MINER, ToolSupply.Kind.MINING_PICKAXE, Profession.QUARRYMAN, ToolSupply.Kind.PICKAXE, Profession.SHEPHERD, ToolSupply.Kind.SHEARS, Profession.LUMBERJACK, ToolSupply.Kind.AXE,
            Profession.FARMER, ToolSupply.Kind.HOE);

    /**
     * Инструменты (2026-12-09): норма запаса инструмента вида — по одному на работника этой профессии без инструмента, минус
     * подходящие инструменты на складе. Кирка и ножницы нужны и тогда, когда работы нет из-за их отсутствия (отметка A30
     * «нет кирки»): иначе без заказов не было бы и работника, и кирки. Заказывается каменный вариант, если на складе есть
     * булыжник, иначе деревянный; ножницы — из железа.
     */
    private static List<Request> tools(ServerLevel level, Village village, VillageEconomy.Report report, PriorityTable priorities,
                                       SortedMap<String, String> unavailable, boolean building, VillageRoads roads) {
        var stock = VillageEconomy.stockById(report.stock());
        // Топор и мотыга необязательны: их делают только из излишка дерева (норма брёвен выполнена), когда нет стройки и план
        // развития уже решил, что кроватей хватает, —
        // иначе они отнимали бы у дома доски и руки ремесленника.
        long logs = stock.entrySet().stream().filter(entry -> NeedPolicy.WOOD_ITEMS.matches(entry.getKey(), VillageEconomy.CATALOG))
                .mapToLong(Map.Entry::getValue).sum();
        boolean spare = !building && logs >= NeedPolicy.WOOD_BASE + NeedPolicy.WOOD_PER_CITIZEN * report.population();
        var lacking = new java.util.EnumMap<ToolSupply.Kind, Integer>(ToolSupply.Kind.class);
        for (var villager : CitizenController.residents(level, village)) {
            var kind = CitizenRoles.get(villager).map(TOOLS::get).orElse(null);
            if (kind != null && ToolSupply.held(villager, kind).isEmpty()) lacking.merge(kind, 1, Integer::sum);
        }
        for (var kind : ToolSupply.Kind.values()) {
            if (unavailable.containsValue(kind.missing)) lacking.merge(kind, 1, Math::max);
        }
        // Лопата строителя (этап 7.2) нужна, пока у деревни есть дорога: по одной на строителя без лопаты, а если строителя
        // на территории нет и с лопатой на дороге его недавно не видели — одна заранее. Без лопаты дорогу не проложить,
        // поэтому излишек дерева не требуется.
        if (roads.pending(village.id())) {
            int builders = 0, without = 0;
            for (var villager : CitizenController.residents(level, village)) {
                if (CitizenRoles.get(villager).orElse(null) != Profession.BUILDER) continue;
                builders++;
                if (ToolSupply.held(villager, ToolSupply.Kind.SHOVEL).isEmpty()) without++;
            }
            boolean equipped = roads.equipped(village.id(), level.getGameTime());
            int shovels = builders == 0 ? (equipped ? 0 : 1) : without;
            if (shovels > 0) lacking.merge(ToolSupply.Kind.SHOVEL, shovels, Math::max);
        }
        var result = new ArrayList<Request>();
        // Земля для ям дороги: по одной на яму, что ещё надо засыпать, минус земля в руках строителей. Её даёт каменотёс из
        // карьера (ProducerCatalog) или игрок; пока земли нет, строитель ждёт у ямы.
        int bridges = roads.bridgesLeft(level, village.id());
        if (bridges > 0) {
            long carried = CitizenController.residents(level, village).stream()
                    .filter(villager -> CitizenRoles.get(villager).orElse(null) == Profession.BUILDER)
                    .mapToLong(v -> RoadWork.count(v, net.minecraft.world.item.Items.COBBLESTONE)).sum();
            long need = Math.min(bridges, VillageRoads.DIRT_BATCH) - carried;
            if (need > 0) result.add(NeedPolicy.roadFill(VillageRoads.STONE, need, priorities));
        }
        int fills = roads.fillsLeft(level, village.id());
        if (fills > 0) {
            long carried = CitizenController.residents(level, village).stream()
                    .filter(villager -> CitizenRoles.get(villager).orElse(null) == Profession.BUILDER)
                    .mapToLong(RoadWork::dirt).sum();
            long need = Math.min(fills, VillageRoads.DIRT_BATCH) - carried;
            if (need > 0) result.add(NeedPolicy.roadFill(VillageRoads.DIRT, need, priorities));
        }
        lacking.forEach((kind, count) -> {
            if ((kind == ToolSupply.Kind.AXE || kind == ToolSupply.Kind.HOE) && !spare) return;
            long stocked = stock.entrySet().stream().filter(entry -> kind.matches(entry.getKey())).mapToLong(Map.Entry::getValue).sum();
            long missing = count - stocked;
            if (missing > 0) result.add(NeedPolicy.tool(kind.name().toLowerCase(java.util.Locale.ROOT), kind.order(stock), missing, priorities));
        });
        return result;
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
        session.citizens().feedingNeeded(village.id(), plan.batches().size());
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

    /**
     * Только для тестов: длина периода старения в тиках вместо игрового дня {@link RequestAging#PERIOD_TICKS}. Учёт
     * возраста начинается заново; игра этот метод не вызывает.
     */
    public void setAgingPeriod(long ticks) {
        if (ticks <= 0) throw new IllegalArgumentException("Aging period must be positive");
        agingPeriod = ticks;
        aging.clear();
    }

    /** Период старения в тиках: игровой день, в тестах может быть короче ({@link #setAgingPeriod}). */
    public long agingPeriod() { return agingPeriod; }

    /** Ждущие запросы поселения: ID → тик, с которого запрос не закрыт полностью (только память сессии). */
    public SortedMap<String, Long> waiting(VillageId village) {
        var own = aging.get(village);
        return own == null ? Collections.emptySortedMap() : own.waiting();
    }

    private RequestAging aging(VillageId village) {
        return aging.computeIfAbsent(village, ignored -> new RequestAging(agingPeriod));
    }

    /**
     * После публикации: возраст запросов по итогу плана (закрытые складом забываются) и сиротские резервы
     * ремесленников — резерв {@code task:craft:<id>}, заказа которого нет на доске дольше двух интервалов пересчёта и
     * который не держит живой ремесленник, снимается.
     */
    private void afterPublish(ServerSession session, Village village, ReservationLedger ledger, RequestPlanner.Plan plan, long now) {
        aging(village.id()).update(plan, now);
        for (var owner : CraftingWork.releaseOrphans(ledger, session.citizens().orders().orders(village.id(), CRAFTING), now)) {
            ModConstants.LOGGER.info("[AUL Colonies] Village {}: released orphaned crafting reservation {}", village.id().value(), owner);
        }
    }

    /** Нехватка открытой стройки как запросы расхода; владелец — задача стройки {@code task:build:<id>}. */
    private static List<Request> construction(ServerSession session, VillageEconomy economy, Village village, PriorityTable priorities) {
        var sites = session.citizens().constructions().open(village.id());
        var result = new ArrayList<Request>();
        for (var material : economy.construction(village.id())) {
            var own = sites.stream().filter(site -> material.id().equals(site.requestId(material.itemId()))).findFirst();
            result.add(NeedPolicy.request(material, own.map(BuildSite::owner).orElse(material.toNeed().owner()), priorities));
        }
        return result;
    }
}
