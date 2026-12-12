package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.citizen.WorkforcePlanner;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.world.level.Level;
import net.aulcolonies.village.VillageState;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.UUID;

/**
 * Назначает роли жителям загруженных поселений по спросу ({@link WorkforcePlanner}) и держит над ними цветной
 * переводимый тег.
 */
public final class CitizenController {
    private static final int SCAN_INTERVAL_TICKS = 40;
    private static final int MAX_RESIDENTS = 256;
    private static final int LABEL_REFRESH_TICKS = 20;
    /** Как часто ищутся работники деревни вне её территории без работы в учёте ({@link #adoptAway}). */
    private static final int ADOPT_AWAY_TICKS = 400;
    private final AulConfig config;
    private final VillageManager villages;
    private final WarehouseJournal warehouses;
    private final SequencedMap<UUID, Worker> workers = new LinkedHashMap<>();
    /** Загруженные теги ролей: имя жителя могут сменить вне поселения, где нет периодического обхода. */
    private final Map<UUID, ResourceKey<Level>> labels = new LinkedHashMap<>();
    private final ConstructionSites constructions;
    /** Заказы работ поселений: публикует план запросов (docs/ECONOMY_PLAN.md), читают работники. */
    private final net.aulcolonies.economy.WorkOrderBoard orders = new net.aulcolonies.economy.WorkOrderBoard();
    /** Поселения, которым план развития нашёл нехватку кроватей (последняя проверка); только память сессии. */
    private final Set<VillageId> housingNeeded = new HashSet<>();
    /** Поселения, где правило кормления видит, кого и чем кормить (последний пересчёт плана запросов); только память сессии. */
    private final Map<VillageId, Integer> feedingNeeded = new HashMap<>();
    /** Есть тёмные места и факелы для них (план запросов, освещение): спрос на стражника. */
    private final Set<VillageId> lightingNeeded = new HashSet<>();
    /** Поселению без колокола у центра есть что вешать (колокол на складе или у строителя): спрос на строителя. */
    private final Set<VillageId> bellNeeded = new HashSet<>();
    /** В зоне разведки есть неосмотренные загруженные чанки (J4): спрос на разведчика. */
    private final Set<VillageId> scoutNeeded = new HashSet<>();
    /** Есть сделка с соседней деревней (P9): спрос на торговца. */
    private final Set<VillageId> tradeNeeded = new HashSet<>();
    /** Тик последнего переназначения по поселениям — защита от дёрганья ролей; только память сессии. */
    private final Map<VillageId, Long> lastReassign = new HashMap<>();
    private long tick;

    public CitizenController(AulConfig config, VillageManager villages, WarehouseJournal warehouses) {
        this(config, villages, warehouses, new net.aulcolonies.construction.ConstructionJournal());
    }

    public CitizenController(AulConfig config, VillageManager villages, WarehouseJournal warehouses,
                             net.aulcolonies.construction.ConstructionJournal journal) {
        this.config = config;
        this.villages = villages;
        this.warehouses = warehouses;
        this.constructions = new ConstructionSites(journal);
    }

    public int workers() { return workers.size(); }

    /** Стройки поселений, заданные оператором; задания открытых строек сохраняются (схема 5). */
    public ConstructionSites constructions() { return constructions; }

    /** Доска заказов работ сессии (только память, пересчитывается планом запросов). */
    public net.aulcolonies.economy.WorkOrderBoard orders() { return orders; }

    public void labelLoaded(ServerLevel level, Display.TextDisplay display) {
        if (display.getTags().contains(CitizenRoles.DISPLAY_MARKER)) labels.put(display.getUUID(), level.dimension());
    }

    public void labelUnloaded(Display.TextDisplay display) {
        labels.remove(display.getUUID());
    }

    /** Жители на сходе (B5, {@link VillageAssembly}): их работа не тикает, но остаётся в учёте; только память сессии. */
    private final Set<UUID> assembled = new HashSet<>();

    /** Житель занят срочным шагом работы ({@link CitizenJob#urgent}); жителя без работы в учёте срочное не держит. */
    boolean urgent(UUID citizen) {
        var worker = workers.get(citizen);
        return worker != null && worker.job.urgent();
    }

    /** Житель пришёл на сход: работа ставится на паузу. */
    void assemble(UUID citizen) { assembled.add(citizen); }

    /** Сход закончился для жителя: работа продолжается со следующего тика бюджета. */
    void dismiss(UUID citizen) { assembled.remove(citizen); }

    /** Текущий этап работы жителя для диагностики; пусто, если работа не зарегистрирована. */
    public Optional<String> jobStage(UUID citizen) {
        var worker = workers.get(citizen);
        return worker == null ? Optional.empty() : Optional.of(assembled.contains(citizen) ? "ASSEMBLY (" + worker.job.stage() + ")" : worker.job.stage());
    }

