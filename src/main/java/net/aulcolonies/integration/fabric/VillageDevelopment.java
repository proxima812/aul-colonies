package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.HousingRule;
import net.aulcolonies.construction.PlotPlanner;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.governance.Council;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.ContainerRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.level.ChunkPos;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * План развития поселения в мире: раз в {@link #INTERVAL_TICKS} тиков применяет {@link HousingRule} к каждому активному
 * поселению и при решении {@code BUILD} выбирает участок ({@link VillagePlots}) и начинает стройку {@link #BLUEPRINT}.
 * Нужду в доме передаёт {@link CitizenController#housingNeeded} как спрос на строителя: строителя назначает планировщик
 * рабочей силы, стройка начинается на следующей проверке.
 * Читает только загруженные чанки и сущности; принудительной загрузки нет. Последнее решение хранится в памяти для
 * {@code /aul village plan}; сами решения не сохраняются — после рестарта они вычисляются заново.
 */
public final class VillageDevelopment {
    public static final int INTERVAL_TICKS = 1200;
    public static final String BLUEPRINT = "aul_colonies:small_cottage";
    /** Мастерская с печами (A31): строится, когда печи нет, а плану нужна плавка. */
    public static final String WORKSHOP = "aul_colonies:small_workshop";
    /** Малый склад (B1): каркасный склад с двускатной крышей; его заказывает план развития. */
    static final String WAREHOUSE = "aul_colonies:timber_warehouse";
    /**
     * Прежний малый склад-навес. Новые стройки его не заказывают, но метки и открытые стройки старых миров ссылаются на
     * него: такие склады достраиваются и чинятся по своему чертежу, а не перестраиваются в новый.
     */
    static final String LEGACY_WAREHOUSE = "aul_colonies:small_warehouse";
    private static final int WAREHOUSE_CHESTS = 4;

    /** Чертёж малого склада (новый или прежний, с подстановкой породы или без): его сундуки строитель регистрирует. */
    static boolean isWarehouse(String blueprint) {
        for (var base : new String[] {WAREHOUSE, LEGACY_WAREHOUSE}) {
            if (blueprint.equals(base) || blueprint.startsWith(base + ".wood.")) return true;
        }
        return false;
    }

    /** Последнее решение: игровой тик, вход правила, решение и пояснение (результат выбора участка или старта). */
    public record Plan(long gameTick, HousingRule.Input input, HousingRule.Decision decision, String detail) {}

    /** Решение о ратуше (B3) на одной проверке. */
    private enum Hall { NONE, LECTERN, BUILD }

    private final Map<VillageId, Plan> plans = new LinkedHashMap<>();
    /** Поселения, которым для ратуши не хватает только кафедры (B3): план запросов держит норму {@code need:town_hall}. */
    private final java.util.Set<VillageId> lecterns = new java.util.HashSet<>();
    private long ticks;

    public Optional<Plan> plan(VillageId village) { return Optional.ofNullable(plans.get(village)); }

    /** Решение плана словами: {@code /aul village plan} и книга планов ратуши (B4). */
    public static String label(HousingRule.Decision decision, boolean ru) {
        return switch (decision) {
            case BUILD -> ru ? "строить дом" : "build a house";
            case SITE_OPEN -> ru ? "ждать: стройка уже идёт" : "wait: construction in progress";
            case NO_BUILDER -> ru ? "ждать: нет жителя-строителя" : "wait: no builder";
            case UNLOADED -> ru ? "ждать: территория не загружена" : "wait: territory not loaded";
            case ENOUGH_BEDS -> ru ? "кроватей хватает" : "enough beds";
        };
    }

    /** На последней проверке ратуша была бы заказана, но на складе нет свободной кафедры. Только память сессии. */
    public boolean lecternWanted(VillageId village) { return lecterns.contains(village); }

    public void tick(MinecraftServer server, ServerSession session, VillageEconomy economy) {
        // Поиск пути дороги идёт порциями каждый тик (этап 7.2); решения плана — раз в интервал.
        session.citizens().constructions().roads().tick(server);
        if (++ticks % INTERVAL_TICKS != 0) return;
        if (!session.citizens().enabled() || !session.villages().writable() || !session.warehouses().writable()) return;
        for (var village : session.villages().villages()) {
            if (village.state() == VillageState.ACTIVE) evaluate(server, session, economy, village);
            else {
                session.citizens().housingNeeded(village.id(), false);
                lecterns.remove(village.id());
            }
        }
    }

    /** Одно применение правила к поселению; при {@code BUILD} пытается начать стройку. */
    public Plan evaluate(MinecraftServer server, ServerSession session, VillageEconomy economy, Village village) {
        var level = server.getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(village.center().dimension())));
        var constructions = session.citizens().constructions();
        boolean loaded = level != null && territoryLoaded(level, village);
        var residents = level == null ? java.util.List.<net.minecraft.world.entity.npc.villager.Villager>of() : CitizenController.residents(level, village);
        boolean builder = residents.stream().anyMatch(villager -> CitizenRoles.get(villager).orElse(null) == Profession.BUILDER);
        // Кровать занимает и ребёнок: ванильное размножение сразу отдаёт ему свободную кровать.
        int occupants = level == null ? 0 : occupants(level, village);
        int beds = loaded ? beds(level, village) : 0;
        // R5: стройка «открыта» для правила, только если ещё одну начинать не нужно — их уже предел или открытые стройки
        // дадут не меньше кроватей, чем не хватает.
        var open = level == null ? java.util.List.<ConstructionSites.Status>of() : constructions.statuses(level, village.id());
        int shortage = HousingRule.shortage(new HousingRule.Input(false, builder, loaded, occupants, beds));
        boolean siteOpen = !open.isEmpty() && (open.size() >= ConstructionSites.MAX_SITES_PER_VILLAGE || pendingBeds(server, open) >= shortage);
        var input = new HousingRule.Input(siteOpen, builder, loaded, occupants, beds);
        var decision = HousingRule.decide(input);
        session.citizens().housed(village.id(), decision == HousingRule.Decision.ENOUGH_BEDS);
        // Спрос на строителя держится, пока не хватает кроватей: и до стройки, и пока она идёт.
        // Мастерская (A31): печи нет, а плану понадобилась бы плавка; строится, когда кроватей хватает.
        boolean workshop = loaded && open.isEmpty() && economy.requests().workshopNeeded(village.id());
        int adults = (int) residents.stream().filter(v -> !CitizenController.isNitwit(v) && !VillageMigration.migrating(v)).count();
        var places = loaded ? Workplaces.survey(level, village) : Workplaces.INITIAL;
        boolean sawmill = loaded && session.citizens().updateWorkplaces(village.id(), places, adults) && open.isEmpty() && !workshop;
        // R10: заказов карьера больше, чем на имеющиеся карьеры, и все они заняты — открыть ещё один. Это метка в мире,
        // а не стройка: строитель не нужен.
        String quarry = loaded ? quarry(level, session, village, places, adults, residents) : "";
        // Ремонт (2026-12-09): кроватей хватает и стройки нет — повреждённый дом с меткой чинится раньше мастерской.
        var repair = loaded && decision == HousingRule.Decision.ENOUGH_BEDS ? damaged(server, level, economy, village) : null;
        boolean available = loaded && decision == HousingRule.Decision.ENOUGH_BEDS && repair == null && open.isEmpty();
        boolean warehouse = available && needsWarehouse(level, session, village);
        // G14: в городе склад, мастерскую и лесопилку выбирает совет мэров участков; у деревни — порядок плана, как раньше.
        // Совет собирается, только когда проект действительно начинается: жилья хватает, ремонта и открытой стройки нет.
        var council = available ? council(server, economy, village, warehouse, workshop, sawmill) : Optional.<Council.Result>empty();
        if (council.isPresent()) {
            var chosen = council.get().project();
            warehouse = chosen == Council.Project.WAREHOUSE;
            workshop = chosen == Council.Project.WORKSHOP;
            sawmill = chosen == Council.Project.SAWMILL;
        }
        // M8: конюшня — взрослых не меньше VillageHorses.STABLE_ADULTS, а достроенной конюшни ещё нет.
        boolean stable = available && !warehouse && !workshop && !sawmill && adults >= VillageHorses.STABLE_ADULTS
                && VillageHorses.stables(level, village).isEmpty();
        boolean road = available && !warehouse && !workshop && !sawmill && !stable
                && constructions.roads().update(level, session, village);
        // Ратуша (B3) — последней: жильё в норме и более срочных проектов (ремонт, склад, мастерская, лесопилка, конюшня, дорога) нет.
        var hall = available && !warehouse && !workshop && !sawmill && !stable && !road
                ? townHall(level, session, economy, village, residents, adults) : Hall.NONE;
        if (hall == Hall.LECTERN) lecterns.add(village.id());
        else lecterns.remove(village.id());
        session.citizens().housingNeeded(village.id(), HousingRule.needsHousing(input)
                || (decision == HousingRule.Decision.ENOUGH_BEDS && (warehouse || workshop || sawmill || stable || repair != null || road
                || hall == Hall.BUILD)));
        String detail = switch (decision) {
            case BUILD -> {
                // Жилые чертежи библиотеки (в том числе из датапаков) по нехватке кроватей с чередованием; первый, для
                // которого нашёлся участок, начинается.
                var attempts = new java.util.ArrayList<String>();
                for (var id : housing(server, level, village, input)) {
                    var result = build(server, level, session, economy, village, id);
                    attempts.add(id + ": " + result);
                    if (constructions.statuses(level, village.id()).size() > open.size()) break;
                }
                yield attempts.isEmpty() ? "нет жилых чертежей" : String.join("; ", attempts);
            }
            case ENOUGH_BEDS -> {
                if (repair != null) yield builder ? "ремонт: " + constructions.repair(level, village,
                        repair.blueprint(), repair.building().origin(), repair.building().transform(), economy, session.warehouses()).message()
                        : "нужен ремонт дома: строителя назначит планировщик рабочей силы";
                if (warehouse) yield builder ? "малый склад: " + build(server, level, session, economy, village, WAREHOUSE)
                        : "нужен малый склад: строителя назначит планировщик рабочей силы";
                if (workshop) yield builder ? "мастерская: " + build(server, level, session, economy, village, WORKSHOP)
                        : "нужна мастерская с печами: строителя назначит планировщик рабочей силы";
                if (sawmill) yield builder ? "лесопилка: " + build(server, level, session, economy, village, Workplaces.SAWMILL)
                        : "нужна лесопилка: строителя назначит планировщик рабочей силы";
                if (stable) yield builder ? "конюшня: " + build(server, level, session, economy, village, VillageHorses.STABLE)
                        : "нужна конюшня: строителя назначит планировщик рабочей силы";
                if (road) yield "дорога " + constructions.roads().describe(village.id());
                if (hall == Hall.BUILD) yield builder ? "ратуша: " + build(server, level, session, economy, village, TownHall.BLUEPRINT)
                        : "нужна ратуша: строителя назначит планировщик рабочей силы";
                if (hall == Hall.LECTERN) yield "ратуша: нужна кафедра — жители её не делают (книги требуют кожи и бумаги), "
                        + "принесите кафедру на склад";
                yield "";
            }
            case NO_BUILDER -> session.config().citizens().buildersPerVillage() == 0
                    ? "квота строителей citizens.buildersPerVillage = 0: дом не будет начат"
                    : "строителя назначит планировщик рабочей силы; стройка начнётся на следующей проверке";
            default -> "";
        };
        if (council.isPresent()) detail = Council.describe(council.get()) + (detail.isEmpty() ? "" : "; " + detail);
        if (!quarry.isEmpty()) detail = detail.isEmpty() ? quarry : detail + "; " + quarry;
        var plan = new Plan(level == null ? 0 : level.getGameTime(), input, decision, detail);
        plans.put(village.id(), plan);
        return plan;
    }

    /**
     * Совет мэров города (G14): голосуют мэры участков из последнего решения дня ({@link VillageGovernance.Report#districts}).
     * Ничью решает раис, если город входит в государство (G15), иначе мэр участка с колоколом. Пусто у деревни (участков нет —
     * проект по порядку плана, как до G14) и когда выбирать не из чего.
     */
    private static Optional<Council.Result> council(MinecraftServer server, VillageEconomy economy, Village village, boolean warehouse,
                                                    boolean workshop, boolean sawmill) {
        var districts = economy.governance().report(village.id()).map(VillageGovernance.Report::districts).orElse(java.util.List.of());
        if (districts.isEmpty()) return Optional.empty();
        var candidates = new java.util.ArrayList<Council.Project>();
        if (warehouse) candidates.add(Council.Project.WAREHOUSE);
        if (workshop) candidates.add(Council.Project.WORKSHOP);
        if (sawmill) candidates.add(Council.Project.SAWMILL);
        var members = districts.stream().filter(entry -> entry.mayor().isPresent())
                .map(entry -> new Council.Member(entry.seat().district(), entry.seat().bell(), entry.mayor().get())).toList();
        return Council.decide(candidates, members, rais(server, village));
    }

    /**
     * Раис государства поселения для ничьей совета: раис-житель решает по своему характеру, раис-игрок — по характеру NPC,
     * решающего в его поселении (последние показатели члена государства); без замера — по характеру из UUID игрока.
     */
    private static Optional<Council.Rais> rais(MinecraftServer server, Village village) {
        var state = VillageStates.of(server, village.id());
        var rais = state.flatMap(net.aulcolonies.governance.State::rais);
        if (rais.isEmpty()) return Optional.empty();
        var holder = rais.get();
        var character = holder.player()
                ? state.get().member(holder.village()).flatMap(net.aulcolonies.governance.State.Member::standing)
                        .map(net.aulcolonies.governance.State.Standing::character).orElse(net.aulcolonies.governance.MayorPolicy.character(holder.holder()))
                : net.aulcolonies.governance.MayorPolicy.character(holder.holder());
        return Optional.of(new Council.Rais(holder.name(), character));
    }

    /** Новый карьер (R10), если он нужен; пояснение для {@code /aul village plan} или пустая строка. */
    private static String quarry(ServerLevel level, ServerSession session, Village village, Workplaces places, int adults,
                                 java.util.List<Villager> residents) {
        var citizens = session.citizens();
        int quarrymen = (int) residents.stream().filter(v -> CitizenRoles.get(v).orElse(null) == Profession.QUARRYMAN).count();
        if (!citizens.quarryNeeded(village.id(), places, adults, quarrymen)) return "";
        var opened = QuarryWork.open(level, village, citizens.constructions().openAreas(village.center().dimension()));
        if (opened.isEmpty()) return "нужен ещё один карьер: место не найдено";
        var pit = opened.get();
        citizens.updateWorkplaces(village.id(), places.withQuarry(pit), adults);
        ModConstants.LOGGER.info("[AUL Colonies] Village {} opened quarry {} at {} {}", village.id().value(), places.quarries().size() + 1,
                pit.x(), pit.z());
        return "новый карьер " + (places.quarries().size() + 1) + ": " + pit.x() + " " + pit.z();
    }

    /**
     * Ратуша (B3): взрослых не меньше {@link TownHall#MIN_ADULTS}, есть мэр (житель с должностью или игрок), ратуши с меткой
     * ещё нет (открытой стройки нет — это проверено раньше). Кафедра должна лежать на складе без чужого резерва: жители её
     * не делают, и стройка, начатая без неё, держала бы деревню открытой стройкой до прихода игрока.
     */
    private static Hall townHall(ServerLevel level, ServerSession session, VillageEconomy economy, Village village,
                                 java.util.List<Villager> residents, int adults) {
        if (adults < TownHall.MIN_ADULTS) return Hall.NONE;
        if (VillageGovernance.holder(residents).isEmpty() && VillageElections.playerMayor(level, village).isEmpty()) return Hall.NONE;
        if (TownHall.built(level, village)) return Hall.NONE;
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, session.warehouses()));
        long free = stock.getOrDefault(TownHall.LECTERN_ITEM, 0L) - economy.ledger(village.id()).reserved(TownHall.LECTERN_ITEM);
        return free > 0 ? Hall.BUILD : Hall.LECTERN;
    }

    /** Пересчитываем место перед выбором стройки: после работы кладовщика склад уже может быть не нужен. */
    private static boolean needsWarehouse(ServerLevel level, ServerSession session, Village village) {
        var journal = session.warehouses();
        if (!journal.writable()) return false;
        var registry = journal.containers();
        if (registry.forVillage(village.id().value()).size() + WAREHOUSE_CHESTS > ContainerRegistry.MAX_PER_VILLAGE
                || registry.containers().size() + WAREHOUSE_CHESTS > ContainerRegistry.MAX_TOTAL) return false;
        var stock = WarehouseStock.read(level, village, journal);
        return stock.unloaded() == 0 && stock.capacity().low();
    }

    private static String build(MinecraftServer server, ServerLevel level, ServerSession session, VillageEconomy economy, Village village,
                                String id) {
        var library = BlueprintLibrary.load(server.getResourceManager());
        var base = library.blueprints().get(id);
        if (base == null) return "чертёж " + id + " недоступен";
        // Порода дерева — по запасам и деревьям поселения: в равнинной деревне без ели пол и плиты станут дубовыми.
        var wood = WoodChoice.choose(level, village, session.warehouses(), base);
        var blueprint = wood.blueprint();
        var center = village.center();
        var survey = VillagePlots.survey(level, center.x(), center.z(), village.radius(), session.warehouses())
                .with(session.citizens().constructions().openAreas(center.dimension()));
        var result = VillagePlots.select(level, blueprint, center.x(), center.z(), village.radius(), survey, PlotPlanner.Settings.DEFAULT).result();
        if (result.plot().isEmpty()) {
            return "участок не найден" + (result.exhausted() ? " (бюджет исчерпан)" : "") + ", отказы " + new TreeMap<>(result.rejections());
        }
        var plot = result.plot().orElseThrow();
        var started = session.citizens().constructions().start(level, village, blueprint, new BlockPos(plot.x(), plot.y(), plot.z()),
                plot.transform(), economy, session.warehouses(), true);
        String where = "участок " + plot.x() + " " + plot.y() + " " + plot.z() + ", поворот " + plot.transform().turns() * 90
                + (plot.transform().mirror() ? " с отражением" : "") + (wood.mapping().isEmpty() ? "" : ", порода: " + wood.describe());
        if (started.started()) {
            ModConstants.LOGGER.info("[AUL Colonies] Village {} started housing: {}; {}", village.id().value(), where, started.message());
        }
        return where + ": " + started.message();
    }

    /** Попытки жилых чертежей: все чертежи библиотеки с кроватями ({@link HousingRule#housingOrder}), не больше трёх. */
    private static java.util.List<String> housing(MinecraftServer server, ServerLevel level, Village village, HousingRule.Input input) {
        var library = BlueprintLibrary.load(server.getResourceManager());
        var houses = new java.util.ArrayList<HousingRule.House>();
        library.blueprints().forEach((id, blueprint) -> {
            int beds = beds(blueprint);
            if (beds > 0) houses.add(new HousingRule.House(id, beds));
        });
        var order = HousingRule.housingOrder(houses, HousingRule.shortage(input), BuildingMarkers.of(level, village).size());
        return order.subList(0, Math.min(3, order.size()));
    }

    /** Кроватей в чертеже: клетки с изголовьем кровати. */
    static int beds(net.aulcolonies.construction.ResolvedBlueprint blueprint) {
        int count = 0;
        var identity = new net.aulcolonies.construction.BlueprintTransform(0, false);
        for (var step : blueprint.steps(identity)) {
            var state = blueprint.state(step.paletteIndex(), identity);
            if (state.getBlock() instanceof net.minecraft.world.level.block.BedBlock
                    && state.getValue(net.minecraft.world.level.block.BedBlock.PART) == net.minecraft.world.level.block.state.properties.BedPart.HEAD) count++;
        }
        return count;
    }

    /** Кроватей, которые дадут открытые стройки (по чертежам их статусов). */
    private static int pendingBeds(MinecraftServer server, java.util.List<ConstructionSites.Status> open) {
        var library = BlueprintLibrary.load(server.getResourceManager());
        int total = 0;
        for (var status : open) {
            var blueprint = library.find(status.blueprint());
            if (blueprint != null) total += beds(blueprint);
        }
        return total;
    }

    /** Объёмы домов с хозяином-игроком (P8). */
    private static java.util.List<net.minecraft.world.level.levelgen.structure.BoundingBox> ownedBounds(ServerLevel level, Village village) {
        var result = new java.util.ArrayList<net.minecraft.world.level.levelgen.structure.BoundingBox>();
        var buildings = BuildingMarkers.of(level, village).stream().filter(building -> PlayerHousing.owner(building).isPresent()).toList();
        if (buildings.isEmpty()) return result;
        var library = BlueprintLibrary.load(level.getServer().getResourceManager());
        for (var building : buildings) {
            var blueprint = library.find(building.blueprint());
            if (blueprint == null) continue;
            var size = net.aulcolonies.construction.SiteCheck.bounds(blueprint.blueprint(), building.transform()).max();
            var origin = building.origin();
            result.add(new net.minecraft.world.level.levelgen.structure.BoundingBox(origin.getX(), origin.getY(), origin.getZ(),
                    origin.getX() + size.x(), origin.getY() + size.y(), origin.getZ() + size.z()));
        }
        return result;
    }

    private record Damaged(BuildingMarkers.Building building, net.aulcolonies.construction.ResolvedBlueprint blueprint, int missing) {}

    /**
     * Первый повреждённый дом поселения по меткам построек: не хватает хотя бы одного блока. Дом, от которого осталось меньше
     * половины, считается снесённым: метка снимается, новое жильё выберет правило жилья. Дом в зоне знамени игрока (P4) не
     * чинится — так игрок оставляет свои переделки.
     */
    private static Damaged damaged(MinecraftServer server, ServerLevel level, VillageEconomy economy, Village village) {
        var buildings = BuildingMarkers.of(level, village);
        if (buildings.isEmpty()) return null;
        var library = BlueprintLibrary.load(server.getResourceManager());
        var zones = ZoneBanners.of(level, village);
        for (var building : buildings) {
            // Дом игрока (P8) деревня не чинит: это его дом.
            if (PlayerHousing.owner(building).isPresent()) continue;
            var blueprint = library.find(building.blueprint());
            if (blueprint == null) continue;
            var origin = building.origin();
            var size = net.aulcolonies.construction.SiteCheck.bounds(blueprint.blueprint(), building.transform()).max();
            if (net.aulcolonies.village.Zone.blocksWork(zones, origin.getX(), origin.getZ(), origin.getX() + size.x(), origin.getZ() + size.z())) continue;
            int missing = ConstructionSites.damage(level, economy, village.id(), blueprint, origin, building.transform());
            if (missing == 0) continue;
            if (missing * 2 > blueprint.materials().total()) {
                building.marker().discard();
                continue;
            }
            return new Damaged(building, blueprint, missing);
        }
        return null;
    }

    /** Все чанки квадрата территории загружены — иначе кровати посчитать нельзя. */
    static boolean territoryLoaded(ServerLevel level, Village village) {
        var center = village.center();
        int radius = village.radius();
        for (int chunkZ = (center.z() - radius) >> 4; chunkZ <= (center.z() + radius) >> 4; chunkZ++) {
            for (int chunkX = (center.x() - radius) >> 4; chunkX <= (center.x() + radius) >> 4; chunkX++) {
                if (level.getChunkSource().getChunkNow(chunkX, chunkZ) == null) return false;
            }
        }
        return true;
    }

    /** Живые жители на территории вместе с детьми: каждый из них занимает кровать. */
    private static int occupants(ServerLevel level, Village village) {
        var center = village.center();
        int radius = village.radius();
        return level.getEntities(EntityTypeTest.forClass(Villager.class),
                new AABB(center.x() - radius, center.y() - 24, center.z() - radius, center.x() + radius + 1, center.y() + 24, center.z() + radius + 1),
                villager -> villager.isAlive() && CitizenController.inside(village, villager.getBlockX(), villager.getBlockZ())).size();
    }

    /**
     * Ванильные кровати (POI HOME на блоке кровати) внутри круга территории, кроме кроватей домов, купленных игроками (P8);
     * вызывается только для загруженной территории.
     */
    static int beds(ServerLevel level, Village village) {
        return bedPositions(level, village).size();
    }

    /** Позиции тех же кроватей, что считает {@link #beds}, по чанкам и порядку POI; для деления города на участки (G12). */
    static java.util.List<net.minecraft.core.BlockPos> bedPositions(ServerLevel level, Village village) {
        var owned = ownedBounds(level, village);
        var center = village.center();
        int radius = village.radius();
        var result = new java.util.ArrayList<net.minecraft.core.BlockPos>();
        for (int chunkZ = (center.z() - radius) >> 4; chunkZ <= (center.z() + radius) >> 4; chunkZ++) {
            for (int chunkX = (center.x() - radius) >> 4; chunkX <= (center.x() + radius) >> 4; chunkX++) {
                var chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
                level.getPoiManager().getInChunk(type -> type.is(PoiTypes.HOME), new ChunkPos(chunkX, chunkZ), PoiManager.Occupancy.ANY)
                        .map(record -> record.getPos())
                        .filter(pos -> CitizenController.inside(village, pos.getX(), pos.getZ()) && chunk.getBlockState(pos).is(BlockTags.BEDS))
                        .filter(pos -> owned.stream().noneMatch(box -> box.isInside(pos)))
                        .forEach(result::add);
            }
        }
        return result;
    }
}
