package net.aulcolonies;

import com.mojang.brigadier.CommandDispatcher;
import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.command.AulCommands;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.construction.Cell;
import net.aulcolonies.construction.HousingRule;
import net.aulcolonies.construction.ResolvedBlueprint;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.ConstructionSites;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageDevelopment;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Роли по спросу и полный цикл жилья через настоящий периодический путь {@link ModBootstrap#tick}, как в игре.
 *
 * <p>Колокола на арене нет намеренно: настоящая сессия мода тоже тикает в тестовом сервере и раз в 200 тиков
 * пересканирует загруженные чанки; с колоколом, жителями и кроватями она зарегистрировала бы арену как свою деревню,
 * и жителями управляли бы две сессии. Поселение тестовой сессии регистрируется напрямую, как в других тестах.
 */
public final class HousingCycleGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final String COTTAGE = VillageDevelopment.BLUEPRINT;
    /**
     * Игровой интервал плана развития (1200): нехватка — на 1200, стройка — на 2400, дом готов до 4800, следующая проверка —
     * {@code ENOUGH_BEDS}. Запас — ещё две проверки. Тестовый сервер тикает без ограничения скорости, ускорение не нужно.
     */
    private static final int CYCLE_TICKS = VillageDevelopment.INTERVAL_TICKS * 6 + 200;
    private static final BlockPos CENTER = new BlockPos(16, 2, 16);
    private static final int RADIUS = 14;
    private static final BlockPos CHEST = new BlockPos(16, 2, 9);

    /**
     * Жителей четверо, кроватей три. Без единой команды: план развития находит нехватку кроватей ({@code NO_BUILDER}) →
     * планировщик рабочей силы делает строителем жителя без роли → план выбирает участок и начинает {@code small_cottage}
     * → строитель возводит дом из ровно нужных материалов зарегистрированного сундука → две новые кровати →
     * {@code ENOUGH_BEDS}. Проверяются каждая клетка дома, кровати, роли (ванильный фермер — фермер, nitwit без роли,
     * строитель без спроса сохраняет роль) и сумма предметов.
     */
    @GameTest(structure = ARENA, maxTicks = CYCLE_TICKS + 100, skyAccess = true)
    public void villageAssignsBuilderBuildsCottageAndReachesEnoughBedsWithoutCommands(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        // Строитель работает только днём: длинный сценарий не должен упереться в вечер общего мира.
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
        var center = helper.absolutePos(CENTER);
        var village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                center.getX(), center.getY(), center.getZ()), RADIUS, Set.of(), VillageState.ACTIVE, 0);
        session.villages().register(village);
        helper.assertTrue(SettlementContainers.register(level, village, session.warehouses(), helper.absolutePos(CHEST)).outcome().success(),
                "Chest must be registered");
        var chest = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(CHEST));
        var cottage = BlueprintLibrary.load(server.getResourceManager()).blueprints().get(COTTAGE);
        helper.assertTrue(cottage != null, "Missing " + COTTAGE);
        fill(chest, cottage.materials().items());

        // Ванильный фермер, nitwit и лесоруб прошлого прохода стоят на месте (без ИИ); строителем может стать только
        // обычный житель с ИИ — ему нужно ходить к складу и площадке.
        var farmer = villager(helper, new BlockPos(12, 2, 23), VillagerProfession.FARMER, false);
        var nitwit = villager(helper, new BlockPos(16, 2, 23), VillagerProfession.NITWIT, false);
        var lumberjack = villager(helper, new BlockPos(20, 2, 23), null, false);
        CitizenRoles.set(lumberjack, Profession.LUMBERJACK);
        var builder = villager(helper, new BlockPos(23, 2, 16), null, true);
        var residents = List.of(farmer, nitwit, lumberjack, builder);
        var before = totals(helper, chest, residents);
        long bedsBefore = beds(level, center);
        helper.assertTrue(bedsBefore == 3, "Three vanilla beds expected, got " + bedsBefore);

        var now = new AtomicInteger();
        var decisions = new ArrayList<HousingRule.Decision>();
        var lastPlan = new AtomicReference<VillageDevelopment.Plan>();
        var builderAssignedAt = new AtomicInteger(-1);
        var site = new AtomicReference<ConstructionSites.Status>();
        var siteAt = new AtomicInteger(-1);
        var stone = new AtomicInteger(-1);
        var doneAt = new AtomicInteger(-1);
        var enoughAt = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        Runnable observe = () -> {
            var status = session.citizens().constructions().status(level, village.id());
            if (builderAssignedAt.get() < 0 && CitizenRoles.get(builder).orElse(null) == Profession.BUILDER) {
                // Строитель появляется только по спросу: после первой проверки плана и до начала стройки.
                helper.assertTrue(!decisions.isEmpty() && decisions.stream().allMatch(decision -> decision == HousingRule.Decision.NO_BUILDER)
                                && status.isEmpty(),
                        "Builder must be assigned on housing demand, decisions " + decisions + ", site " + status);
                helper.assertTrue(!CitizenRoles.pinned(builder), "Automatic role must not be pinned");
                builderAssignedAt.set(now.get());
            }
            if (doneAt.get() < 0 && status.isPresent() && status.get().state() == ConstructionSites.State.DONE) doneAt.set(now.get());
            var plan = development.plan(village.id()).orElse(null);
            if (plan == null || plan == lastPlan.get()) return;
            lastPlan.set(plan);
            decisions.add(plan.decision());
            var input = plan.input();
            switch (plan.decision()) {
                case NO_BUILDER -> {
                    helper.assertTrue(site.get() == null && builderAssignedAt.get() < 0, "NO_BUILDER only before the builder: " + decisions);
                    helper.assertTrue(input.territoryLoaded() && input.residents() == 4 && input.beds() == 3 && input.freeBeds() == -1
                            && plan.detail().contains("планировщик"), "First decision must see the bed shortage: " + plan);
                    assertRole(helper, builder, Profession.UNASSIGNED, "builder before the demand");
                    assertRole(helper, farmer, Profession.FARMER, "vanilla farmer");
                    assertRole(helper, lumberjack, Profession.LUMBERJACK, "lumberjack");
                    assertRole(helper, nitwit, Profession.UNASSIGNED, "nitwit");
                }
                case BUILD -> {
                    helper.assertTrue(builderAssignedAt.get() >= 0 && site.get() == null && decisions.getFirst() == HousingRule.Decision.NO_BUILDER,
                            "BUILD must follow the automatic builder: " + decisions);
                    helper.assertTrue(input.residents() == 4 && input.beds() == 3 && plan.detail().contains("начата"), "Cottage must start: " + plan);
                    var started = status.orElseThrow();
                    helper.assertTrue(started.state() == ConstructionSites.State.ACTIVE && started.blueprint().equals(COTTAGE),
                            "Housing site must be open: " + started);
                    site.set(started);
                    siteAt.set(now.get());
                    // Строитель ещё не сделал ни шага: всё, что не воздух в объёме дома, — камень арены.
                    stone.set(stoneInVolume(helper, cottage, started));
                }
                case SITE_OPEN -> helper.assertTrue(site.get() != null && doneAt.get() < 0, "SITE_OPEN only while building: " + decisions);
                case ENOUGH_BEDS -> {
                    helper.assertTrue(doneAt.get() >= 0, "ENOUGH_BEDS only after the cottage: " + decisions);
                    helper.assertTrue(input.residents() == 4 && input.beds() == 5 && input.freeBeds() == 1, "Two new beds expected: " + plan);
                    if (enoughAt.get() < 0) enoughAt.set(now.get());
                }
                default -> helper.fail("Unexpected decision " + plan + ", history " + decisions);
            }
        };
        for (int tick = 1; tick <= CYCLE_TICKS; tick++) {
            int current = tick;
            helper.runAtTickTime(tick, () -> guard(helper, () -> {
                if (finished.get()) return;
                now.set(current);
                bootstrap.tick(server);
                observe.run();
            }));
        }

        helper.succeedWhen(() -> checked(helper, () -> {
            // Последняя проверка — после ENOUGH_BEDS и ещё одного обхода жителей; строитель успел сдать остаток на склад.
            helper.assertTrue(enoughAt.get() >= 0 && now.get() > enoughAt.get() + 40,
                    "Cycle not finished: decisions " + decisions + ", builder at " + builderAssignedAt + ", site " + site.get()
                            + ", done at " + doneAt + ", status " + session.citizens().constructions().status(level, village.id())
                            + ", builder " + builder.blockPosition() + " " + CitizenRoles.get(builder) + " carrying " + contents(builder.getInventory()));
            var finalSite = session.citizens().constructions().status(level, village.id()).orElseThrow();
            helper.assertTrue(finalSite.state() == ConstructionSites.State.DONE && finalSite.id().equals(site.get().id()),
                    "The cottage must be done and no new site opened: " + finalSite);
            assertCottage(helper, cottage, finalSite);
            helper.assertTrue(beds(level, center) == bedsBefore + 2, "Two beds must appear, got " + beds(level, center));
            // Строитель без спроса сохраняет роль; ванильный фермер — фермер, nitwit без роли, никто не закреплён.
            assertRole(helper, builder, Profession.BUILDER, "builder after the cottage");
            assertRole(helper, farmer, Profession.FARMER, "vanilla farmer");
            assertRole(helper, lumberjack, Profession.LUMBERJACK, "lumberjack");
            assertRole(helper, nitwit, Profession.UNASSIGNED, "nitwit");
            // Сверка: до = после + стоимость дома − булыжник из камня арены, который строитель сломал под фундамент.
            helper.assertTrue(stone.get() > 0, "The cottage replaces the top stone layer of the arena");
            var expected = new TreeMap<>(before);
            cottage.materials().items().forEach((item, count) -> expected.merge(item, -(long) count, Long::sum));
            expected.merge("minecraft:cobblestone", (long) stone.get(), Long::sum);
            expected.values().removeIf(count -> count == 0);
            var after = totals(helper, chest, residents);
            helper.assertTrue(after.equals(expected), "Items must balance: expected " + expected + ", got " + after);
            helper.assertTrue(contents(chest).equals(Map.of("minecraft:cobblestone", (long) stone.get())),
                    "Chest must hold only the cobblestone of the broken stone: " + contents(chest));
            for (var resident : residents) {
                helper.assertTrue(resident.getInventory().isEmpty(), "Inventories must be empty: " + contents(resident.getInventory()));
            }
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Housing cycle without commands: builder assigned at tick {}, site {} at tick {}"
                            + " (origin {}, rotation {}, stone replaced {}), done at tick {}, ENOUGH_BEDS at tick {}, decisions {}",
                    builderAssignedAt.get(), finalSite.id(), siteAt.get(), finalSite.origin(), finalSite.turns() * 90, stone.get(),
                    doneAt.get(), enoughAt.get(), decisions);
            bootstrap.stop(server);
        }));
    }

    /**
     * Закрепление и защита от дёрганья: роль из команды не меняется планировщиком, {@code auto} отдаёт жителя
     * планировщику (переназначение из избытка), а второе переназначение внутри интервала не происходит.
     */
    @GameTest(structure = ARENA, maxTicks = 420)
    public void commandPinsRoleAndAutoHandsTheCitizenBackToThePlanner(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        for (int x = 0; x < 8; x++) for (int z = 0; z < 8; z++) helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
        var config = AulConfig.defaults();
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        AulCommands.register(dispatcher, bootstrap);
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var center = helper.absolutePos(new BlockPos(3, 1, 3));
        var village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                center.getX(), center.getY(), center.getZ()), 9, Set.of(), VillageState.ACTIVE, 0);
        session.villages().register(village);
        var pinned = villager(helper, new BlockPos(2, 1, 2), null, false);
        var other = villager(helper, new BlockPos(4, 1, 2), null, false);
        var nitwit = villager(helper, new BlockPos(3, 1, 5), VillagerProfession.NITWIT, false);
        var console = server.createCommandSourceStack().withSuppressedOutput().withLevel(level);
        for (int tick = 1; tick <= 400; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> guard(helper, () -> {
                bootstrap.tick(server);
                switch (now) {
                    case 1 -> {
                        helper.assertTrue(execute(dispatcher, "aul citizen role " + pinned.getUUID() + " builder", console) == 1, "Command role");
                        helper.assertTrue(CitizenRoles.pinned(pinned), "Command role must be pinned");
                    }
                    case 41 -> {
                        // Строителю нет спроса, фермеров не хватает, но закреплённая роль не меняется.
                        assertRole(helper, pinned, Profession.BUILDER, "pinned builder");
                        assertRole(helper, other, Profession.LUMBERJACK, "free citizen by priority");
                        assertRole(helper, nitwit, Profession.UNASSIGNED, "nitwit");
                        helper.assertTrue(execute(dispatcher, "aul citizen role " + pinned.getUUID() + " wizard", console) == 0, "Unknown role");
                        helper.assertTrue(execute(dispatcher, "aul citizen role " + pinned.getUUID() + " auto", console) == 1, "Auto");
                        helper.assertTrue(!CitizenRoles.pinned(pinned) && CitizenRoles.get(pinned).orElse(null) == Profession.BUILDER,
                                "Auto removes the pin and keeps the role until the planner decides");
                    }
                    case 81 -> {
                        // Планировщик переводит лишнего строителя к фермерам: одна смена за проход.
                        assertRole(helper, pinned, Profession.FARMER, "unpinned surplus builder");
                        assertRole(helper, other, Profession.LUMBERJACK, "lumberjack");
                        helper.assertTrue(!CitizenRoles.pinned(pinned), "Planner roles stay unpinned");
                        // План развития нашёл нехватку жилья: строитель нужнее фермера, но интервал после смены не прошёл.
                        session.citizens().housingNeeded(village.id(), true);
                    }
                    case 121, 201, 281, 361 -> {
                        assertRole(helper, pinned, Profession.FARMER, "no second reassignment inside the interval");
                        assertRole(helper, other, Profession.LUMBERJACK, "lumberjack");
                        assertRole(helper, nitwit, Profession.UNASSIGNED, "nitwit");
                    }
                    case 400 -> {
                        bootstrap.stop(server);
                        helper.succeed();
                    }
                    default -> {}
                }
            }));
        }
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

    private static Villager villager(GameTestHelper helper, BlockPos pos, ResourceKey<VillagerProfession> profession, boolean ai) {
        var villager = helper.spawn(EntityType.VILLAGER, pos);
        villager.setNoAi(!ai);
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

    private static void assertRole(GameTestHelper helper, Villager villager, Profession expected, String who) {
        helper.assertTrue(CitizenRoles.get(villager).orElse(null) == expected, who + ": expected " + expected + ", got " + CitizenRoles.get(villager));
    }

    private static int execute(CommandDispatcher<CommandSourceStack> dispatcher, String command, CommandSourceStack source) {
        try { return dispatcher.execute(command, source); }
        catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) { throw new IllegalStateException(command, e); }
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