    public boolean enabled() { return config.general().enabled() && config.citizens().aiEnabled(); }

    /** План развития сообщает, не хватает ли поселению кроватей: это спрос на строителя до следующей проверки. */
    public void housingNeeded(VillageId village, boolean needed) {
        if (needed) housingNeeded.add(village);
        else housingNeeded.remove(village);
    }

    private final Set<VillageId> mineNeeded = new HashSet<>();

    void mineNeeded(VillageId village, boolean needed) {
        if (needed) mineNeeded.add(village);
        else mineNeeded.remove(village);
    }

    private final Set<VillageId> healerNeeded = new HashSet<>();
    /** M8: у деревни есть конюшня — нужен животновод. */
    private final Set<VillageId> herderNeeded = new HashSet<>();

    void herderNeeded(VillageId village, boolean needed) {
        if (needed) herderNeeded.add(village);
        else herderNeeded.remove(village);
    }
    private final Set<VillageId> keeperNeeded = new HashSet<>();

    void keeperNeeded(VillageId village, boolean needed) {
        if (needed) keeperNeeded.add(village);
        else keeperNeeded.remove(village);
    }

    void healerNeeded(VillageId village, boolean needed) {
        if (needed) healerNeeded.add(village);
        else healerNeeded.remove(village);
    }

    private final Set<VillageId> alchemistNeeded = new HashSet<>();

    /** План запросов сообщает, может ли алхимик (M6) сейчас варить или ставить стойку: спрос на него. */
    void alchemistNeeded(VillageId village, boolean needed) {
        if (needed) alchemistNeeded.add(village);
        else alchemistNeeded.remove(village);
    }

    /** Алхимик деревни посреди варки или установки стойки: роль не снимается, пока стойка не разгружена. */
    private boolean alchemistBusy(VillageId village) {
        return workers.values().stream().anyMatch(worker -> worker.village().equals(village)
                && worker.job() instanceof AlchemistWork job && job.busy());
    }

    /** Порядок UUID не зависит от порядка загрузки чанков. Первая лесозаготовка остаётся свободной. */
    private void assignWorkplaces(VillageId id, List<Villager> residents) {
        var places = orders.managed(id) ? workplaces.getOrDefault(id, Workplaces.INITIAL) : Workplaces.INITIAL;
        int farmer = 0;
        int logger = 0;
        int quarryman = 0;
        for (var v : residents.stream().sorted(java.util.Comparator.comparing(Villager::getUUID)).toList()) {
            var worker = workers.get(v.getUUID());
            if (worker == null || !worker.village.equals(id)) continue;
            if (worker.job instanceof FarmerWork job) {
                job.field(farmer < places.fields().size() ? places.fields().get(farmer) : null);
                farmer++;
            } else if (worker.job instanceof LumberjackWork job) {
                int mill = (logger - 1) / 2;
                job.mill(logger > 0 && mill < places.mills().size() ? places.mills().get(mill) : null);
                logger++;
            } else if (worker.job instanceof QuarryWork job) {
                // R10: каменотёс по порядку UUID получает карьер с тем же номером в порядке открытия.
                job.place(quarryman++);
            }
        }
    }

    private final Map<VillageId, Integer> furnaces = new HashMap<>();

    void furnaces(VillageId id, int count) { furnaces.put(id, count); }

    int smelterQuota(int adults) { return worker(config.citizens().smeltersPerVillage(), adults); }

    private final Map<VillageId, Workplaces> workplaces = new HashMap<>();

    boolean updateWorkplaces(VillageId village, Workplaces capacity, int adults) {
        workplaces.put(village, capacity);
        int quota = WorkforcePlanner.quota(config.citizens().lumberjacksPerVillage(), adults, WorkforcePlanner.ADULTS_PER_GATHERER);
        return orders.managed(village) && Math.min(quota, gatherers(village, Profession.LUMBERJACK)) > capacity.lumberjacks();
    }

    /**
     * Нужен ли ещё один карьер (R10): в управляемом поселении заказов каменотёса больше, чем на имеющиеся карьеры, квота
     * от населения позволяет ещё одного работника и все карьеры заняты — каменотёсов не меньше, чем карьеров. Первый
     * карьер выбирает сам каменотёс, поэтому без карьеров ответ — нет.
     */
    boolean quarryNeeded(VillageId village, Workplaces capacity, int adults, int quarrymen) {
        int quarries = capacity.quarries().size();
        if (!orders.managed(village) || quarries == 0 || quarrymen < quarries) return false;
        return Math.min(worker(config.citizens().quarrymenPerVillage(), adults), gatherers(village, Profession.QUARRYMAN)) > quarries;
    }

    /** Поселения, где по решению плана развития достаточно кроватей. */
    private final Set<VillageId> housed = new HashSet<>();

