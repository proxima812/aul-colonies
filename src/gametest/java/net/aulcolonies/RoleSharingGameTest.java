package net.aulcolonies;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.citizen.WorkforcePlanner;
import net.aulcolonies.command.AulCommands;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.EconomyStatistics;
import net.aulcolonies.economy.ItemSpec;
import net.aulcolonies.economy.MaterialRequest;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageEconomy;
import net.aulcolonies.integration.fabric.VillageRequests;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.BedPart;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Роли по объёму заказов и совмещение ролей в маленькой деревне (docs/ECONOMY_PLAN.md, задача A23). Каждый сценарий
 * запускает собственную сессию и регистрирует поселение напрямую (docs/TESTING.md, «Изоляция прогона Game Test»).
 * Жители неподвижны (без ИИ): сундук поселения и деревья стоят в пределах досягаемости, поэтому работу выбирает только
 * контроллер, а не блуждание. Защита от частой смены ролей проверяется с игровым интервалом
 * {@link WorkforcePlanner#REASSIGN_INTERVAL_TICKS}.
 */
public final class RoleSharingGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final BlockPos CENTER = new BlockPos(24, 1, 24);
    private static final BlockPos CHEST = new BlockPos(22, 1, 24);
    /** Рабочее место у сундука: до сундука и до обоих деревьев — по два блока. */
    private static final BlockPos WORKER = new BlockPos(24, 1, 24);
    private static final BlockPos OAK = new BlockPos(26, 1, 24);
    private static final BlockPos SPRUCE = new BlockPos(24, 1, 26);
    private static final int TRUNK = 5;
    private static final BlockPos FARMER_AT = new BlockPos(19, 1, 20);
    private static final BlockPos BUILDER_AT = new BlockPos(19, 1, 28);
    /** Изножья четырёх кроватей: на трёх жителей кроватей хватает, план развития решает {@code ENOUGH_BEDS}. */
    private static final List<BlockPos> BEDS = List.of(new BlockPos(29, 1, 18), new BlockPos(30, 1, 18),
            new BlockPos(29, 1, 28), new BlockPos(30, 1, 28));
    private static final int VILLAGE_RADIUS = 10;
    /** Ожидаемо: смена на ремесленника около 250-го тика, обратно через 1200, рубка ели и пересчёт плана — до 1700. */
    private static final int VILLAGE_TICKS = 2400;
    private static final String PLANKS = "minecraft:oak_planks";

    /**
     * Приёмка A23: деревня из трёх работников без единой команды по очереди закрывает заказы брёвен и досок. Роли —
     * с прошлого прохода (как после цикла жилья): лесоруб, фермер, строитель в резерве. Заказы — настоящий план
     * запросов (раз в 100 тиков, через {@link ModBootstrap#tick}) по остаткам склада: ведомость стройки просит
     * 16 дубовых досок, на складе 28 берёзовых брёвен (норма брёвен на трёх жителей), еды нет (заказ фермеру открыт
     * всё время). Ожидается:
     * <ol>
     *   <li>лесоруб рубит дуб по заказу {@code minecraft:oak_log ×4} и сдаёт брёвна; ель не трогает;</li>
     *   <li>план даёт заказ изготовления досок; у лесоруба заказов нет, у фермера есть — планировщик переводит лесоруба
     *   в ремесленники; перед новой работой он сдаёт на склад груз прежней роли (саженцы);</li>
     *   <li>ремесленник делает 16 досок из 4 брёвен; игрок забирает со склада 5 берёзовых брёвен — норма брёвен снова
     *   открыта, но ремесленник становится лесорубом только через интервал защиты от частой смены;</li>
     *   <li>лесоруб рубит ель и закрывает норму; фермер и строитель свои роли не меняют.</li>
     * </ol>
     * Сверка: брёвна, доски и саженцы в мире и в инвентарях сходятся с учётом рецепта и случайного дропа листвы.
     */
    @GameTest(structure = ARENA, maxTicks = VILLAGE_TICKS + 100)
    public void smallVillageTakesTurnsOnLogAndPlankOrdersWithoutCommands(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        // Работы идут только днём: сценарий не должен упереться в вечер общего мира.
        if (level.getDayTime() % 24000 > 11500 - VILLAGE_TICKS - 300) level.setDayTime(1000);
        enclosure(helper);
        tree(helper, OAK, Blocks.OAK_LOG, Blocks.OAK_LEAVES);
        tree(helper, SPRUCE, Blocks.SPRUCE_LOG, Blocks.SPRUCE_LEAVES);
        BEDS.forEach(foot -> bed(helper, foot));
        var chest = chest(helper);
        chest.setItem(0, new ItemStack(Items.BIRCH_LOG, 28));
        var lumberjack = citizen(helper, WORKER, Profession.LUMBERJACK);
        lumberjack.getInventory().setItem(0, new ItemStack(Items.OAK_SAPLING, 4));
        var farmer = citizen(helper, FARMER_AT, Profession.FARMER);
        var builder = citizen(helper, BUILDER_AT, Profession.BUILDER);
        var residents = List.of(lumberjack, farmer, builder);
        var player = new SimpleContainer(9);

        var config = AulConfig.defaults();
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var economy = bootstrap.economy(server).orElseThrow();
        var village = village(helper, VILLAGE_RADIUS);
        var id = village.id();
        session.villages().register(village);
        helper.assertTrue(SettlementContainers.register(level, village, session.warehouses(), helper.absolutePos(CHEST)).outcome().success(),
                "Chest must be registered");
        // Ведомость материалов, как её передаёт стройка (BuildSite.sync). Самой стройки нет: сценарий проверяет
        // распределение ролей, а дом с изготовлением — сквозная приёмка A24.
        economy.submitConstruction(id, List.of(new MaterialRequest("a23/planks", PLANKS, 16, NeedPolicy.CONSTRUCTION_PRIORITY)));
        // Первый пересчёт — сразу: поселение управляемое с первого обхода, иначе лесоруб по квоте срубил бы ближайшую ель.
        var first = economy.requests().evaluate(server, session, economy, village).orElseThrow();
        var board = session.citizens().orders();
        helper.assertTrue(first.population() == 3 && describe(board.orders(id, Profession.LUMBERJACK)).equals(List.of("minecraft:oak_log ×4"))
                        && board.orders(id, Profession.CRAFTER).isEmpty() && foodOrder(board.orders(id, Profession.FARMER)),
                "First plan: oak logs for planks, food for the farmer, birch covers the wood norm: " + board.orders(id));
        var before = totals(helper, chest, residents, player);
        var trees = trees(helper);

        var now = new AtomicInteger();
        var switches = new ArrayList<Switch>();
        var role = new AtomicReference<>(Profession.LUMBERJACK);
        var handoverAt = new AtomicInteger(-1);
        var handoverStage = new AtomicReference<String>();
        var saplingsAt = new AtomicInteger(-1);
        var craftAt = new AtomicInteger(-1);
        var craftOrdersAt = new AtomicInteger(-1);
        var takenAt = new AtomicInteger(-1);
        var logsAgainAt = new AtomicInteger(-1);
        var spruceAt = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        Runnable observe = () -> {
            int tick = now.get();
            var current = CitizenRoles.get(lumberjack).orElse(Profession.UNASSIGNED);
            if (current != role.get()) {
                switches.add(new Switch(tick, role.get(), current));
                role.set(current);
            }
            assertRole(helper, farmer, Profession.FARMER, "farmer with open food orders at tick " + tick);
            assertRole(helper, builder, Profession.BUILDER, "builder in reserve at tick " + tick);
            helper.assertTrue(helper.getBlockState(SPRUCE).is(Blocks.SPRUCE_LOG) || switches.size() == 2,
                    "Spruce matches no order before the wood norm reopens, tick " + tick);
            var stage = stage(session, lumberjack);
            if (handoverAt.get() < 0 && stage.startsWith("HANDOVER")) {
                handoverAt.set(tick);
                handoverStage.set(stage);
            }
            if (handoverAt.get() >= 0 && saplingsAt.get() < 0 && count(chest, Items.OAK_SAPLING) > 0) saplingsAt.set(tick);
            if (craftAt.get() < 0 && (stage.startsWith("FETCH") || stage.startsWith("CRAFT"))) craftAt.set(tick);
            if (craftOrdersAt.get() < 0 && !board.orders(id, Profession.CRAFTER).isEmpty()) craftOrdersAt.set(tick);
            if (takenAt.get() < 0 && count(chest, Items.OAK_PLANKS) >= 16) {
                // Игрок забирает брёвна со склада для своей постройки: норма брёвен снова не закрыта.
                move(chest, Items.BIRCH_LOG, 5, player);
                takenAt.set(tick);
            }
            if (takenAt.get() >= 0 && logsAgainAt.get() < 0 && !board.orders(id, Profession.LUMBERJACK).isEmpty()) logsAgainAt.set(tick);
            if (spruceAt.get() < 0 && count(chest, Items.SPRUCE_LOG) >= 4) spruceAt.set(tick);
        };
        for (int tick = 1; tick <= VILLAGE_TICKS; tick++) {
            int current = tick;
            helper.runAtTickTime(tick, () -> guard(helper, () -> {
                if (finished.get()) return;
                now.set(current);
                bootstrap.tick(server);
                observe.run();
            }));
        }

        helper.succeedWhen(() -> checked(helper, () -> {
            // Конец: обе смены, ель сдана, после этого план пересчитан и прошёл обход жителей.
            helper.assertTrue(switches.size() == 2 && spruceAt.get() >= 0 && now.get() > spruceAt.get() + VillageRequests.INTERVAL_TICKS + 40,
                    "Not finished at tick " + now + ": switches " + switches + ", stage " + stage(session, lumberjack) + ", orders " + board.orders(id)
                            + ", chest " + contents(chest) + ", lumberjack carries " + contents(lumberjack.getInventory()));
            var toCrafter = switches.get(0);
            var back = switches.get(1);
            helper.assertTrue(toCrafter.from() == Profession.LUMBERJACK && toCrafter.to() == Profession.CRAFTER
                    && back.from() == Profession.CRAFTER && back.to() == Profession.LUMBERJACK, "Lumberjack -> crafter -> lumberjack: " + switches);
            helper.assertTrue(craftOrdersAt.get() >= 0 && toCrafter.tick() >= craftOrdersAt.get(),
                    "The switch follows the crafting order: orders at " + craftOrdersAt + ", switch " + toCrafter);
            helper.assertTrue(back.tick() - toCrafter.tick() == WorkforcePlanner.REASSIGN_INTERVAL_TICKS,
                    "The crafter returns exactly after the reassignment interval: " + switches);
            helper.assertTrue(logsAgainAt.get() >= 0 && logsAgainAt.get() + 40 < back.tick(),
                    "Wood orders reopened at " + logsAgainAt + " but the interval kept the crafter until " + back.tick());
            helper.assertTrue("HANDOVER lumberjack".equals(handoverStage.get()) && handoverAt.get() > toCrafter.tick()
                            && saplingsAt.get() >= handoverAt.get() && craftAt.get() > saplingsAt.get(),
                    "Lumberjack cargo must reach the warehouse before crafting: handover " + handoverStage + " at " + handoverAt
                            + ", saplings at " + saplingsAt + ", crafting at " + craftAt);
            // Заказы закрыты: остался только заказ еды, которую в этой деревне некому вырастить. Яблоки из опавшей листвы дуба
            // (случайный дроп) лесоруб сдаёт на склад, и они уменьшают заказ еды: 12 минус яблоки на складе.
            long apples = count(chest, Items.APPLE);
            var food = board.orders(id, Profession.FARMER);
            helper.assertTrue(board.orders(id, Profession.LUMBERJACK).isEmpty() && board.orders(id, Profession.CRAFTER).isEmpty()
                    && food.size() == 1 && food.getFirst().item().equals(NeedPolicy.FOOD_ITEMS) && food.getFirst().count() == 12 - apples,
                    "Only the food order remains (" + apples + " apples on the stock): " + board.orders(id));
            helper.assertTrue(economy.ledger(id).reservations().isEmpty(), "Reservations released: " + economy.ledger(id).reservations());
            helper.assertTrue(count(chest, Items.OAK_PLANKS) == 16 && count(chest, Items.OAK_LOG) == 1 && count(chest, Items.SPRUCE_LOG) == 5
                    && count(chest, Items.BIRCH_LOG) == 23, "Chest: " + contents(chest));
            // Посаженный саженец мог успеть вырасти от случайного тика: тогда на месте дуба снова бревно (рубку подтверждают доски на складе).
            helper.assertTrue((helper.getBlockState(OAK).is(Blocks.OAK_SAPLING) || helper.getBlockState(OAK).is(Blocks.OAK_LOG))
                            && !helper.getBlockState(SPRUCE).is(Blocks.SPRUCE_LOG),
                    "Oak replanted, spruce felled: " + helper.getBlockState(OAK) + ", " + helper.getBlockState(SPRUCE));
            for (var resident : residents) {
                helper.assertTrue(resident.getTags().stream().noneMatch(tag -> tag.startsWith("aul_colonies.handover.")) && !CitizenRoles.pinned(resident),
                        "No pending handover and no pins: " + resident.getTags());
            }
            helper.assertTrue(farmer.getInventory().isEmpty() && builder.getInventory().isEmpty()
                    && count(lumberjack.getInventory(), Items.OAK_LOG) + count(lumberjack.getInventory(), Items.SPRUCE_LOG)
                    + count(lumberjack.getInventory(), Items.OAK_PLANKS) == 0, "Workers keep no cargo: " + contents(lumberjack.getInventory()));
            // Суточная статистика: сданный при смене груз записан на прежнюю роль.
            var delivered = statistics(session, id, true);
            var withdrawn = statistics(session, id, false);
            long saplings = count(chest, Items.OAK_SAPLING);
            helper.assertTrue(delivered.getOrDefault("lumberjack minecraft:oak_log", 0L) == 5 && delivered.getOrDefault("lumberjack minecraft:spruce_log", 0L) == 5
                            && delivered.getOrDefault("lumberjack minecraft:oak_sapling", 0L) == saplings && saplings >= 3
                            && delivered.getOrDefault("crafter minecraft:oak_planks", 0L) == 16 && withdrawn.equals(Map.of("crafter minecraft:oak_log", 4L))
                            && !delivered.containsKey("crafter minecraft:oak_sapling"),
                    "Statistics: delivered " + delivered + ", withdrawn " + withdrawn);
            assertBalanced(helper, before, totals(helper, chest, residents, player), trees, trees(helper));
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Role sharing: first plan {}, crafting order at tick {}, switches {}, handover '{}' at tick {},"
                            + " saplings in chest at tick {} ({}), crafting from tick {}, logs taken at tick {}, wood orders again at tick {},"
                            + " spruce delivered at tick {}, final orders {}", describe(first.plan().orders()), craftOrdersAt.get(), switches,
                    handoverStage.get(), handoverAt.get(), saplingsAt.get(), saplings, craftAt.get(), takenAt.get(), logsAgainAt.get(),
                    spruceAt.get(), describe(board.orders(id)));
            bootstrap.stop(server);
        }));
    }

    /**
     * Сдача груза прежней роли. Фермер с урожаем, семенами, ядовитым картофелем и своим хлебом становится ремесленником
     * (у фермера заказов нет, есть заказ досок). Склад полон: сдача ждёт с причиной, новая работа не начинается. Затем
     * рестарт (новая сессия без памяти работ): незавершённая сдача продолжается по тегу на жителе. Игрок освобождает
     * место — груз фермера уходит на склад, и только после этого ремесленник берёт бревно и делает доски. Хлеб — своя
     * еда жителя — остаётся у него. Сданное записано в статистику на фермера.
     */
    @GameTest(structure = ARENA, maxTicks = 700)
    public void previousRoleCargoReachesTheWarehouseBeforeTheNewWorkAndSurvivesRestart(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        if (level.getDayTime() % 24000 > 11500 - 700 - 300) level.setDayTime(1000);
        floor(helper);
        var chest = chest(helper);
        // Склад полон: в каждой ячейке полная стопка, места нет ни для чего.
        chest.setItem(0, new ItemStack(Items.OAK_LOG, 64));
        for (int slot = 1; slot < chest.getContainerSize(); slot++) chest.setItem(slot, new ItemStack(Items.STONE, 64));
        var worker = citizen(helper, WORKER, Profession.FARMER);
        var inventory = worker.getInventory();
        inventory.setItem(0, new ItemStack(Items.WHEAT, 10));
        inventory.setItem(1, new ItemStack(Items.WHEAT_SEEDS, 5));
        inventory.setItem(2, new ItemStack(Items.POISONOUS_POTATO, 1));
        inventory.setItem(3, new ItemStack(Items.BREAD, 3));
        var player = new SimpleContainer(27);
        var village = village(helper, 8);
        var colony = new AtomicReference<>(new Colony(helper, AulConfig.defaults(), village));
        colony.get().publish(planks(4));
        var before = totals(helper, chest, List.of(worker), player);
        final int restart = 100;
        final int space = 200;

        var handedAt = new AtomicInteger(-1);
        var withdrawnAt = new AtomicInteger(-1);
        var resumedStage = new AtomicReference<String>();
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= 650; tick++) {
            int current = tick;
            helper.runAtTickTime(tick, () -> guard(helper, () -> {
                if (finished.get()) return;
                if (current == restart) {
                    // Перед рестартом: роль уже ремесленник, сдача ждёт места, груз и склад не тронуты.
                    assertRole(helper, worker, Profession.CRAFTER, "reassigned farmer");
                    helper.assertTrue(worker.getTags().contains("aul_colonies.handover.farmer") && !CitizenRoles.pinned(worker),
                            "Pending handover tag: " + worker.getTags());
                    helper.assertTrue(colony.get().stage(worker).equals("HANDOVER farmer: склад полон или недоступен"),
                            "Handover waits for space: " + colony.get().stage(worker));
                    helper.assertTrue(contents(inventory).equals(Map.of("minecraft:wheat", 10L, "minecraft:wheat_seeds", 5L,
                            "minecraft:poisonous_potato", 1L, "minecraft:bread", 3L)), "Cargo still carried: " + contents(inventory));
                    helper.assertTrue(count(chest, Items.OAK_LOG) == 64, "New work must not start before the handover: " + contents(chest));
                    // Рестарт: новая сессия, память работ пуста; тег сдачи хранится на жителе вместе с ролью.
                    colony.set(new Colony(helper, AulConfig.defaults(), village));
                    colony.get().publish(planks(4));
                }
                if (current == space) {
                    helper.assertTrue(resumedStage.get() != null && resumedStage.get().startsWith("HANDOVER farmer"),
                            "The new session resumes the handover from the tag: " + resumedStage);
                    for (int slot = 1; slot <= 10; slot++) player.addItem(chest.removeItemNoUpdate(slot));
                    chest.setChanged();
                }
                colony.get().tick(server);
                var stage = colony.get().stage(worker);
                if (current > restart && resumedStage.get() == null && !stage.equals("none")) resumedStage.set(stage);
                if (handedAt.get() < 0 && count(chest, Items.WHEAT) == 10) handedAt.set(current);
                if (withdrawnAt.get() < 0 && count(chest, Items.OAK_LOG) < 64) withdrawnAt.set(current);
            }));
        }

        helper.succeedWhen(() -> checked(helper, () -> {
            var stage = colony.get().stage(worker);
            helper.assertTrue(count(chest, Items.OAK_PLANKS) == 4 && stage.equals("IDLE"),
                    "Not finished: stage " + stage + ", chest " + contents(chest) + ", carried " + contents(inventory));
            helper.assertTrue(handedAt.get() > space && withdrawnAt.get() > handedAt.get(),
                    "Farm cargo reaches the warehouse first: handed at " + handedAt + ", log taken at " + withdrawnAt);
            helper.assertTrue(contents(inventory).equals(Map.of("minecraft:bread", 3L)), "Only own bread stays: " + contents(inventory));
            helper.assertTrue(worker.getTags().stream().noneMatch(tag -> tag.startsWith("aul_colonies.handover.")), "Tag removed: " + worker.getTags());
            assertRole(helper, worker, Profession.CRAFTER, "crafter");
            helper.assertTrue(colony.get().economy.ledger(village.id()).reservations().isEmpty(), "Reservations released");
            var delivered = statistics(colony.get().session, village.id(), true);
            var withdrawn = statistics(colony.get().session, village.id(), false);
            helper.assertTrue(delivered.equals(Map.of("farmer minecraft:wheat", 10L, "farmer minecraft:wheat_seeds", 5L,
                            "farmer minecraft:poisonous_potato", 1L, "crafter minecraft:oak_planks", 4L))
                            && withdrawn.equals(Map.of("crafter minecraft:oak_log", 1L)),
                    "Handover is counted for the farmer: delivered " + delivered + ", withdrawn " + withdrawn);
            assertBalanced(helper, before, totals(helper, chest, List.of(worker), player), Map.of(), Map.of());
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Role handover: waited before restart, resumed '{}' after restart, cargo handed at tick {},"
                    + " log withdrawn at tick {}, statistics {}", resumedStage.get(), handedAt.get(), withdrawnAt.get(), delivered);
        }));
    }

    /**
     * Бывший курьер сдаёт еду размножения. Курьер без спроса (кормить некого) несёт хлеб и морковь, взятые для поездки,
     * и пшеницу — свою еду. Заказ досок: на первом обходе планировщик переводит его в ремесленники; в памяти контроллера
     * курьер ещё не работал (как после рестарта), поэтому сдачу отмечает сам обход. Хлеб и морковь ванильный житель
     * подбирает сам ({@code #villager_picks_up}), но у курьера это груз: они уходят на склад до изготовления и записаны
     * в статистику на курьера. Пшеница — не еда размножения — остаётся у жителя.
     */
    @GameTest(structure = ARENA, maxTicks = 400)
    public void formerCourierHandsBreedingFoodBackBeforeTheNewWork(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        if (level.getDayTime() % 24000 > 11500 - 400 - 300) level.setDayTime(1000);
        floor(helper);
        var chest = chest(helper);
        chest.setItem(0, new ItemStack(Items.OAK_LOG, 1));
        var worker = citizen(helper, WORKER, Profession.COURIER);
        var inventory = worker.getInventory();
        inventory.setItem(0, new ItemStack(Items.BREAD, 6));
        inventory.setItem(1, new ItemStack(Items.CARROT, 2));
        inventory.setItem(2, new ItemStack(Items.WHEAT, 3));
        var player = new SimpleContainer(1);
        var colony = new Colony(helper, AulConfig.defaults(), village(helper, 8));
        colony.publish(planks(4));
        var before = totals(helper, chest, List.of(worker), player);

        var switchedAt = new AtomicInteger(-1);
        var handoverStage = new AtomicReference<String>();
        var handedAt = new AtomicInteger(-1);
        var withdrawnAt = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= 350; tick++) {
            int current = tick;
            helper.runAtTickTime(tick, () -> guard(helper, () -> {
                if (finished.get()) return;
                colony.tick(server);
                if (switchedAt.get() < 0 && CitizenRoles.get(worker).orElse(null) == Profession.CRAFTER) switchedAt.set(current);
                var stage = colony.stage(worker);
                if (handoverStage.get() == null && stage.startsWith("HANDOVER")) handoverStage.set(stage);
                if (handedAt.get() < 0 && count(chest, Items.BREAD) == 6 && count(chest, Items.CARROT) == 2) handedAt.set(current);
                if (withdrawnAt.get() < 0 && count(chest, Items.OAK_LOG) == 0) withdrawnAt.set(current);
            }));
        }

        helper.succeedWhen(() -> checked(helper, () -> {
            var stage = colony.stage(worker);
            helper.assertTrue(count(chest, Items.OAK_PLANKS) == 4 && stage.equals("IDLE"),
                    "Not finished: stage " + stage + ", chest " + contents(chest) + ", carried " + contents(inventory));
            helper.assertTrue(switchedAt.get() == 40 && !CitizenRoles.pinned(worker),
                    "The courier without demand takes the crafting order at the first scan: " + switchedAt);
            helper.assertTrue("HANDOVER courier".equals(handoverStage.get()) && handedAt.get() > switchedAt.get()
                            && withdrawnAt.get() > handedAt.get(),
                    "Courier food reaches the warehouse before crafting: stage " + handoverStage + ", handed at " + handedAt
                            + ", log taken at " + withdrawnAt);
            helper.assertTrue(contents(inventory).equals(Map.of("minecraft:wheat", 3L)), "Only own wheat stays: " + contents(inventory));
            helper.assertTrue(worker.getTags().stream().noneMatch(tag -> tag.startsWith("aul_colonies.handover.")), "Tag removed: " + worker.getTags());
            assertRole(helper, worker, Profession.CRAFTER, "crafter");
            helper.assertTrue(colony.economy.ledger(colony.village.id()).reservations().isEmpty(), "Reservations released");
            var delivered = statistics(colony.session, colony.village.id(), true);
            var withdrawn = statistics(colony.session, colony.village.id(), false);
            helper.assertTrue(delivered.equals(Map.of("courier minecraft:bread", 6L, "courier minecraft:carrot", 2L,
                            "crafter minecraft:oak_planks", 4L)) && withdrawn.equals(Map.of("crafter minecraft:oak_log", 1L)),
                    "Handover is counted for the courier: delivered " + delivered + ", withdrawn " + withdrawn);
            assertBalanced(helper, before, totals(helper, chest, List.of(worker), player), Map.of(), Map.of());
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Courier handover: reassigned at tick {}, '{}', food handed at tick {},"
                    + " log withdrawn at tick {}, statistics {}", switchedAt.get(), handoverStage.get(), handedAt.get(), withdrawnAt.get(), delivered);
        }));
    }

    /**
     * Закреплённая командой роль не меняется: у закреплённого лесоруба нет заказов, но заказ досок забирает менее важный
     * незакреплённый фермер (тоже без заказов). Фермер сначала сдаёт семена, затем делает доски.
     */
    @GameTest(structure = ARENA, maxTicks = 500)
    public void pinnedRoleStaysWhileAnotherWorkerTakesTheCraftingOrder(GameTestHelper helper) throws CommandSyntaxException {
        var level = helper.getLevel();
        var server = level.getServer();
        if (level.getDayTime() % 24000 > 11500 - 500 - 300) level.setDayTime(1000);
        floor(helper);
        var chest = chest(helper);
        chest.setItem(0, new ItemStack(Items.OAK_LOG, 2));
        var farmer = citizen(helper, WORKER, Profession.FARMER);
        farmer.getInventory().setItem(0, new ItemStack(Items.WHEAT_SEEDS, 3));
        var lumberjack = citizen(helper, new BlockPos(24, 1, 29), Profession.UNASSIGNED);
        var config = AulConfig.defaults();
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        AulCommands.register(dispatcher, bootstrap);
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var village = village(helper, 8);
        var id = village.id();
        session.villages().register(village);
        helper.assertTrue(SettlementContainers.register(level, village, session.warehouses(), helper.absolutePos(CHEST)).outcome().success(),
                "Chest must be registered");
        // Экономика сессии — как на первом тике ModBootstrap; сам план запросов не идёт: заказы публикует тест.
        session.citizens().constructions().restore(server, session.villages(), bootstrap.economy(server).orElseThrow());
        var console = server.createCommandSourceStack().withSuppressedOutput().withLevel(level);
        helper.assertTrue(dispatcher.execute("aul citizen role " + lumberjack.getUUID() + " lumberjack", console) == 1, "Command role");
        helper.assertTrue(CitizenRoles.pinned(lumberjack), "Command role must be pinned");
        var board = session.citizens().orders();
        board.publish(id, "test", List.of());
        var before = totals(helper, chest, List.of(farmer, lumberjack), new SimpleContainer(1));
        var switchedAt = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= 450; tick++) {
            int current = tick;
            helper.runAtTickTime(tick, () -> guard(helper, () -> {
                if (finished.get()) return;
                // Сначала заказов нет: оба работают своими ролями (фермер — в памяти контроллера), затем план просит доски.
                if (current == 100) board.publish(id, "test", List.of(planks(4)));
                session.citizens().tick(server);
                assertRole(helper, lumberjack, Profession.LUMBERJACK, "pinned lumberjack without orders at tick " + current);
                helper.assertTrue(CitizenRoles.pinned(lumberjack), "Pin stays at tick " + current);
                if (current == 99) assertRole(helper, farmer, Profession.FARMER, "farmer before the crafting order");
                if (switchedAt.get() < 0 && CitizenRoles.get(farmer).orElse(null) == Profession.CRAFTER) switchedAt.set(current);
            }));
        }
        helper.succeedWhen(() -> checked(helper, () -> {
            var stage = session.citizens().jobStage(farmer.getUUID()).orElse("none");
            helper.assertTrue(count(chest, Items.OAK_PLANKS) == 4 && stage.equals("IDLE"),
                    "Not finished: farmer stage " + stage + ", chest " + contents(chest) + ", carried " + contents(farmer.getInventory()));
            helper.assertTrue(switchedAt.get() > 100 && switchedAt.get() <= 140 && !CitizenRoles.pinned(farmer),
                    "The unpinned farmer takes the order at the first scan: " + switchedAt);
            helper.assertTrue(count(chest, Items.WHEAT_SEEDS) == 3 && farmer.getInventory().isEmpty(), "Seeds handed over: " + contents(chest));
            helper.assertTrue(session.citizens().jobStage(lumberjack.getUUID()).orElse("none").equals("нет заказов"),
                    "Pinned lumberjack idles: " + session.citizens().jobStage(lumberjack.getUUID()));
            assertBalanced(helper, before, totals(helper, chest, List.of(farmer, lumberjack), new SimpleContainer(1)), Map.of(), Map.of());
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Pinned lumberjack kept its role; farmer reassigned to crafter at tick {}", switchedAt.get());
            bootstrap.stop(server);
        }));
    }

    /**
     * Порядок спроса: курьер важнее лесоруба и фермера. В деревне из двух работников открыты заказы брёвен и еды, а план
     * запросов сообщает, что есть кого и чем кормить: на первом обходе менее важный фермер становится курьером, лесоруб
     * остаётся. Кормить больше некого — курьер становится резервом и возвращается к фермерству только через интервал
     * защиты от частой смены. Будь курьер последним в списке спроса, в такой деревне его не назначили бы никогда: заказы
     * добычи по нормам запаса открыты почти всегда. Сигнал кормления подаётся напрямую, как заказы в соседних сценариях;
     * сам сигнал от плана запросов проверяет {@code CourierGameTest}.
     */
    @GameTest(structure = ARENA, maxTicks = 1400)
    public void courierOutranksGatherersInATwoWorkerVillage(GameTestHelper helper) {
        var server = helper.getLevel().getServer();
        floor(helper);
        var lumberjack = citizen(helper, new BlockPos(20, 1, 22), Profession.LUMBERJACK);
        var farmer = citizen(helper, new BlockPos(28, 1, 22), Profession.FARMER);
        var colony = new Colony(helper, AulConfig.defaults(), village(helper, 8));
        var id = colony.village.id();
        colony.publish(new WorkOrder("test/logs", Profession.LUMBERJACK, ItemSpec.tag("minecraft:logs"), 28, 200, "", "тест"),
                new WorkOrder("test/food", Profession.FARMER, NeedPolicy.FOOD_ITEMS, 8, 300, "", "тест"));
        colony.session.citizens().feedingNeeded(id, true);
        final int fed = 100;
        var switches = new ArrayList<Switch>();
        var role = new AtomicReference<>(Profession.FARMER);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= 1300; tick++) {
            int current = tick;
            helper.runAtTickTime(tick, () -> guard(helper, () -> {
                if (finished.get()) return;
                if (current == fed) colony.session.citizens().feedingNeeded(id, false);
                colony.tick(server);
                assertRole(helper, lumberjack, Profession.LUMBERJACK, "lumberjack with open log orders at tick " + current);
                var now = CitizenRoles.get(farmer).orElse(Profession.UNASSIGNED);
                if (now != role.get()) {
                    switches.add(new Switch(current, role.get(), now));
                    role.set(now);
                }
            }));
        }
        helper.succeedWhen(() -> checked(helper, () -> {
            helper.assertTrue(switches.equals(List.of(new Switch(40, Profession.FARMER, Profession.COURIER),
                            new Switch(40 + WorkforcePlanner.REASSIGN_INTERVAL_TICKS, Profession.COURIER, Profession.FARMER))),
                    "Farmer -> courier at the first scan, back after the interval: " + switches);
            helper.assertTrue(!CitizenRoles.pinned(farmer) && !CitizenRoles.pinned(lumberjack), "Roles come from the planner");
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Courier before gatherers: switches {}, feeding signal off at tick {}", switches, fed);
        }));
    }

    /**
     * Плавильщик (A27) тоже важнее лесоруба и фермера: в деревне из двух работников при открытых заказах брёвен и еды
     * заказ печи на первом обходе забирает менее важный фермер, лесоруб остаётся. Печи на арене нет — плавильщик ждёт
     * с причиной; сценарий проверяет только порядок спроса, работу плавильщика — его собственные проверки.
     */
    @GameTest(structure = ARENA, maxTicks = 200)
    public void smelterOutranksGatherersInATwoWorkerVillage(GameTestHelper helper) {
        var server = helper.getLevel().getServer();
        floor(helper);
        var lumberjack = citizen(helper, new BlockPos(20, 1, 22), Profession.LUMBERJACK);
        var farmer = citizen(helper, new BlockPos(28, 1, 22), Profession.FARMER);
        var colony = new Colony(helper, AulConfig.defaults(), village(helper, 8));
        colony.publish(new WorkOrder("test/logs", Profession.LUMBERJACK, ItemSpec.tag("minecraft:logs"), 28, 200, "", "тест"),
                new WorkOrder("test/food", Profession.FARMER, NeedPolicy.FOOD_ITEMS, 8, 300, "", "тест"),
                new WorkOrder("test/glass", Profession.SMELTER, ItemSpec.item("minecraft:glass"), 8, 100, "minecraft:glass", "тест"));
        var switchedAt = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= 120; tick++) {
            int current = tick;
            helper.runAtTickTime(tick, () -> guard(helper, () -> {
                if (finished.get()) return;
                colony.tick(server);
                assertRole(helper, lumberjack, Profession.LUMBERJACK, "lumberjack with open log orders at tick " + current);
                if (switchedAt.get() < 0 && CitizenRoles.get(farmer).orElse(null) == Profession.SMELTER) switchedAt.set(current);
            }));
        }
        helper.succeedWhen(() -> checked(helper, () -> {
            helper.assertTrue(switchedAt.get() == 40 && !CitizenRoles.pinned(farmer),
                    "Farmer -> smelter at the first scan: " + switchedAt + ", farmer " + CitizenRoles.get(farmer));
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Smelter before gatherers: farmer became smelter at tick {}, stage '{}'",
                    switchedAt.get(), colony.stage(farmer));
        }));
    }

    /**
     * Неуправляемое поселение (план ни разу не публиковался): спрос лесорубов и фермеров — квоты конфигурации (здесь 2 и 1),
     * ограниченные населением (R2: при 4 взрослых — один лесоруб), ремесленник и строитель без спроса не назначаются. После первой публикации без заказов поселение
     * управляемое: имеющиеся работники остаются резервом, жителю без роли работы не находится.
     */
    @GameTest(structure = ARENA, maxTicks = 300)
    public void unmanagedVillageKeepsConfigQuotasAndManagedVillageWithoutOrdersAssignsNobody(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        floor(helper);
        var residents = new ArrayList<Villager>();
        for (int i = 0; i < 4; i++) residents.add(citizen(helper, new BlockPos(20 + 2 * i, 1, 22), null));
        var defaults = AulConfig.defaults();
        var config = new AulConfig(AulConfig.SCHEMA_VERSION, defaults.general(), defaults.villages(), new AulConfig.Citizens(true, 20, 2, 1, 1, 1),
                defaults.economy(), defaults.construction());
        var colony = new Colony(helper, config, village(helper, 8));
        var id = colony.village.id();
        var assigned = new AtomicReference<Map<UUID, Profession>>();
        var scans = new AtomicInteger();
        for (int tick = 1; tick <= 240; tick++) {
            int current = tick;
            helper.runAtTickTime(tick, () -> guard(helper, () -> {
                if (current == 121) colony.publish();
                colony.tick(server);
                if (current % 40 != 0) return;
                helper.assertTrue(colony.session.citizens().orders().managed(id) == current > 120, "Managed only after the publication");
                var roles = new TreeMap<Profession, Integer>();
                var byCitizen = new HashMap<UUID, Profession>();
                for (var resident : residents) {
                    var role = CitizenRoles.get(resident).orElse(Profession.UNASSIGNED);
                    roles.merge(role, 1, Integer::sum);
                    byCitizen.put(resident.getUUID(), role);
                }
                // R2: квота конфигурации — только верх; при 4 взрослых действует один лесоруб (один на 4 взрослых).
                helper.assertTrue(roles.equals(Map.of(Profession.LUMBERJACK, 1, Profession.FARMER, 1, Profession.UNASSIGNED, 2)),
                        "Quotas 1 lumberjack (R2: 4 adults) + 1 farmer at tick " + current + ": " + roles);
                if (assigned.get() == null) assigned.set(byCitizen);
                helper.assertTrue(assigned.get().equals(byCitizen), "Nobody switches at tick " + current + ": " + byCitizen);
                scans.incrementAndGet();
            }));
        }
        // Три обхода до публикации (40, 80, 120) и три после (160, 200, 240).
        helper.succeedWhen(() -> helper.assertTrue(scans.get() == 6, "Scans checked: " + scans));
    }

    // --- окружение ---

    private record Switch(int tick, Profession from, Profession to) {}

    /** Сессия без ModBootstrap: поселение, его сундук и экономика, привязанная как на первом тике сессии. */
    private static final class Colony {
        final ServerSession session;
        final VillageEconomy economy;
        final Village village;

        Colony(GameTestHelper helper, AulConfig config, Village village) {
            this.session = new ServerSession(config);
            this.village = village;
            session.villages().register(village);
            var level = helper.getLevel();
            if (level.getBlockState(helper.absolutePos(CHEST)).is(Blocks.CHEST)) {
                helper.assertTrue(SettlementContainers.register(level, village, session.warehouses(), helper.absolutePos(CHEST)).outcome().success(),
                        "Chest must be registered");
            }
            this.economy = new VillageEconomy(session.reservations());
            session.citizens().constructions().restore(level.getServer(), session.villages(), economy);
        }

        void publish(WorkOrder... orders) { session.citizens().orders().publish(village.id(), "test", List.of(orders)); }

        void tick(MinecraftServer server) { session.citizens().tick(server); }

        String stage(Villager villager) { return session.citizens().jobStage(villager.getUUID()).orElse("none"); }
    }

    private static WorkOrder planks(long count) {
        return new WorkOrder("test/planks", Profession.CRAFTER, ItemSpec.item(PLANKS), count, 100, PLANKS, "тест");
    }

    private static Village village(GameTestHelper helper, int radius) {
        var center = helper.absolutePos(CENTER);
        return new Village(VillageId.create(), new VillageLocation(helper.getLevel().dimension().identifier().toString(),
                center.getX(), center.getY(), center.getZ()), radius, Set.of(), VillageState.ACTIVE, 0);
    }

    /** Неподвижный житель с ролью прошлого прохода ({@code null} — без роли); роль не закреплена. */
    private static Villager citizen(GameTestHelper helper, BlockPos pos, Profession role) {
        var villager = helper.spawn(EntityType.VILLAGER, pos);
        villager.setNoAi(true);
        if (role != null) CitizenRoles.set(villager, role);
        return villager;
    }

    private static ChestBlockEntity chest(GameTestHelper helper) {
        helper.setBlock(CHEST, Blocks.CHEST);
        return (ChestBlockEntity) helper.getLevel().getBlockEntity(helper.absolutePos(CHEST));
    }

    /** Каменный пол 16×16 вокруг рабочего места. */
    private static void floor(GameTestHelper helper) {
        for (int x = 16; x < 32; x++) for (int z = 16; z < 32; z++) helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
    }

    /** Пол и стена в два блока вокруг территории: чужие жители не заходят, численность и нормы плана постоянны. */
    private static void enclosure(GameTestHelper helper) {
        for (int x = 13; x <= 35; x++) {
            for (int z = 13; z <= 35; z++) {
                helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
                if (x == 13 || x == 35 || z == 13 || z == 35) {
                    helper.setBlock(new BlockPos(x, 1, z), Blocks.STONE);
                    helper.setBlock(new BlockPos(x, 2, z), Blocks.STONE);
                }
            }
        }
    }

    /** Ствол из {@link #TRUNK} брёвен на земле и лист над ним: лесоруб считает это деревом. */
    private static void tree(GameTestHelper helper, BlockPos base, Block log, Block leaves) {
        helper.setBlock(base.below(), Blocks.DIRT);
        for (int y = 0; y < TRUNK; y++) helper.setBlock(base.above(y), log);
        helper.setBlock(base.above(TRUNK), leaves.defaultBlockState().setValue(LeavesBlock.DISTANCE, 1));
    }

    /** Ванильная кровать: изножье в {@code foot}, изголовье южнее; POI HOME регистрирует сама игра. */
    private static void bed(GameTestHelper helper, BlockPos foot) {
        var level = helper.getLevel();
        var absolute = helper.absolutePos(foot);
        var state = Blocks.RED_BED.defaultBlockState().setValue(BedBlock.FACING, Direction.SOUTH);
        level.setBlockAndUpdate(absolute, state.setValue(BedBlock.PART, BedPart.FOOT));
        level.setBlockAndUpdate(absolute.south(), state.setValue(BedBlock.PART, BedPart.HEAD));
    }

    /** Блоки обоих деревьев: брёвна и саженцы — как предметы, листва — отдельно (её дроп случаен). */
    private static Map<String, Long> trees(GameTestHelper helper) {
        var result = new TreeMap<String, Long>();
        for (var base : List.of(OAK, SPRUCE)) {
            for (int y = 0; y <= TRUNK; y++) {
                var state = helper.getBlockState(base.above(y));
                if (state.isAir()) continue;
                result.merge(BuiltInRegistries.ITEM.getKey(state.getBlock().asItem()).toString(), 1L, Long::sum);
            }
        }
        return result;
    }

    /** Все предметы сценария: сундук, инвентари жителей, «игрок» и предметы на земле арены. */
    private static Map<String, Long> totals(GameTestHelper helper, Container chest, List<Villager> residents, Container player) {
        var result = new TreeMap<String, Long>(contents(chest));
        for (var resident : residents) contents(resident.getInventory()).forEach((item, count) -> result.merge(item, count, Long::sum));
        contents(player).forEach((item, count) -> result.merge(item, count, Long::sum));
        for (var drop : helper.getLevel().getEntitiesOfClass(ItemEntity.class, helper.getBounds().inflate(2))) {
            var stack = drop.getItem();
            result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
        }
        return result;
    }

    /**
     * Сверка: (предметы + брёвна и саженцы деревьев) после = до + рецепт досок (−4 бревна, +16 досок, если доски
     * сделаны из 4 брёвен) + дроп срубленной листвы. Дроп листвы случаен, поэтому для саженцев, палок и яблок проверяется
     * только предел: не больше, чем могли дать срубленные листья; остальные предметы сходятся точно.
     */
    private static void assertBalanced(GameTestHelper helper, Map<String, Long> itemsBefore, Map<String, Long> itemsAfter,
                                       Map<String, Long> blocksBefore, Map<String, Long> blocksAfter) {
        var before = new TreeMap<>(itemsBefore);
        blocksBefore.forEach((item, count) -> { if (!item.endsWith("_leaves")) before.merge(item, count, Long::sum); });
        var after = new TreeMap<>(itemsAfter);
        blocksAfter.forEach((item, count) -> { if (!item.endsWith("_leaves")) after.merge(item, count, Long::sum); });
        long oakLeaves = blocksBefore.getOrDefault("minecraft:oak_leaves", 0L) - blocksAfter.getOrDefault("minecraft:oak_leaves", 0L);
        long spruceLeaves = blocksBefore.getOrDefault("minecraft:spruce_leaves", 0L) - blocksAfter.getOrDefault("minecraft:spruce_leaves", 0L);
        var crafted = after.getOrDefault(PLANKS, 0L) - before.getOrDefault(PLANKS, 0L);
        helper.assertTrue(crafted >= 0 && crafted % 4 == 0, "Planks come only from the oak planks recipe: " + crafted);
        var expected = new TreeMap<String, Long>();
        if (crafted > 0) {
            expected.put(PLANKS, crafted);
            expected.put("minecraft:oak_log", -crafted / 4);
        }
        var limits = Map.of("minecraft:oak_sapling", oakLeaves, "minecraft:spruce_sapling", spruceLeaves,
                "minecraft:stick", 2 * (oakLeaves + spruceLeaves), "minecraft:apple", oakLeaves);
        var keys = new TreeSet<>(before.keySet());
        keys.addAll(after.keySet());
        for (var item : keys) {
            long delta = after.getOrDefault(item, 0L) - before.getOrDefault(item, 0L);
            if (limits.containsKey(item)) {
                helper.assertTrue(delta >= 0 && delta <= limits.get(item), item + " beyond leaf drops: delta " + delta + ", before " + before + ", after " + after);
            } else {
                helper.assertTrue(delta == expected.getOrDefault(item, 0L), item + ": delta " + delta + ", expected " + expected.getOrDefault(item, 0L)
                        + "; before " + before + ", after " + after);
            }
        }
    }

    /** Записи суточной статистики поселения: «источник предмет» → количество за все дни. */
    private static Map<String, Long> statistics(ServerSession session, VillageId village, boolean delivered) {
        var result = new TreeMap<String, Long>();
        for (var saved : session.warehouses().statistics().saved()) {
            if (!saved.village().equals(village.value())) continue;
            for (var day : saved.days()) {
                for (EconomyStatistics.Entry entry : delivered ? day.delivered() : day.withdrawn()) {
                    result.merge(entry.source() + " " + entry.item(), entry.count(), Long::sum);
                }
            }
        }
        return result;
    }

    private static boolean foodOrder(List<WorkOrder> orders) {
        return orders.size() == 1 && orders.getFirst().item().equals(NeedPolicy.FOOD_ITEMS) && orders.getFirst().count() == 12;
    }

    private static List<String> describe(List<WorkOrder> orders) {
        return orders.stream().map(order -> order.item().key() + " ×" + order.count()).toList();
    }

    private static String stage(ServerSession session, Villager villager) {
        return session.citizens().jobStage(villager.getUUID()).orElse("none");
    }

    private static void move(Container from, Item item, int count, Container to) {
        int left = count;
        for (int slot = 0; slot < from.getContainerSize() && left > 0; slot++) {
            var stack = from.getItem(slot);
            if (!stack.is(item)) continue;
            int taken = Math.min(left, stack.getCount());
            var rest = to instanceof SimpleContainer simple ? simple.addItem(stack.split(taken)) : ItemStack.EMPTY;
            if (!rest.isEmpty()) throw new IllegalStateException("Player container is full");
            left -= taken;
        }
        from.setChanged();
    }

    private static long count(Container container, Item item) {
        long count = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (stack.is(item)) count += stack.getCount();
        }
        return count;
    }

    private static Map<String, Long> contents(Container container) {
        var result = new TreeMap<String, Long>();
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (!stack.isEmpty()) result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
        }
        return result;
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
