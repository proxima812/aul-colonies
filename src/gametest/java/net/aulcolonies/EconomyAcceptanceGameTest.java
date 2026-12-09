package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.FeedingRule;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.construction.Cell;
import net.aulcolonies.construction.HousingRule;
import net.aulcolonies.construction.ResolvedBlueprint;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.EconomyStatistics;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.Recipe;
import net.aulcolonies.economy.RequestPlanner;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.integration.fabric.ConstructionSites;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VanillaRecipeBook;
import net.aulcolonies.integration.fabric.VillageDevelopment;
import net.aulcolonies.integration.fabric.VillageRequests;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * Приёмка волны 3 (A24): поселение без единой команды игрока строит дом, почти все материалы которого делает ремесленник
 * по настоящим рецептам верстака сервера из брёвен и сырья склада. Путь игровой: собственный {@link ModBootstrap} тикает
 * каждый игровой тик (обход жителей — раз в 40 тиков, план запросов — раз в 100, план развития — раз в 1200).
 *
 * <p>Поселение тестовой сессии регистрируется напрямую, колокола на арене нет: настоящая сессия мода в тестовом сервере
 * работает без автообнаружения и это поселение не видит (docs/TESTING.md, «Изоляция прогона Game Test»).
 *
 * <p>Части волны 4 в том же сценарии: груз ремесленника план считает запасом (A25), поэтому к игроку план не обращается
 * ни разу; курьер и хлеб для размножения (A20) идут по правилам кормления — еды на складе нет, и курьер не нужен, а хлеб
 * план просит только при свободной кровати (после второй кровати дома) и заказывает для него пшеницу фермеру. Сырьё печи,
 * карьера и пастуха (A27–A29) лежит на складе, поэтому заказов плавильщику, каменотёсу и пастуху нет.
 */