    public void housed(VillageId village, boolean value) {
        if (value) housed.add(village);
        else housed.remove(village);
    }

    /** Кроватей хватает по последнему решению плана развития; до первого решения — {@code false}. */
    public boolean housed(VillageId village) { return housed.contains(village); }

    /**
     * План запросов сообщает, есть ли работа курьеру: правило кормления видит, кого кормить, и еда для этого есть в
     * свободном остатке склада. Это спрос на курьера до следующего пересчёта.
     */
    public void feedingNeeded(VillageId village, boolean needed) {
        feedingNeeded(village, needed ? 1 : 0);
    }

    /** План запросов сообщает, есть ли сделка с соседней деревней — нужен ли торговец (P9). */
    public void tradeNeeded(VillageId village, boolean needed) {
        if (needed) tradeNeeded.add(village);
        else tradeNeeded.remove(village);
    }

    /** План запросов сообщает, есть ли работа разведчику (J4): неосмотренные загруженные чанки вокруг поселения. */
    void scoutNeeded(VillageId village, boolean needed) {
        if (needed) scoutNeeded.add(village);
        else scoutNeeded.remove(village);
    }

    /** План запросов сообщает, есть ли что вешать у центра без колокола: колокол на складе или в руках строителя. */
    public void bellNeeded(VillageId village, boolean needed) {
        if (needed) bellNeeded.add(village);
        else bellNeeded.remove(village);
    }

    /** План запросов сообщает, нужен ли стражник: тёмные места на территории и факелы на складе или в руках. */
    public void lightingNeeded(VillageId village, boolean needed) {
        if (needed) lightingNeeded.add(village);
        else lightingNeeded.remove(village);
    }

    /** Оружие ближнего боя поселения на складе и в руках воинов (M3, план запросов): верх спроса на воинов. */
    private final Map<VillageId, Long> weapons = new HashMap<>();
    /** Поселения со взрывными зельями мага на складе или в руках мага (M7, план запросов): нужен маг. */
    private final Set<VillageId> mageNeeded = new HashSet<>();

    /** План запросов сообщает, есть ли у поселения взрывные зелья мага: на складе или в руках мага (M7). */
    void mageNeeded(VillageId village, boolean needed) {
        if (needed) mageNeeded.add(village);
        else mageNeeded.remove(village);
    }

    /** Поселения с рейдом у центра на последнем обходе (M3): спрос на воинов растёт. */
    private final Set<VillageId> raided = new HashSet<>();

    /** План запросов сообщает, сколько оружия ближнего боя у поселения: на складе и в руках воинов (M3). */
    public void weapons(VillageId village, long count) {
        if (count < 0) throw new IllegalArgumentException("Negative weapons");
        if (count > 0) weapons.put(village, count);
        else weapons.remove(village);
    }

    /** Луки поселения на складе и в руках лучников (M5, план запросов): верх спроса на лучников. */
    private final Map<VillageId, Long> bows = new HashMap<>();

    /** План запросов сообщает, сколько луков у поселения: на складе и в руках лучников (M5). */
    public void bows(VillageId village, long count) {
        if (count < 0) throw new IllegalArgumentException("Negative bows");
        if (count > 0) bows.put(village, count);
        else bows.remove(village);
    }

    /** Число поездок кормления (R3): столько курьеров нужно поселению, но не больше квоты. */
    public void feedingNeeded(VillageId village, int batches) {
        if (batches < 0) throw new IllegalArgumentException("Negative feeding batches");
        if (batches > 0) feedingNeeded.put(village, batches);
        else feedingNeeded.remove(village);
    }

    /**
     * Спрос рабочей силы поселения в порядке важности: строитель → ремесленник → курьер → плавильщик → лесоруб → фермер →
     * каменотёс → пастух (обоснование — docs/PROFESSIONS.md, «Назначение ролей по спросу»); воин (M3) идёт сразу за стражником:
     * по числу взрослых и рейду, но не больше оружия ближнего боя у поселения ({@link WorkforcePlanner#warriors}); лучник (M5) — за воином,
     * так же, но не больше луков ({@link WorkforcePlanner#archers}); за ним маг (M7) — один, пока есть взрывные зелья. Строитель нужен, когда у поселения
     * открыта стройка или план развития нашёл нехватку кроватей. Ремесленники — по числу заказов изготовления на доске.
     * Курьер — кормление, доставка со склада к стройке и сбор груза. Плавильщик (A27) и пастух (A29) —
     * когда на доске есть заказы их профессии. Каменотёсы (A28, R10) — по объёму заказов карьера, как лесорубы, но не
     * больше числа карьеров (одно место без карьера: его выбирает сам каменотёс). Шахтёр (J3) — работа у именного знамени
     * или заказы угля и сырого железа на доске, не больше {@code minersPerVillage}. В управляемом поселении ({@link net.aulcolonies.economy.WorkOrderSource#managed})
     * лесорубы и фермеры — по объёму заказов своей профессии: без заказов спроса нет, и работник становится резервом для
     * других профессий. В неуправляемом поселении лесорубы и фермеры, как раньше, равны квотам. Одна строка — одна
     * профессия; верх каждой — квота от населения (R2, {@link WorkforcePlanner#quota}): лесорубы и фермеры — один на
     * {@link WorkforcePlanner#ADULTS_PER_GATHERER} взрослых, остальные — один на {@link WorkforcePlanner#ADULTS_PER_WORKER},
     * но не больше квоты конфигурации. {@code adults} — жители, годные к работе.
     */
    List<WorkforcePlanner.Demand> demand(VillageId village, int adults) {
        var quotas = config.citizens();
        boolean managed = orders.managed(village);
        var open = constructions.open(village);
        int pickups = constructions.economy() == null ? 0 : constructions.economy().pickups(village).size();
        // R4/R5: каждой открытой стройке — по строителю на каждые сто оставшихся шагов; нужде в доме без стройки — один.
        int builders = !open.isEmpty() ? open.stream().mapToInt(BuildSite::buildersWanted).sum()
                : housingNeeded.contains(village) || bellNeeded.contains(village) ? 1 : 0;
        int lumberjacks = WorkforcePlanner.quota(quotas.lumberjacksPerVillage(), adults, WorkforcePlanner.ADULTS_PER_GATHERER);
        int farmers = WorkforcePlanner.quota(quotas.farmersPerVillage(), adults, WorkforcePlanner.ADULTS_PER_GATHERER);
        var capacity = managed ? workplaces.getOrDefault(village, Workplaces.INITIAL) : Workplaces.INITIAL;
        if (managed) {
            farmers = Math.min(farmers, capacity.farmers());
            lumberjacks = Math.min(lumberjacks, capacity.lumberjacks());
        }
        // R10: каменотёсы — по объёму заказов карьера, но не больше мест (по одному на карьер) и квоты.
        int quarrymen = Math.min(worker(quotas.quarrymenPerVillage(), adults), capacity.quarrymen());
        return List.of(new WorkforcePlanner.Demand(Profession.BUILDER, builders, worker(quotas.buildersPerVillage(), adults)),
                new WorkforcePlanner.Demand(Profession.CRAFTER, WorkforcePlanner.crafters(orders.orders(village, Profession.CRAFTER).size()),
                        worker(quotas.craftersPerVillage(), adults)),
                new WorkforcePlanner.Demand(Profession.COURIER, feedingNeeded.getOrDefault(village, 0) + pickups
                        + (int) open.stream().filter(site -> site.freight.needed()).count(), worker(quotas.couriersPerVillage(), adults)),
                new WorkforcePlanner.Demand(Profession.HEALER, healerNeeded.contains(village) ? 1 : 0, 1),
                new WorkforcePlanner.Demand(Profession.ALCHEMIST, alchemistNeeded.contains(village) || alchemistBusy(village) ? 1 : 0, 1),
                new WorkforcePlanner.Demand(Profession.KEEPER, keeperNeeded.contains(village) ? 1 : 0, 1),
                new WorkforcePlanner.Demand(Profession.GUARD, lightingNeeded.contains(village) ? 1 : 0, worker(quotas.guardsPerVillage(), adults)),
                new WorkforcePlanner.Demand(Profession.WARRIOR, WorkforcePlanner.warriors(adults, raided.contains(village),
                        weapons.getOrDefault(village, 0L)), worker(quotas.warriorsPerVillage(), adults)),
                new WorkforcePlanner.Demand(Profession.ARCHER, WorkforcePlanner.archers(adults, raided.contains(village),
                        bows.getOrDefault(village, 0L)), worker(quotas.archersPerVillage(), adults)),
                // M7: один маг, пока у поселения есть его взрывные зелья.
                new WorkforcePlanner.Demand(Profession.MAGE, mageNeeded.contains(village) ? 1 : 0, 1),
                new WorkforcePlanner.Demand(Profession.MERCHANT, tradeNeeded.contains(village) ? 1 : 0, worker(quotas.merchantsPerVillage(), adults)),
                new WorkforcePlanner.Demand(Profession.SMELTER, orders.orders(village, Profession.SMELTER).size(),
                        Math.min(furnaces.getOrDefault(village, 1), smelterQuota(adults))),
                new WorkforcePlanner.Demand(Profession.LUMBERJACK, managed ? gatherers(village, Profession.LUMBERJACK) : lumberjacks,
                        lumberjacks),
                new WorkforcePlanner.Demand(Profession.FARMER, managed ? gatherers(village, Profession.FARMER) : farmers, farmers),
                new WorkforcePlanner.Demand(Profession.QUARRYMAN, gatherers(village, Profession.QUARRYMAN), quarrymen),
                // J3: шахтёр — работа у именного знамени или заказы угля и сырого железа; одна шахта — не больше одного.
                new WorkforcePlanner.Demand(Profession.MINER, mineNeeded.contains(village)
                        || !orders.orders(village, Profession.MINER).isEmpty() ? 1 : 0, worker(quotas.minersPerVillage(), adults)),
                new WorkforcePlanner.Demand(Profession.HERDER, herderNeeded.contains(village) ? 1 : 0, 1),
                new WorkforcePlanner.Demand(Profession.SHEPHERD, orders.orders(village, Profession.SHEPHERD).isEmpty() ? 0 : 1,
                        worker(quotas.shepherdsPerVillage(), adults)),
                // J4: разведчик — последним, один на поселение, пока вокруг есть неосмотренная загруженная местность.
                new WorkforcePlanner.Demand(Profession.SCOUT, scoutNeeded.contains(village) ? 1 : 0, 1));
    }