public final class EconomyAcceptanceGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final String COTTAGE = VillageDevelopment.BLUEPRINT;
    /**
     * Нехватка кроватей — на 1200, стройка — на 2400, ремесленник — на первом обходе после первых заказов изготовления
     * (план запросов на 2500). Дом с изготовлением ожидается к 4800 или 6000, затем {@code ENOUGH_BEDS} на следующей
     * проверке; запас — ещё две проверки. Тестовый сервер тикает без ограничения скорости, ускорение не нужно.
     */
    private static final int CYCLE_TICKS = VillageDevelopment.INTERVAL_TICKS * 8 + 200;
    /** Первый обход жителей {@code CitizenController}: раз в 40 тиков. */
    private static final int FIRST_SCAN = 40;
    private static final BlockPos CENTER = new BlockPos(16, 2, 16);
    private static final int RADIUS = 14;
    private static final BlockPos CHEST = new BlockPos(16, 2, 9);
    private static final String COBBLESTONE = "minecraft:cobblestone";
    /**
     * Склад до начала: только брёвна и сырьё, которого поселение пока не добывает. Наименьший набор, при котором первый
     * же план запросов отдаёт ремесленнику доски на весь дом (каждый запрос округляется вверх до целых изготовлений):
     * <ul>
     *   <li>дубовые брёвна 35 = 16 на углы дома + 19 на 76 дубовых досок (52 в стены — 13 изготовлений; 6 на дверь — 2;
     *   по одному изготовлению на верстак, белую и красную кровать и палки для факелов);</li>
     *   <li>еловые брёвна 23 = 19 на 76 еловых досок (нужно 74) + 4 на 16 досок для пяти изготовлений плит (нужно 15);</li>
     *   <li>булыжник 20 — фундамент: рецепта верстака у него нет;</li>
     *   <li>стекло 6 — одно изготовление 16 стеклянных панелей (нужно 6); печи у ремесленника нет;</li>
     *   <li>белая и красная шерсть по 3 — кровати; уголь 1 — одно изготовление четырёх факелов (нужно 3).</li>
     * </ul>
     * Арифметический минимум дуба — 33 бревна: три еловые доски от округления закрывают часть досок кроватей и палок.
     * Без запаса дубовых досок стенам их хватает, только если стройка зарезервирует доски раньше, чем ремесленник возьмёт
     * дубовые на кровать; такой склад проверен одним прогоном и в тест не вошёл (docs/VILLAGE_CORE_RUNTIME_REPORT.md).
     */
    private static final String OAK_LOG = "minecraft:oak_log";
    private static final String SPRUCE_LOG = "minecraft:spruce_log";
    private static final Map<String, Integer> STOCK = new TreeMap<>(Map.of(OAK_LOG, 35, SPRUCE_LOG, 23,
            COBBLESTONE, 20, "minecraft:glass", 6, "minecraft:white_wool", 3, "minecraft:red_wool", 3, "minecraft:coal", 1));
    /** Материалы дома, которых на складе нет: их делает ремесленник. */
    private static final Set<String> HOUSE_CRAFTED = Set.of("minecraft:crafting_table", "minecraft:glass_pane", "minecraft:oak_door",
            "minecraft:oak_planks", "minecraft:red_bed", "minecraft:spruce_planks", "minecraft:spruce_slab", "minecraft:torch",
            "minecraft:white_bed");
    /** Шерсть кроватей: пока она в руках ремесленника, первая версия теста видела ложные запросы к игроку (нити, шерсть). */
    private static final Set<String> WOOL = Set.of("minecraft:white_wool", "minecraft:red_wool");
    /**
     * Хлеб для размножения (A20) при одной свободной кровати: пара ходячих жителей (жители без ИИ в перепись кормления не
     * входят), каждому — хлеб до порога {@link FeedingRule#THRESHOLD} очков с пустым желудком, то есть 2 × 3.
     */
    private static final long BREEDING_BREAD = 2L * Math.ceilDiv(FeedingRule.THRESHOLD, FeedingRule.FOOD_POINTS.get(FeedingRule.BREAD));
    private static final String WHEAT = "minecraft:wheat";
    /** Рецепт хлеба игры: 3 пшеницы. */
    private static final long WHEAT_PER_BREAD = 3;
    /**
     * Кому план отдаёт заказы в этом сценарии: ремесленнику — изготовление, лесорубу — норма брёвен, фермеру — норма еды и
     * пшеница для хлеба. Остальное сырьё лежит на складе, и заказов печи, карьера и шерсти нет.
     */
    private static final Set<Profession> ORDER_PROFESSIONS = EnumSet.of(Profession.CRAFTER, Profession.LUMBERJACK, Profession.FARMER);

    /**
     * Четыре жителя на три кровати, склад из {@link #STOCK}, ни одной команды. Роли назначает планировщик рабочей силы
     * (кому какая и когда — {@link #expectedRoles}): лесоруб и фермер — по квотам конфигурации по умолчанию на первом
     * обходе, строитель — по нехватке кроватей, ремесленник — по заказам изготовления плана запросов. Ремесленник делает по
     * рецептам сервера доски, плиты, дверь, кровати, палки, факелы, верстак и стеклянные панели, строитель достраивает дом,
     * план развития доходит до {@code ENOUGH_BEDS}. Каждый пересчёт плана запросов проверяет {@link #checkRequests}: груз
     * ремесленника в плане, ни одного запроса к игроку и хлеб для размножения по правилам кормления.
     * Сверка по каждому предмету: было + изготовлено − израсходовано на рецепты − поставлено в дом + булыжник из камня
     * арены = осталось на складе и в инвентарях, на земле ничего. Изготовленное и израсходованное — из журнала изготовлений
     * по инвентарю ремесленника; каждое изготовление проверено по рецепту книги сервера, а оборот склада — по статистике.
     */
    @GameTest(structure = ARENA, maxTicks = CYCLE_TICKS + 100, skyAccess = true)
    public void villageCraftsAndBuildsCottageFromLogsAndRawMaterialsWithoutCommands(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        // Работники трудятся только днём: длинный сценарий не должен упереться в вечер общего мира.
        if (level.getDayTime() % 24000 > 11500 - CYCLE_TICKS - 300) level.setDayTime(1000);
        platform(helper);
        for (int z : List.of(13, 15, 17)) bed(helper, new BlockPos(9, 2, z));
        helper.setBlock(CHEST, Blocks.CHEST);

        var defaults = AulConfig.defaults();
        var citizens = defaults.citizens();
        // Сценарий не про освещение: с реально работающим освещением план заказал бы факелы у ремесленника, поэтому стражники отключены.
        var config = new AulConfig(1, defaults.general(), defaults.villages(), new AulConfig.Citizens(citizens.aiEnabled(), citizens.maxUpdatesPerTick(),
                citizens.lumberjacksPerVillage(), citizens.farmersPerVillage(), citizens.buildersPerVillage(), citizens.craftersPerVillage(),
                citizens.couriersPerVillage(), citizens.smeltersPerVillage(), citizens.quarrymenPerVillage(), citizens.shepherdsPerVillage(), 0,
                citizens.merchantsPerVillage()), defaults.economy(), defaults.construction());
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var development = bootstrap.development(server).orElseThrow();
        var requests = bootstrap.economy(server).orElseThrow().requests();
        var center = helper.absolutePos(CENTER);
        var village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                center.getX(), center.getY(), center.getZ()), RADIUS, Set.of(), VillageState.ACTIVE, 0);
        session.villages().register(village);
        helper.assertTrue(SettlementContainers.register(level, village, session.warehouses(), helper.absolutePos(CHEST)).outcome().success(),
                "Chest must be registered");
        var chest = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(CHEST));
        var cottage = BlueprintLibrary.load(server.getResourceManager()).blueprints().get(COTTAGE);
        helper.assertTrue(cottage != null, "Missing " + COTTAGE);
        var book = new VanillaRecipeBook(server);
        // Из материалов дома на складе только брёвна и булыжник; всё остальное изготавливается по рецептам сервера.
        var placed = cottage.materials().items();
        var toCraft = new TreeSet<>(placed.keySet());
        toCraft.removeAll(STOCK.keySet());
        helper.assertTrue(toCraft.equals(new TreeSet<>(HOUSE_CRAFTED)), "Cottage items to craft: " + toCraft);
        for (var item : toCraft) helper.assertTrue(!book.producing(item).isEmpty(), "No server recipe for " + item);
        placed.forEach((item, count) -> {
            if (STOCK.containsKey(item)) helper.assertTrue(STOCK.get(item) >= count, "Stock must hold the cottage's " + item);
        });
        fill(chest, STOCK);

        // Ванильный фермер и трое жителей без профессии. Кому какая роль и когда — единственное место теста, зависящее
        // от порядка спроса ролей: expectedRoles. Деревьев и грядок на арене нет, поэтому сами ходят только строитель и
        // ремесленник, а остальные стоят без ИИ.
        var farmer = villager(helper, new BlockPos(12, 2, 23), VillagerProfession.FARMER);
        var plain = new ArrayList<>(List.of(villager(helper, new BlockPos(16, 2, 23), null), villager(helper, new BlockPos(20, 2, 23), null),
                villager(helper, new BlockPos(23, 2, 16), null)));
        plain.sort(Comparator.comparing(Villager::getUUID));
        var roles = expectedRoles(farmer, plain);
        for (var role : roles) role.villager().setNoAi(!role.walks());
        var builder = resident(roles, Profession.BUILDER);
        var crafter = resident(roles, Profession.CRAFTER);
        var residents = roles.stream().map(ExpectedRole::villager).toList();
        var before = totals(helper, chest, residents);
        var chestBefore = contents(chest);
        helper.assertTrue(beds(level, center) == 3, "Three vanilla beds expected, got " + beds(level, center));

        var progress = new Progress();
        var journal = new CraftJournal(book);
        Runnable observe = () -> {
            int tick = progress.now;
            var status = session.citizens().constructions().status(level, village.id());
            if (status.isPresent() && status.get().state() == ConstructionSites.State.PAUSED) {
                progress.pausedTicks++;
                progress.waitedFor.addAll(status.get().missing().keySet());
                // Вид паузы без координат и количеств: «не хватает», «недостижима клетка # # #», «mob_griefing=false» и т. п.
                var reason = status.get().reason().replaceAll("-?\\d+", "#");
                int cut = reason.indexOf(':');
                var pause = progress.pauses.computeIfAbsent(cut > 0 ? reason.substring(0, cut) : reason, ignored -> new int[] {0, tick, tick});
                pause[0]++;
                pause[2] = tick;
            }
            // Правило общего мира: другие Game Tests выключают его на время своих сценариев, и строитель тогда ждёт.
            if (!level.getGameRules().get(GameRules.MOB_GRIEFING)) progress.griefingOffTicks++;
            if (progress.doneAt < 0 && status.isPresent() && status.get().state() == ConstructionSites.State.DONE) progress.doneAt = tick;
            progress.status = status;
            long beds = beds(level, center);
            if (progress.fifthBedAt < 0 && beds == 5) progress.fifthBedAt = tick;

            var snapshot = requests.plan(village.id()).orElse(null);
            if (snapshot != null && snapshot != progress.lastRequests) {
                progress.lastRequests = snapshot;
                progress.lastRequestsAt = tick;
                progress.requestPasses++;
                checkRequests(helper, progress, snapshot, contents(crafter.getInventory()), beds, chest);
            }
            var craftOrders = session.citizens().orders().orders(village.id(), Profession.CRAFTER);
            if (progress.craftOrdersAt < 0 && !craftOrders.isEmpty()) {
                helper.assertTrue(progress.siteAt >= 0, "Crafting orders only for the open cottage site: " + craftOrders);
                progress.craftOrdersAt = tick;
                progress.firstCraftOrders = craftOrders;
                // Первые заказы — только изготовления, входы которых уже на складе: панели из стекла и доски из всех брёвен,
                // кроме дубовых брёвен углов дома (их стройка зарезервировала себе).
                var first = new TreeMap<String, Long>();
                craftOrders.forEach(order -> first.merge(order.item().key(), order.count(), Long::sum));
                var expectedFirst = Map.of("minecraft:glass_pane", 16L, "minecraft:oak_planks", 4L * (STOCK.get(OAK_LOG) - placed.get(OAK_LOG)),
                        "minecraft:spruce_planks", 4L * STOCK.get(SPRUCE_LOG));
                helper.assertTrue(first.equals(expectedFirst), "First crafting orders must use the stock inputs only: " + craftOrders);
            }

            for (var role : roles) watchRole(helper, progress, role);

            journal.observe(helper, contents(crafter.getInventory()), tick);

            var plan = development.plan(village.id()).orElse(null);
            if (plan == null || plan == progress.lastPlan) return;
            progress.lastPlan = plan;
            progress.decisions.add(plan.decision());
            var input = plan.input();
            switch (plan.decision()) {
                case NO_BUILDER -> helper.assertTrue(progress.site == null && !progress.assignedAt.containsKey(Profession.BUILDER)
                                && input.territoryLoaded() && input.residents() == 4 && input.beds() == 3 && input.freeBeds() == -1,
                        "NO_BUILDER must see the bed shortage before the builder: " + plan);
                case BUILD -> {
                    helper.assertTrue(progress.assignedAt.containsKey(Profession.BUILDER) && progress.site == null
                                    && progress.decisions.getFirst() == HousingRule.Decision.NO_BUILDER,
                            "BUILD must follow the automatic builder: " + progress.decisions);
                    helper.assertTrue(input.residents() == 4 && input.beds() == 3 && plan.detail().contains("начата"), "Cottage must start: " + plan);
                    var started = status.orElseThrow();
                    helper.assertTrue(started.state() == ConstructionSites.State.ACTIVE && started.blueprint().equals(COTTAGE),
                            "Housing site must be open: " + started);
                    progress.site = started;
                    progress.siteAt = tick;
                    // Строитель ещё не сделал ни шага: всё, что не воздух в объёме дома, — камень арены.
                    progress.stone = stoneInVolume(helper, cottage, started);
                }
                case SITE_OPEN -> helper.assertTrue(progress.site != null && progress.doneAt < 0, "SITE_OPEN only while building: " + progress.decisions);
                case ENOUGH_BEDS -> {
                    helper.assertTrue(progress.doneAt >= 0, "ENOUGH_BEDS only after the cottage: " + progress.decisions);
                    helper.assertTrue(input.residents() == 4 && input.beds() == 5 && input.freeBeds() == 1, "Two new beds expected: " + plan);
                    if (progress.enoughAt < 0) progress.enoughAt = tick;
                }
                default -> helper.fail("Unexpected decision " + plan + ", history " + progress.decisions);
            }
        };
        for (int tick = 1; tick <= CYCLE_TICKS; tick++) {
            int current = tick;
            helper.runAtTickTime(tick, () -> guard(helper, () -> {
                if (progress.finished) return;
                progress.now = current;
                bootstrap.tick(server);
                observe.run();
            }));
        }

        helper.succeedWhen(() -> checked(helper, () -> {
            // Конец: ENOUGH_BEDS, ещё один обход жителей, план после завершения без заказов ремесленнику, всё сдано на склад.
            var board = session.citizens().orders().orders(village.id(), Profession.CRAFTER);
            boolean settled = progress.enoughAt >= 0 && progress.now > progress.enoughAt + FIRST_SCAN && board.isEmpty()
                    && progress.lastRequestsAt > progress.doneAt && residents.stream().allMatch(resident -> resident.getInventory().isEmpty());
            helper.assertTrue(settled, "Cycle not finished at tick " + progress.now + ": decisions " + progress.decisions + ", roles "
                    + progress.assignedAt + ", crafting orders at " + progress.craftOrdersAt + ", site "
                    + session.citizens().constructions().status(level, village.id()) + ", done at " + progress.doneAt
                    + ", crafter " + session.citizens().jobStage(crafter.getUUID()).orElse("-") + " carrying " + contents(crafter.getInventory())
                    + ", builder " + session.citizens().jobStage(builder.getUUID()).orElse("-") + " carrying " + contents(builder.getInventory())
                    + ", board " + board + ", chest " + contents(chest) + ", crafts " + journal.crafts);
            var finalSite = session.citizens().constructions().status(level, village.id()).orElseThrow();
            helper.assertTrue(finalSite.state() == ConstructionSites.State.DONE && finalSite.id().equals(progress.site.id()),
                    "The cottage must be done and no new site opened: " + finalSite);
            assertCottage(helper, cottage, finalSite);
            helper.assertTrue(beds(level, center) == 5, "Two beds must appear, got " + beds(level, center));
            // Роли — только предсказанные, без закрепления; курьера нет (watchRole проверял каждый тик).
            for (var role : roles) {
                assertRole(helper, role.villager(), role.profession(), role.who());
                helper.assertTrue(!CitizenRoles.pinned(role.villager()), role.who() + ": automatic role must not be pinned");
            }

            // Ремесленник сделал всё, чего нет на складе, и палки для факелов.
            for (var item : HOUSE_CRAFTED) helper.assertTrue(journal.crafted.getOrDefault(item, 0L) >= placed.get(item),
                    "Crafter must make the cottage's " + item + ": " + journal.crafted);
            helper.assertTrue(journal.crafted.getOrDefault("minecraft:stick", 0L) > 0, "Torches need crafted sticks: " + journal.crafted);
            // Последний план после дома: заказов изготовления и запросов к игроку нет. Свободная кровать есть, и план просит
            // хлеб на пару ходячих жителей (A20); пшеницы нет, поэтому хлеб не заказан ремесленнику, а пшеница — у фермера.
            var last = progress.lastRequests.plan();
            helper.assertTrue(last.orders().stream().noneMatch(order -> order.profession() == Profession.CRAFTER) && last.player().isEmpty(),
                    "The plan after the cottage must be quiet: orders " + last.orders() + ", player " + last.player());
            helper.assertTrue(breedingBread(last) == BREEDING_BREAD, "After the cottage a free bed asks bread for a pair: "
                    + breedingBread(last) + ", orders " + last.orders());

            // Сверка: было + изготовлено − израсходовано на рецепты − поставлено в дом + булыжник из камня арены = осталось.
            helper.assertTrue(progress.stone > 0, "The cottage replaces the top stone layer of the arena");
            var expected = new TreeMap<>(before);
            journal.crafted.forEach((item, count) -> expected.merge(item, count, Long::sum));
            journal.consumed.forEach((item, count) -> expected.merge(item, -count, Long::sum));
            placed.forEach((item, count) -> expected.merge(item, -(long) count, Long::sum));
            expected.merge(COBBLESTONE, (long) progress.stone, Long::sum);
            expected.values().removeIf(count -> count == 0);
            var after = totals(helper, chest, residents);
            helper.assertTrue(after.equals(expected), "Items must balance: expected " + expected + ", got " + after);
            helper.assertTrue(ground(helper).isEmpty(), "Nothing may lie on the ground: " + ground(helper));
            // Запас наименьший: все брёвна ушли в углы дома и на доски, на складе только остатки округления рецептов.
            helper.assertTrue(!after.containsKey(OAK_LOG) && !after.containsKey(SPRUCE_LOG), "All logs must be used: " + after);
            for (var resident : residents) {
                helper.assertTrue(resident.getInventory().isEmpty(), "Inventories must be empty: " + contents(resident.getInventory()));
            }

            // Статистика склада видит тот же оборот: ремесленник взял и сдал ровно то, что видно по его инвентарю, а его
            // «взято минус сдано» — это израсходованное на рецепты минус изготовленное; строитель взял дом без булыжника
            // из сломанного камня; других источников нет, и склад изменился ровно на оборот.
            var statistics = session.warehouses().statistics();
            var withdrawn = flows(statistics, village.id(), false);
            var delivered = flows(statistics, village.id(), true);
            helper.assertTrue(Set.of("builder", "crafter").containsAll(withdrawn.keySet()) && Set.of("builder", "crafter").containsAll(delivered.keySet()),
                    "Only the builder and the crafter move items: withdrawn " + withdrawn + ", delivered " + delivered);
            helper.assertTrue(journal.withdrawn.equals(withdrawn.getOrDefault("crafter", Map.of()))
                            && journal.delivered.equals(delivered.getOrDefault("crafter", Map.of())),
                    "Crafter transfers: inventory " + journal.withdrawn + "/" + journal.delivered + ", statistics " + withdrawn.get("crafter")
                            + "/" + delivered.get("crafter"));
            var crafterNet = difference(withdrawn.getOrDefault("crafter", Map.of()), delivered.getOrDefault("crafter", Map.of()));
            helper.assertTrue(crafterNet.equals(difference(journal.consumed, journal.crafted)),
                    "Crafter net " + crafterNet + " must equal consumed − crafted " + difference(journal.consumed, journal.crafted));
            var builderNet = difference(withdrawn.getOrDefault("builder", Map.of()), delivered.getOrDefault("builder", Map.of()));
            var building = new TreeMap<String, Long>();
            placed.forEach((item, count) -> building.put(item, (long) count));
            building.merge(COBBLESTONE, -(long) progress.stone, Long::sum);
            building.values().removeIf(count -> count == 0);
            helper.assertTrue(builderNet.equals(building), "Builder net " + builderNet + " must equal the cottage minus broken stone " + building);
            var chestExpected = new TreeMap<>(chestBefore);
            for (var flow : delivered.values()) flow.forEach((item, count) -> chestExpected.merge(item, count, Long::sum));
            for (var flow : withdrawn.values()) flow.forEach((item, count) -> chestExpected.merge(item, -count, Long::sum));
            chestExpected.values().removeIf(count -> count == 0);
            helper.assertTrue(contents(chest).equals(chestExpected), "Chest " + contents(chest) + " must equal before + delivered − withdrawn " + chestExpected);

            progress.finished = true;
            var pauses = new ArrayList<String>();
            progress.pauses.forEach((kind, pause) -> pauses.add(kind + " ×" + pause[0] + " [" + pause[1] + ".." + pause[2] + "]"));
            ModConstants.LOGGER.info("[AUL Colonies test] Wave 3 acceptance: roles at ticks {}, crafting orders at {} {}; decisions {};"
                            + " site {} at tick {} (origin {}, rotation {}, stone replaced {}), paused {} ticks {} waiting for {},"
                            + " mob_griefing off {} ticks; done at tick {}, ENOUGH_BEDS at tick {}", progress.assignedAt, progress.craftOrdersAt,
                    describe(progress.firstCraftOrders), progress.decisions, finalSite.id(), progress.siteAt,
                    finalSite.origin().subtract(helper.absolutePos(BlockPos.ZERO)), finalSite.turns() * 90, progress.stone, progress.pausedTicks,
                    pauses, progress.waitedFor, progress.griefingOffTicks, progress.doneAt, progress.enoughAt);
            ModConstants.LOGGER.info("[AUL Colonies test] Wave 3 acceptance: stock {}; crafts {} (first {}, last at tick {}), crafted {}, consumed {};"
                            + " plan passes {}, none asks the player; crafter cargo in {} passes (wool in {}) {}; fifth bed at tick {},"
                            + " bread for breeding from tick {} in {} passes; chest after {}", STOCK, journal.crafts, journal.firstCraft,
                    journal.lastCraft, journal.crafted, journal.consumed, progress.requestPasses, progress.cargoPasses, progress.woolPasses,
                    progress.cargoItems, progress.fifthBedAt, progress.breadFirstAt, progress.breadPasses, contents(chest));
            bootstrap.stop(server);
        }));
    }

    /** Состояние длинного сценария между тиками. */
    private static final class Progress {
        int now;
        boolean finished;
        final List<HousingRule.Decision> decisions = new ArrayList<>();
        VillageDevelopment.Plan lastPlan;
        VillageRequests.Snapshot lastRequests;
        int lastRequestsAt = -1;
        int requestPasses;
        /** Пересчёты плана, пока ремесленник нёс груз (из них — с шерстью кроватей), и что он нёс. */
        int cargoPasses;
        int woolPasses;
        final Set<String> cargoItems = new TreeSet<>();
        int fifthBedAt = -1;
        int breadFirstAt = -1;
        int breadPasses;
        final Map<Profession, Integer> assignedAt = new EnumMap<>(Profession.class);
        int craftOrdersAt = -1;
        List<WorkOrder> firstCraftOrders = List.of();
        /** Стройка поселения на текущем тике (до разбора нового плана развития). */
        Optional<ConstructionSites.Status> status = Optional.empty();
        ConstructionSites.Status site;
        int siteAt = -1;
        int stone = -1;
        int pausedTicks;
        /** Виды пауз стройки: тиков в паузе, первый и последний тик. */
        final Map<String, int[]> pauses = new TreeMap<>();
        int griefingOffTicks;
        final Set<String> waitedFor = new TreeSet<>();
        int doneAt = -1;
        int enoughAt = -1;
    }

    /**
     * Журнал ремесленника по его инвентарю, независимый от кода работы. Ремесленник за один тик или изготавливает, или
     * берёт со склада, или сдаёт на склад; изготовление — единственное изменение, где одни предметы прибавились, а другие
     * убавились. Каждое изготовление сверяется с рецептом книги сервера: выход и его количество, а израсходованное ровно
     * раскладывается по входам рецепта.
     */
    private static final class CraftJournal {
        final VanillaRecipeBook book;
        final SortedMap<String, Integer> crafts = new TreeMap<>();
        final SortedMap<String, Integer> firstCraft = new TreeMap<>();
        final SortedMap<String, Long> crafted = new TreeMap<>();
        final SortedMap<String, Long> consumed = new TreeMap<>();
        final SortedMap<String, Long> withdrawn = new TreeMap<>();
        final SortedMap<String, Long> delivered = new TreeMap<>();
        int lastCraft = -1;
        private Map<String, Long> previous = Map.of();

        CraftJournal(VanillaRecipeBook book) { this.book = book; }

        void observe(GameTestHelper helper, Map<String, Long> current, int tick) {
            var gained = new TreeMap<String, Long>();
            var lost = new TreeMap<String, Long>();
            var items = new TreeSet<>(current.keySet());
            items.addAll(previous.keySet());
            for (var item : items) {
                long delta = current.getOrDefault(item, 0L) - previous.getOrDefault(item, 0L);
                if (delta > 0) gained.put(item, delta);
                else if (delta < 0) lost.put(item, -delta);
            }
            previous = current;
            if (lost.isEmpty()) gained.forEach((item, count) -> withdrawn.merge(item, count, Long::sum));
            else if (gained.isEmpty()) lost.forEach((item, count) -> delivered.merge(item, count, Long::sum));
            else {
                helper.assertTrue(gained.size() == 1, "One craft makes one kind of item, tick " + tick + ": +" + gained + " −" + lost);
                var output = gained.firstKey();
                long count = gained.get(output);
                var recipe = book.producing(output).stream()
                        .filter(candidate -> candidate.outputCount() == count && consumes(candidate, lost)).findFirst();
                helper.assertTrue(recipe.isPresent(), "No server recipe makes " + count + " " + output + " from " + lost + ", tick " + tick);
                crafts.merge(recipe.get().id(), 1, Integer::sum);
                firstCraft.putIfAbsent(recipe.get().id(), tick);
                lastCraft = tick;
                crafted.merge(output, count, Long::sum);
                lost.forEach((item, used) -> consumed.merge(item, used, Long::sum));
            }
        }

        /** Израсходованное ровно раскладывается по входам рецепта: у каждого входа — его количество, лишнего нет. */
        private static boolean consumes(Recipe recipe, Map<String, Long> used) {
            var left = new TreeMap<>(used);
            for (var input : recipe.inputs()) {
                long need = input.count();
                for (var item : input.items()) {
                    long take = Math.min(need, left.getOrDefault(item, 0L));
                    if (take == 0) continue;
                    left.merge(item, -take, Long::sum);
                    need -= take;
                }
                if (need > 0) return false;
            }
            return left.values().stream().allMatch(count -> count == 0);
        }
    }

    // --- роли ---

    /**
     * Ожидаемая роль жителя: кто он в сообщениях и когда роль назначается впервые — словами ({@code when}) и проверкой
     * ({@code onTime}) на тике первого назначения.
     */
    private record ExpectedRole(Villager villager, Profession profession, String who, String when, Predicate<Progress> onTime) {
        /** Работа на этой арене есть только у строителя и ремесленника: деревьев и грядок нет. Остальные стоят без ИИ. */
        boolean walks() { return profession == Profession.BUILDER || profession == Profession.CRAFTER; }
    }

    /**
     * Предсказание ролей — единственное место теста, которое зависит от порядка спроса ролей ({@code CitizenController.demand}).
     * Сейчас в {@code main} спрос идёт в порядке «строитель → лесоруб → фермер → ремесленник», за ними — роли, нужные только
     * при своей работе (курьер, плавильщик, каменотёс, пастух). Лесоруб и фермер нужны по квотам конфигурации по умолчанию
     * (по одному), строитель — при нехватке кроватей или открытой стройке, ремесленник — при заказах изготовления.
     * Планировщик ({@code WorkforcePlanner}) отдаёт роли сначала по предпочтению, затем жителям без роли по возрастанию UUID.
     * Поэтому:
     * <ul>
     *   <li>ванильный фермер — фермер, на первом обходе;</li>
     *   <li>меньший UUID из троих без профессии — лесоруб, на первом обходе;</li>
     *   <li>средний — строитель, на первом обходе после нехватки кроватей ({@code NO_BUILDER}), до открытия стройки;</li>
     *   <li>больший — ремесленник, на первом обходе после первых заказов изготовления;</li>
     *   <li>курьера нет: еды на складе нет, и правило кормления никого не кормит;</li>
     *   <li>плавильщика, каменотёса и пастуха нет (A27–A29): их сырьё лежит на складе, и заказов им нет.</li>
     * </ul>
     * A23 (роли по объёму заказов) меняет порядок на «строитель → ремесленник → курьер → лесоруб → фермер», а спрос
     * лесорубов и фермеров управляемого поселения считает по объёму их заказов. При слиянии A23 обновить только этот метод:
     * кому какая роль и на каком обходе; кто ходит сам, следует из роли ({@link ExpectedRole#walks()}).
     */
    private static List<ExpectedRole> expectedRoles(Villager vanillaFarmer, List<Villager> plainByUuid) {
        return List.of(
                new ExpectedRole(vanillaFarmer, Profession.FARMER, "vanilla farmer", "on the first scan",
                        progress -> progress.now == FIRST_SCAN),
                new ExpectedRole(plainByUuid.get(0), Profession.LUMBERJACK, "lowest UUID", "on the first scan",
                        progress -> progress.now == FIRST_SCAN),
                new ExpectedRole(plainByUuid.get(1), Profession.BUILDER, "middle UUID", "on the bed shortage before the site",
                        progress -> !progress.decisions.isEmpty() && progress.status.isEmpty()
                                && progress.decisions.stream().allMatch(decision -> decision == HousingRule.Decision.NO_BUILDER)),
                new ExpectedRole(plainByUuid.get(2), Profession.CRAFTER, "highest UUID", "on the first scan after crafting orders",
                        progress -> progress.craftOrdersAt >= 0 && progress.now - progress.craftOrdersAt <= FIRST_SCAN));
    }

    private static Villager resident(List<ExpectedRole> roles, Profession profession) {
        return roles.stream().filter(role -> role.profession() == profession).findFirst().orElseThrow().villager();
    }

    /** Роль жителя — только ожидаемая, без закрепления, и не теряется; первое назначение — в срок {@link ExpectedRole#onTime()}. */
    private static void watchRole(GameTestHelper helper, Progress progress, ExpectedRole expected) {
        var villager = expected.villager();
        var role = CitizenRoles.get(villager).orElse(Profession.UNASSIGNED);
        if (role == Profession.UNASSIGNED) {
            helper.assertTrue(!progress.assignedAt.containsKey(expected.profession()),
                    expected.who() + " lost the role " + expected.profession() + " at tick " + progress.now);
            return;
        }
        helper.assertTrue(role == expected.profession(), expected.who() + ": expected " + expected.profession() + ", got " + role
                + " at tick " + progress.now);
        helper.assertTrue(!CitizenRoles.pinned(villager), expected.who() + ": automatic role must not be pinned");
        if (progress.assignedAt.putIfAbsent(expected.profession(), progress.now) == null) {
            helper.assertTrue(expected.onTime().test(progress), expected.who() + " must become " + expected.profession() + " "
                    + expected.when() + ", got tick " + progress.now + ": decisions " + progress.decisions + ", site " + progress.status
                    + ", crafting orders at " + progress.craftOrdersAt);
        }
    }

    // --- план запросов ---

    /**
     * Проверки каждого пересчёта плана запросов. План считается в том же тике после работы жителей, поэтому {@code cargo} —
     * ровно то, что ремесленник нёс, когда план считался.
     * <ul>
     *   <li>Груз ремесленника (A25): план считает запасом поселения ровно то, что ремесленник несёт.</li>
     *   <li>Склада хватает на весь дом, поэтому к игроку план не обращается ни разу — в том числе пока шерсть для кроватей
     *   в руках ремесленника (находка 1 первой версии теста: план просил нити и красную шерсть).</li>
     *   <li>Хлеб для размножения (A20) — только при свободной кровати (пять кроватей на четырёх жителей) и ровно на пару
     *   ходячих жителей. Пшеницы на складе нет: план заказывает её фермеру, а хлеб ремесленнику не заказывает.</li>
     *   <li>Заказы — только {@link #ORDER_PROFESSIONS}: стекло, уголь, булыжник и шерсть лежат на складе, поэтому заказов
     *   печи (A27), карьера (A28) и шерсти (A29) нет.</li>
     * </ul>
     */
    private static void checkRequests(GameTestHelper helper, Progress progress, VillageRequests.Snapshot snapshot, Map<String, Long> cargo,
                                      long beds, ChestBlockEntity chest) {
        int tick = progress.now;
        var plan = snapshot.plan();
        helper.assertTrue(snapshot.transit().equals(cargo), "The plan must count the crafter's cargo as stock at tick " + tick
                + ": transit " + snapshot.transit() + ", crafter carrying " + cargo);
        helper.assertTrue(plan.player().isEmpty(), "The stock covers the cottage, so the plan must not ask the player at tick " + tick
                + ": " + plan.player() + ", crafter carrying " + cargo + ", chest " + contents(chest));
        helper.assertTrue(plan.orders().stream().allMatch(order -> ORDER_PROFESSIONS.contains(order.profession())),
                "Only the crafter, the lumberjack and the farmer get orders at tick " + tick + ": " + plan.orders());
        if (!cargo.isEmpty()) {
            progress.cargoPasses++;
            progress.cargoItems.addAll(cargo.keySet());
            if (cargo.keySet().stream().anyMatch(WOOL::contains)) progress.woolPasses++;
        }
        long bread = breedingBread(plan);
        long wheat = plan.orders().stream().filter(order -> order.item().key().equals(WHEAT)).mapToLong(WorkOrder::count).sum();
        helper.assertTrue(plan.orders().stream().noneMatch(order -> order.item().key().equals(FeedingRule.BREAD))
                        && plan.orders().stream().filter(order -> order.item().key().equals(WHEAT)).allMatch(order -> order.profession() == Profession.FARMER)
                        && wheat == bread * WHEAT_PER_BREAD,
                "Bread for breeding comes from the farmer's wheat, not from the crafter, at tick " + tick + ": bread " + bread + ", orders " + plan.orders());
        if (bread == 0) return;
        helper.assertTrue(beds == 5 && bread == BREEDING_BREAD, "Bread for breeding only for a free bed and a pair of walking residents"
                + " at tick " + tick + ": bread " + bread + ", beds " + beds);
        if (progress.breadFirstAt < 0) progress.breadFirstAt = tick;
        progress.breadPasses++;
    }

    /** Хлеб для размножения в плане: запрос верхнего уровня владельца {@link NeedPolicy#BREEDING_OWNER}. */
    private static long breedingBread(RequestPlanner.Plan plan) {
        return plan.requests().stream().map(RequestPlanner.Resolution::request)
                .filter(request -> request.requester().equals(NeedPolicy.BREEDING_OWNER) && request.item().key().equals(FeedingRule.BREAD))
                .mapToLong(request -> request.count()).sum();
    }

    // --- окружение ---

    /** Два слоя камня 32×32 и стена высотой 2 по квадрату 7..25 внутри круга территории: жители не уходят с неё. */
    private static void platform(GameTestHelper helper) {
        for (int x = 0; x < 32; x++) for (int z = 0; z < 32; z++) {
            helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
            helper.setBlock(new BlockPos(x, 1, z), Blocks.STONE);
        }
        for (int i = 7; i <= 25; i++) {
            for (int y = 2; y <= 3; y++) {
                helper.setBlock(new BlockPos(i, y, 7), Blocks.STONE);
                helper.setBlock(new BlockPos(i, y, 25), Blocks.STONE);
                helper.setBlock(new BlockPos(7, y, i), Blocks.STONE);
                helper.setBlock(new BlockPos(25, y, i), Blocks.STONE);
            }
        }
    }

    /** Ванильная кровать: изножье в {@code foot}, изголовье южнее; POI HOME регистрирует сама игра. */
    private static void bed(GameTestHelper helper, BlockPos foot) {
        var level = helper.getLevel();
        var absolute = helper.absolutePos(foot);
        var state = Blocks.RED_BED.defaultBlockState().setValue(BedBlock.FACING, Direction.SOUTH);
        level.setBlockAndUpdate(absolute, state.setValue(BedBlock.PART, BedPart.FOOT));
        level.setBlockAndUpdate(absolute.south(), state.setValue(BedBlock.PART, BedPart.HEAD));
    }

    private static Villager villager(GameTestHelper helper, BlockPos pos, ResourceKey<VillagerProfession> profession) {
        var villager = helper.spawn(EntityType.VILLAGER, pos);
        villager.setNoAi(false);
        if (profession != null) {
            villager.setVillagerData(villager.getVillagerData().withProfession(helper.getLevel().registryAccess(), profession));
            villager.setVillagerXp(1);
        }
        return villager;
    }

    private static void fill(ChestBlockEntity chest, Map<String, Integer> items) {
        int slot = 0;
        for (var entry : items.entrySet()) {
            var item = BuiltInRegistries.ITEM.getValue(Identifier.parse(entry.getKey()));
            for (int left = entry.getValue(); left > 0; left -= item.getDefaultMaxStackSize()) {
                chest.setItem(slot++, new ItemStack(item, Math.min(left, item.getDefaultMaxStackSize())));
            }
        }
    }

    /** Ванильные кровати (POI HOME на блоке кровати) в круге территории. */
    private static long beds(ServerLevel level, BlockPos center) {
        return level.getPoiManager().getInRange(type -> type.is(PoiTypes.HOME), center, RADIUS, PoiManager.Occupancy.ANY)
                .filter(record -> level.getBlockState(record.getPos()).is(BlockTags.BEDS)).count();
    }

    /** Камень в объёме дома до первого шага строителя; другие блоки, кроме воздуха, там недопустимы. */
    private static int stoneInVolume(GameTestHelper helper, ResolvedBlueprint cottage, ConstructionSites.Status status) {
        var transform = new BlueprintTransform(status.turns(), status.mirror());
        var blueprint = cottage.blueprint();
        int count = 0;
        for (int y = 0; y < blueprint.sizeY(); y++) {
            for (int z = 0; z < transform.sizeZ(blueprint); z++) {
                for (int x = 0; x < transform.sizeX(blueprint); x++) {
                    var state = helper.getLevel().getBlockState(status.origin().offset(x, y, z));
                    if (state.is(Blocks.STONE)) count++;
                    else helper.assertTrue(state.isAir(), "Unexpected block in the cottage volume: " + state);
                }
            }
        }
        return count;
    }

    /** Каждая клетка дома совпадает с чертежом (без учёта open/occupied/powered: житель мог открыть дверь). */
    private static void assertCottage(GameTestHelper helper, ResolvedBlueprint cottage, ConstructionSites.Status status) {
        var transform = new BlueprintTransform(status.turns(), status.mirror());
        var blueprint = cottage.blueprint();
        for (int y = 0; y < blueprint.sizeY(); y++) {
            for (int z = 0; z < blueprint.sizeZ(); z++) {
                for (int x = 0; x < blueprint.sizeX(); x++) {
                    var target = transform.apply(new Cell(x, y, z), blueprint);
                    var pos = status.origin().offset(target.x(), target.y(), target.z());
                    var expected = cottage.state(blueprint.paletteIndex(x, y, z), transform);
                    var actual = normalized(helper.getLevel().getBlockState(pos), expected);
                    helper.assertTrue(actual == expected, "At " + pos + ": expected " + expected + ", got " + actual);
                }
            }
        }
    }

    private static BlockState normalized(BlockState actual, BlockState expected) {
        var result = actual;
        for (var property : List.of(BlockStateProperties.OPEN, BlockStateProperties.OCCUPIED, BlockStateProperties.POWERED)) {
            if (result.hasProperty(property) && expected.hasProperty(property)) result = result.setValue(property, expected.getValue(property));
        }
        return result;
    }

    /** Все предметы сценария: сундук, инвентари жителей и предметы на земле арены. */
    private static Map<String, Long> totals(GameTestHelper helper, ChestBlockEntity chest, List<Villager> residents) {
        var result = new TreeMap<String, Long>(contents(chest));
        for (var resident : residents) contents(resident.getInventory()).forEach((item, count) -> result.merge(item, count, Long::sum));
        ground(helper).forEach((item, count) -> result.merge(item, count, Long::sum));
        return result;
    }

    private static Map<String, Long> ground(GameTestHelper helper) {
        var result = new TreeMap<String, Long>();
        for (var drop : helper.getLevel().getEntitiesOfClass(ItemEntity.class, helper.getBounds().inflate(2))) {
            var stack = drop.getItem();
            result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
        }
        return result;
    }

    private static Map<String, Long> contents(Container container) {
        var result = new TreeMap<String, Long>();
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (!stack.isEmpty()) result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
        }
        return result;
    }

    /** Оборот склада поселения за все хранимые дни по источникам (ID профессий) и предметам: сдано или взято. */
    private static Map<String, Map<String, Long>> flows(EconomyStatistics statistics, VillageId village, boolean delivered) {
        var result = new TreeMap<String, Map<String, Long>>();
        for (var saved : statistics.saved()) {
            if (!saved.village().equals(village.value())) continue;
            for (var day : saved.days()) {
                for (var entry : delivered ? day.delivered() : day.withdrawn()) {
                    result.computeIfAbsent(entry.source(), ignored -> new TreeMap<>()).merge(entry.item(), entry.count(), Long::sum);
                }
            }
        }
        return result;
    }

    /** {@code left − right} по предметам без нулей. */
    private static Map<String, Long> difference(Map<String, Long> left, Map<String, Long> right) {
        var result = new TreeMap<>(left);
        right.forEach((item, count) -> result.merge(item, -count, Long::sum));
        result.values().removeIf(count -> count == 0);
        return result;
    }

    private static String describe(List<WorkOrder> orders) {
        var parts = new ArrayList<String>();
        for (var order : orders) parts.add(order.item().key() + " ×" + order.count());
        return parts.toString();
    }

    private static void assertRole(GameTestHelper helper, Villager villager, Profession expected, String who) {
        helper.assertTrue(CitizenRoles.get(villager).orElse(null) == expected, who + ": expected " + expected + ", got " + CitizenRoles.get(villager));
    }

    /** Для succeedWhen: любое исключение, кроме проверок Game Test, становится проверкой, а не падением тика сервера. */
    private static void checked(GameTestHelper helper, Runnable body) {
        try {
            body.run();
        } catch (net.minecraft.gametest.framework.GameTestException e) {
            throw e;
        } catch (Throwable e) {
            helper.fail("Unexpected " + e);
        }
    }

    /** Исключения проверок и обычные исключения валят тест сразу; ошибки JVM превращаются в провал теста, а не сервера. */
    private static void guard(GameTestHelper helper, Runnable body) {
        try {
            body.run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable e) {
            helper.fail("Unexpected " + e);
        }
    }
}