    /** Квота профессии, кроме лесорубов и фермеров, с учётом населения. */
    private static int worker(int configured, int adults) {
        return WorkforcePlanner.quota(configured, adults, WorkforcePlanner.ADULTS_PER_WORKER);
    }

    /** Спрос лесорубов или фермеров по объёму заказов профессии на доске. */
    private int gatherers(VillageId village, Profession profession) {
        return WorkforcePlanner.gatherers(WorkforcePlanner.volume(orders.orders(village, profession).stream()
                .mapToLong(net.aulcolonies.economy.WorkOrder::count)));
    }

    public void tick(MinecraftServer server) {
        if (!enabled()) return;
        tickWorkers(server);
        ++tick;
        if (tick % LABEL_REFRESH_TICKS == 0) refreshLabels(server);
        if (tick % ADOPT_AWAY_TICKS == 0) {
            for (var village : villages.villages()) {
                if (village.state() != VillageState.ACTIVE) continue;
                var level = level(server, village);
                if (level != null && centerLoaded(level, village)) adoptAway(level, village);
            }
        }
        if (tick % SCAN_INTERVAL_TICKS != 0) return;
        int extraTicks = (config.citizens().childGrowthMultiplier() - 1) * SCAN_INTERVAL_TICKS;
        Set<UUID> grown = extraTicks > 0 ? new HashSet<>() : Set.of();
        for (var village : villages.villages()) {
            if (village.state() != VillageState.ACTIVE) continue;
            var level = level(server, village);
            if (level == null || !centerLoaded(level, village)) continue;
            if (extraTicks > 0) {
                // На пересечении территорий ребёнок получает прибавку только один раз за обход.
                for (var child : territory(level, village, v -> v.getAge() < 0 && level.isPositionEntityTicking(v.blockPosition()))) {
                    if (grown.add(child.getUUID())) child.setAge(Math.min(0, child.getAge() + extraTicks));
                }
            }
            scan(level, village);
        }
    }

    private void scan(ServerLevel level, Village village) {
        claim(level, village);
        var center = village.center();
        if (level.isRaided(new net.minecraft.core.BlockPos(center.x(), center.y(), center.z()))) raided.add(village.id());
        else raided.remove(village.id());
        var residents = residents(level, village);
        var byId = new HashMap<UUID, Villager>();
        var citizens = new ArrayList<WorkforcePlanner.Citizen>();
        for (var villager : residents) {
            var role = CitizenRoles.get(villager);
            if (role.isEmpty()) {
                CitizenRoles.set(villager, Profession.UNASSIGNED);
                role = Optional.of(Profession.UNASSIGNED);
            }
            byId.put(villager.getUUID(), villager);
            // Ванильный фермер первым получает роль фермера; nitwit и уходящий переселенец (R9, P11) новой роли не получают.
            citizens.add(new WorkforcePlanner.Citizen(villager.getUUID(), role.get(), CitizenRoles.pinned(villager),
                    !isNitwit(villager) && !VillageMigration.migrating(villager),
                    isVanillaFarmer(villager) ? Profession.FARMER : null));
        }
        int adults = (int) citizens.stream().filter(WorkforcePlanner.Citizen::eligible).count();
        var plan = WorkforcePlanner.plan(new WorkforcePlanner.Input(citizens, demand(village.id(), adults), tick,
                lastReassign.getOrDefault(village.id(), WorkforcePlanner.NEVER), WorkforcePlanner.REASSIGN_INTERVAL_TICKS));
        for (var assignment : plan.assignments()) {
            var villager = byId.get(assignment.citizen());
            // Работнику в памяти сдачу груза отмечает tickWorkers по его прежней работе. Житель без работы в памяти (после
            // рестарта или выгрузки) мог нести груз роли, которой работал раньше: его сдача отмечается здесь. Если сдача
            // уже идёт, нынешняя роль работать не начинала, и её груза у жителя нет.
            if (assignment.reason() == WorkforcePlanner.Reason.REASSIGN && !workers.containsKey(villager.getUUID())
                    && RoleHandover.pending(villager).isEmpty()) {
                RoleHandover.begin(villager, assignment.from());
            }
            CitizenRoles.set(villager, assignment.to());
            if (assignment.reason() == WorkforcePlanner.Reason.REASSIGN) {
                ModConstants.LOGGER.info("[AUL Colonies] Village {}: citizen {} reassigned {} -> {}", village.id().value(),
                        assignment.citizen(), assignment.from().id(), assignment.to().id());
            }
        }
        if (plan.reassigned()) lastReassign.put(village.id(), tick);
        // G16: цвет фракции закрепляется до того, как теги жителей его покажут.
        VillageFactions.ensure(level.getServer(), villages, village);
        for (var villager : residents) {
            updateDisplay(level, villager);
            if (!workers.containsKey(villager.getUUID())) start(level.dimension(), village.id(), villager);
        }
        assignWorkplaces(village.id(), residents);
        removeOrphanDisplays(level, village);
    }

    /**
     * Работники обновляются каждый тик, но не больше citizens.maxUpdatesPerTick за тик. Смена роли (планировщиком или
     * командой) бросает прежнюю работу; если житель несёт её груз, сначала идёт общий шаг сдачи ({@link RoleHandover}),
     * и только потом — работа новой роли.
     */
    private void tickWorkers(MinecraftServer server) {
        int budget = Math.min(config.citizens().maxUpdatesPerTick(), workers.size());
        for (int update = 0; update < budget; update++) {
            var entry = workers.pollFirstEntry();
            var worker = entry.getValue();
            var level = server.getLevel(worker.dimension);
            var entity = level == null ? null : level.getEntity(entry.getKey());
            var village = villages.find(worker.village).orElse(null);
            if (!(entity instanceof Villager villager) || !villager.isAlive() || village == null
                    || village.state() != VillageState.ACTIVE) {
                if (entity instanceof Villager villager) worker.job.release(villager);
                continue;
            }
            // Работа привязана к деревне, где её начали. Житель сменил домашнюю деревню (переселение, основание P11) —
            // работа начинается заново под новой.
            var home = CitizenRoles.home(villager).orElse(worker.village);
            boolean changed = CitizenRoles.get(villager).orElse(Profession.UNASSIGNED) != worker.profession;
            if (changed || !home.equals(worker.village)) {
                worker.job.release(villager);
                // Груз отмечается только у настоящей прежней работы: роль, сменённая посреди сдачи, работать не начинала.
                if (changed && !(worker.job instanceof RoleHandover)) RoleHandover.begin(villager, worker.profession);
                start(worker.dimension, home, villager);
                continue;
            }
            // B5: житель на сходе — работа стоит с тем же шагом и продолжится после схода.
            if (assembled.contains(entry.getKey())) {
                worker.job.hold(level, villager);
                workers.putLast(entry.getKey(), worker);
                continue;
            }
            worker.job.tick(level, villager, village, warehouses);
            // Груз сдан: начинается работа новой роли.
            if (worker.job instanceof RoleHandover handover && handover.finished()
                    || worker.job instanceof CourierWork courier && courier.collected()) start(worker.dimension, worker.village, villager);
            else workers.putLast(entry.getKey(), worker);
        }
    }

    /**
     * Работа жителя по его текущей роли. Пока он несёт груз прежней роли ({@link RoleHandover#pending}), работа — сдача
     * этого груза. У роли без работы житель в учёт не попадает.
     */
    private void start(ResourceKey<Level> dimension, VillageId village, Villager villager) {
        var role = CitizenRoles.get(villager).orElse(Profession.UNASSIGNED);
        var pending = RoleHandover.pending(villager);
        var job = pending.isEmpty() ? CitizenJob.create(role, constructions, orders) : Optional.<CitizenJob>of(new RoleHandover(pending));
        job.ifPresent(next -> workers.putLast(villager.getUUID(), new Worker(dimension, village, role, next)));
    }

    /**
     * Житель вне всех обходов — переселенец P11 в пути после рестарта или выгрузки: его работа начинается под домашней
     * деревней, если её ещё нет в учёте.
     */
    void adopt(ServerLevel level, Villager villager) {
        if (workers.containsKey(villager.getUUID())) return;
        var home = CitizenRoles.home(villager).flatMap(villages::find).filter(village -> village.state() == VillageState.ACTIVE);
        home.ifPresent(village -> start(level.dimension(), village.id(), villager));
    }

    /**
     * Работники деревни вне её территории без работы в учёте — после рестарта или выгрузки (строитель на дороге к соседу,
     * переселенец P11 в пути): обход территории их не видит, поэтому работа по роли начинается здесь. Берутся только
     * жители с тегом этой деревни и ролью с работой (или с несданным грузом прежней роли) в пределах дальности дорог
     * ({@link VillageRoads#REACH}) от края территории.
     */
    private void adoptAway(ServerLevel level, Village village) {
        var center = village.center();
        long reach = (long) village.radius() + VillageRoads.REACH;
        var box = new AABB(center.x() - reach, center.y() - 64, center.z() - reach, center.x() + reach + 1, center.y() + 64, center.z() + reach + 1);
        for (var villager : level.getEntitiesOfClass(Villager.class, box, villager -> villager.isAlive() && !villager.isBaby()
                && !workers.containsKey(villager.getUUID()) && !inside(village, villager.getBlockX(), villager.getBlockZ())
                && CitizenRoles.home(villager).filter(village.id()::equals).isPresent())) {
            var role = CitizenRoles.get(villager).orElse(Profession.UNASSIGNED);
            if (role == Profession.UNASSIGNED && RoleHandover.pending(villager).isEmpty()) continue;
            start(level.dimension(), village.id(), villager);
        }
    }

    /**
     * Домашняя деревня жителям территории: тем, у кого её ещё нет, и тем, чья деревня в этом реестре заброшена
     * (несостоявшееся основание P11). Тег деревни, которой в этом реестре нет, не переписывается: из реестра деревни не
     * удаляются, а два реестра в одном мире (сессии Game Tests) иначе перетягивали бы жителя друг у друга без конца.
     */
    private void claim(ServerLevel level, Village village) {
        for (var villager : inTerritory(level, village)) {
            var home = CitizenRoles.home(villager);
            if (home.isPresent() && home.get().equals(village.id())) continue;
            if (home.isPresent() && villages.find(home.get()).map(other -> other.state() != VillageState.ABANDONED).orElse(true)) continue;
            CitizenRoles.setHome(villager, village.id());
        }
    }

    private void refreshLabels(MinecraftServer server) {
        for (var entry : List.copyOf(labels.entrySet())) {
            var level = server.getLevel(entry.getValue());
            var entity = level == null ? null : level.getEntity(entry.getKey());
            if (entity == null || entity.isRemoved()) labels.remove(entry.getKey());
            else if (entity.getVehicle() instanceof Villager villager) updateDisplay(level, villager);
        }
    }

    private record Worker(ResourceKey<Level> dimension, VillageId village, Profession profession, CitizenJob job) {}

    /**
     * Взрослые живые жители этой деревни внутри её территории: без тега домашней деревни или с тегом этой деревни
     * ({@link CitizenRoles#belongs}). Житель другой деревни, проходящий через территорию, сюда не попадает.
     */
    public static List<Villager> residents(ServerLevel level, Village village) {
        return territory(level, village, villager -> !villager.isBaby() && CitizenRoles.belongs(villager, village.id()));
    }

    /** Все взрослые живые жители внутри территории, чьи бы они ни были. */
    private static List<Villager> inTerritory(ServerLevel level, Village village) {
        return territory(level, village, villager -> !villager.isBaby());
    }

    private static List<Villager> territory(ServerLevel level, Village village, java.util.function.Predicate<Villager> filter) {
        var center = village.center();
        int radius = village.radius();
        var result = new ArrayList<Villager>();
        level.getEntities(EntityTypeTest.forClass(Villager.class),
                new AABB(center.x() - radius, center.y() - 24, center.z() - radius, center.x() + radius + 1, center.y() + 24, center.z() + radius + 1),
                villager -> villager.isAlive() && inside(village, villager.getBlockX(), villager.getBlockZ())
                        && filter.test(villager),
                result, MAX_RESIDENTS);
        return result;
    }

    public static boolean inside(Village village, int x, int z) {
        long dx = (long) village.center().x() - x;
        long dz = (long) village.center().z() - z;
        return dx * dx + dz * dz <= (long) village.radius() * village.radius();
    }

    /**
     * Одна текстовая сущность-пассажир; имя жителя не трогаем. Клиент не рисует имя сущности-«транспорта»
     * (LivingEntityRenderer#shouldShowName проверяет isVehicle), поэтому копия имени показывается строкой над ролью.
     */
    public static void updateDisplay(ServerLevel level, Villager villager) {
        var role = CitizenRoles.get(villager);
        Display.TextDisplay display = null;
        for (var passenger : List.copyOf(villager.getPassengers())) {
            if (passenger instanceof Display.TextDisplay text && text.getTags().contains(CitizenRoles.DISPLAY_MARKER)) {
                if (display == null && role.isPresent()) display = text;
                else text.discard();
            }
        }
        if (role.isEmpty()) return;
        var profession = role.get();
        var tags = villager.getTags();
        // M4: у бойца в строке роли — уровень брони («[Воин · железо]»).
        var gear = CitizenCombat.style(profession).isPresent() ? CombatGear.label(villager).orElse(null) : null;
        Component label = label(profession, villager.getCustomName(), tags.contains(VillageGovernance.MAYOR_TAG),
                tags.contains(VillageStates.RAIS_TAG), gear);
        // G16: последняя строка — имя фракции домашнего поселения её цветом.
        var faction = VillageFactions.tag(level.getServer(), villager);
        if (faction.isPresent()) label = Component.empty().append(label).append("\n").append(faction.get());
        if (display == null) {
            if (!villager.getPassengers().isEmpty()) return;
            display = new Display.TextDisplay(EntityType.TEXT_DISPLAY, level);
            display.addTag(CitizenRoles.DISPLAY_MARKER);
            display.setBillboardConstraints(Display.BillboardConstraints.CENTER);
            display.setTransformation(new com.mojang.math.Transformation(new org.joml.Vector3f(0, 0.35f, 0), null, null, null));
            display.setPos(villager.getX(), villager.getY() + villager.getBbHeight(), villager.getZ());
            if (!level.addFreshEntity(display)) return;
            if (!display.startRiding(villager, true, true)) { display.discard(); return; }
        }
        if (!label.equals(display.getText())) display.setText(label);
    }

    /** Текст тега с должностью: под ролью строка «[Мэр]» (G1), если житель — мэр поселения. */
    public static Component label(Profession profession, Component customName, boolean mayor) {
        return label(profession, customName, mayor, false);
    }

    /** Текст тега с должностью: раис государства (G15) — строка «[Раис]» вместо «[Мэр]». */
    public static Component label(Profession profession, Component customName, boolean mayor, boolean rais) {
        return label(profession, customName, mayor, rais, null);
    }

    /** Текст тега с должностью и уровнем снаряжения бойца (M4) в строке роли; {@code gear == null} — без уровня. */
    public static Component label(Profession profession, Component customName, boolean mayor, boolean rais, Component gear) {
        Component role = gear == null ? roleLabel(profession) : roleLabel(profession, gear);
        Component base = customName == null ? role : Component.empty().append(customName.copy()).append("\n").append(role);
        if (!mayor && !rais) return base;
        Component office = Component.literal("[").append(rais
                        ? Component.translatableWithFallback("office.aul_colonies.rais", "Rais")
                        : Component.translatableWithFallback("office.aul_colonies.mayor", "Mayor")).append("]")
                .withStyle(style -> style.withColor(rais ? 0xFFAA00 : 0xFFFF55));
        return Component.empty().append(base).append("\n").append(office);
    }

    /** Текст тега: необязательная копия имени из бирки и цветная переводимая роль. */
    public static Component label(Profession profession, Component customName) {
        Component role = roleLabel(profession);
        if (customName == null) return role;
        return Component.empty().append(customName.copy()).append("\n").append(role);
    }

    public static Component roleLabel(Profession profession) {
        return Component.literal("[")
                .append(Component.translatableWithFallback(profession.translationKey(), profession.englishName()))
                .append("]").withStyle(Style.EMPTY.withColor(TextColor.fromRgb(profession.color())));
    }

    /** Роль с уровнем снаряжения бойца (M4): «[Воин · железо]». */
    public static Component roleLabel(Profession profession, Component gear) {
        return Component.literal("[")
                .append(Component.translatableWithFallback(profession.translationKey(), profession.englishName()))
                .append(" · ").append(gear)
                .append("]").withStyle(Style.EMPTY.withColor(TextColor.fromRgb(profession.color())));
    }

    /** Тег, оставшийся без жителя (смерть, выгрузка с потерей связи), удаляется. */
    private static void removeOrphanDisplays(ServerLevel level, Village village) {
        var center = village.center();
        int radius = village.radius() + 8;
        var orphans = new ArrayList<Display.TextDisplay>();
        level.getEntities(EntityTypeTest.forClass(Display.TextDisplay.class),
                new AABB(center.x() - radius, center.y() - 32, center.z() - radius, center.x() + radius + 1, center.y() + 32, center.z() + radius + 1),
                display -> display.getTags().contains(CitizenRoles.DISPLAY_MARKER) && !(display.getVehicle() instanceof Villager),
                orphans, 1024);
        orphans.forEach(Display.TextDisplay::discard);
    }

    private static boolean isVanillaFarmer(Villager villager) {
        return villager.getVillagerData().profession().is(VillagerProfession.FARMER);
    }

    static boolean isNitwit(Villager villager) {
        return villager.getVillagerData().profession().is(VillagerProfession.NITWIT);
    }

    static ServerLevel level(MinecraftServer server, Village village) {
        return server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(village.center().dimension())));
    }

    static boolean centerLoaded(ServerLevel level, Village village) {
        return level.getChunkSource().getChunkNow(Math.floorDiv(village.center().x(), 16), Math.floorDiv(village.center().z(), 16)) != null;
    }
}
