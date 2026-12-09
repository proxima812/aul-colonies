package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintPlacer;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.construction.PlacementStage;
import net.aulcolonies.construction.ResolvedBlueprint;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.ConstructionSites;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageEconomy;
import net.aulcolonies.village.Village;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Несколько строителей на одной стройке (R4, 2026-12-09): деревня из двенадцати взрослых без ролей, квота строителей два,
 * дом {@code family_house} со склада. Роли строителям назначает настоящий планировщик рабочей силы по спросу
 * {@code BuildSite.buildersWanted}; строители одного этапа берут разные шаги ({@code BuildSite.next(level, villager)}).
 *
 * <p>Жители без роли стоят на месте (без ИИ), ИИ включается тому, кто получил роль строителя. Контроллер жителей тикает
 * сам сценарий (как в {@code BuilderGameTest}), поэтому порядок «шаг контроллера → наблюдение за блоками» фиксирован.
 *
 * <p>Как видно, что блоки ставят двое. Один строитель делает действие не чаще чем раз в {@code ACTION_TICKS + 1 = 4} тика
 * (таймер {@code ACTION_TICKS} между блоками), поэтому два разных блока, появившихся с разницей не больше трёх тиков, поставили
 * разные строители. Блок появляется ровно один раз — значит, они ставили разные клетки.
 */
public final class MultiBuilderGameTest {
    private static final String HOUSE = "aul_colonies:family_house";
    private static final int VILLAGERS = 12;
    private static final int TICKS = 7000;
    private static final BlockPos ORIGIN = new BlockPos(26, ColonyArena.GROUND, 26);
    private static final BlockPos CHEST = new BlockPos(40, ColonyArena.GROUND, 32);
    private static final int RADIUS = 20;
    /** Не больше стольких тиков между блоками разных строителей считаем одновременной работой (один строитель — не чаще раза в 4). */
    private static final int SIMULTANEOUS = 3;

    /**
     * Дом на 4 кровати строят два строителя: планировщик назначает ровно двух (квота), они ставят разные блоки одного этапа
     * одновременно, навесные блоки (факелы, двери, кровати) не появляются, пока не стоят все несущие, дом достроен,
     * предметы сходятся.
     */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = TICKS + 200, skyAccess = true)
    public void twoBuildersRaiseFamilyHouseTogether(GameTestHelper helper) {
        var scene = Scene.prepare(helper, 2);
        var before = scene.totals();
        var maxBuilders = new AtomicInteger();
        var stages = new TreeMap<String, Integer>();
        var observer = scene.observer();
        scene.tickFor(TICKS, tick -> {
            maxBuilders.accumulateAndGet(scene.builders().size(), Math::max);
            for (var builder : scene.builders()) stages.merge(scene.session.citizens().jobStage(builder.getUUID()).orElse("none"), 1, Integer::sum);
            observer.observe(tick);
        });
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(scene.done(), "House not finished: " + scene.describe(observer));
            helper.assertTrue(scene.settled(), "Builders still carry items: " + scene.describe(observer));
            helper.assertTrue(maxBuilders.get() == 2, "The planner assigns exactly two builders under quota 2: " + maxBuilders.get());
            helper.assertTrue(observer.violations.isEmpty(), "Dependent blocks must wait for the structure: " + observer.violations);
            helper.assertTrue(observer.lastStructure <= observer.firstDependent, "Structure finished (" + observer.lastStructure
                    + ") before the first dependent block (" + observer.firstDependent + ")");
            helper.assertTrue(observer.simultaneous >= 10, "Two builders must place blocks in parallel: " + observer.simultaneous + " pairs");
            scene.assertHouse();
            scene.assertBalanced(before);
            ModConstants.LOGGER.info("[AUL Colonies test] Two builders: {} blocks placed, done at tick {}, builders {}, parallel placements {}, "
                            + "structure done at {}, first dependent at {}, builder stages {}", observer.placements, observer.doneAt,
                    maxBuilders.get(), observer.simultaneous, observer.lastStructure, observer.firstDependent, stages);
            scene.finish();
        }));
    }

    /** Контроль: один строитель (квота 1) на том же доме — дом достраивается, предметы сходятся. */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = TICKS + 200, skyAccess = true)
    public void soloBuilderRaisesFamilyHouse(GameTestHelper helper) {
        var scene = Scene.prepare(helper, 1);
        var before = scene.totals();
        var observer = scene.observer();
        scene.tickFor(TICKS, observer::observe);
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(scene.done(), "House not finished: " + scene.describe(observer));
            helper.assertTrue(scene.settled(), "Builder still carries items: " + scene.describe(observer));
            helper.assertTrue(scene.builders().size() == 1, "One builder under quota 1: " + scene.builders());
            helper.assertTrue(observer.violations.isEmpty(), "Dependent blocks must wait for the structure: " + observer.violations);
            scene.assertHouse();
            scene.assertBalanced(before);
            ModConstants.LOGGER.info("[AUL Colonies test] One builder: {} blocks placed, done at tick {}", observer.placements, observer.doneAt);
            scene.finish();
        }));
    }

    /**
     * Один из двух строителей сменил роль посреди стройки (закреплён за другой профессией; остальные жители закреплены без
     * работы, заменить его некому): второй продолжает с места, где остановились, и достраивает дом; предметы сходятся.
     */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = TICKS + 200, skyAccess = true)
    public void theOtherBuilderFinishesWhenOneChangesRole(GameTestHelper helper) {
        var scene = Scene.prepare(helper, 2);
        var before = scene.totals();
        var observer = scene.observer();
        var left = new java.util.concurrent.atomic.AtomicReference<Villager>();
        var switchedAt = new AtomicInteger(-1);
        var placedAtSwitch = new AtomicInteger();
        scene.tickFor(TICKS, tick -> {
            observer.observe(tick);
            var builders = scene.builders();
            // Когда построена треть и работают двое — первый уходит на другую работу, остальные закрепляются: нового строителя не будет.
            if (switchedAt.get() < 0 && builders.size() == 2 && observer.placements * 3 >= observer.total) {
                var leaver = builders.getFirst();
                for (var villager : scene.villagers) {
                    if (villager != leaver && !builders.contains(villager)) {
                        CitizenRoles.set(villager, Profession.UNASSIGNED);
                        CitizenRoles.setPinned(villager, true);
                    }
                }
                CitizenRoles.set(leaver, Profession.QUARRYMAN);
                CitizenRoles.setPinned(leaver, true);
                left.set(leaver);
                switchedAt.set(tick);
                placedAtSwitch.set(observer.placements);
            }
        });
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(switchedAt.get() >= 0, "The role change never happened: " + scene.describe(observer));
            helper.assertTrue(scene.done(), "House not finished: " + scene.describe(observer));
            helper.assertTrue(scene.settled(), "Builders still carry items: " + scene.describe(observer));
            helper.assertTrue(scene.builders().size() == 1 && !scene.builders().contains(left.get()),
                    "Exactly one builder is left, and it is not the one who changed role: " + scene.builders());
            helper.assertTrue(observer.placements > placedAtSwitch.get(), "The second builder placed blocks after the change: "
                    + placedAtSwitch.get() + " -> " + observer.placements);
            helper.assertTrue(observer.violations.isEmpty(), "Dependent blocks must wait for the structure: " + observer.violations);
            scene.assertHouse();
            scene.assertBalanced(before);
            ModConstants.LOGGER.info("[AUL Colonies test] Builder left at tick {} with {} blocks placed; the other one finished at tick {} ({} blocks)",
                    switchedAt.get(), placedAtSwitch.get(), observer.doneAt, observer.placements);
            scene.finish();
        }));
    }

    // --- вспомогательное ---

    /** Как в чертеже; открытая жителями дверь и нажатая плита остаются теми же блоками (как {@code BuildSite.matches}). */
    private static boolean sameBlock(BlockState actual, BlockState expected) {
        if (actual == expected) return true;
        if (actual.getBlock() != expected.getBlock()) return false;
        for (var property : List.of(BlockStateProperties.OCCUPIED, BlockStateProperties.OPEN, BlockStateProperties.POWERED)) {
            if (actual.hasProperty(property)) actual = actual.setValue(property, expected.getValue(property));
        }
        return actual == expected;
    }

    /** Клетка чертежа с блоком: где, каким должен быть и на каком этапе ставится. */
    private record Cell(BlockPos pos, BlockState state, PlacementStage stage) {}

    private static final class Observer {
        private final GameTestHelper helper;
        private final List<Cell> pending = new ArrayList<>();
        private final List<Integer> placedAt = new ArrayList<>();
        final List<String> violations = new ArrayList<>();
        final int total;
        int placements;
        int simultaneous;
        int lastStructure = -1;
        int firstDependent = Integer.MAX_VALUE;
        int doneAt = -1;

        Observer(GameTestHelper helper, ResolvedBlueprint blueprint, BlockPos origin) {
            this.helper = helper;
            var identity = BlueprintTransform.IDENTITY;
            for (var step : blueprint.steps(identity)) {
                var state = blueprint.state(step.paletteIndex(), identity);
                if (state.isAir()) continue;
                pending.add(new Cell(BlueprintPlacer.worldPos(origin, step.target()), state, step.stage()));
            }
            total = pending.size();
        }

        /** Клетки, ставшие такими, как в чертеже, за этот тик; проверяет порядок этапов и считает одновременные постановки. */
        void observe(int tick) {
            var level = helper.getLevel();
            var fresh = new ArrayList<Cell>();
            for (var iterator = pending.iterator(); iterator.hasNext(); ) {
                var cell = iterator.next();
                if (sameBlock(level.getBlockState(cell.pos()), cell.state())) {
                    iterator.remove();
                    fresh.add(cell);
                }
            }
            placedAt.removeIf(earlier -> tick - earlier > SIMULTANEOUS);
            for (var cell : fresh) {
                placements++;
                if (!placedAt.isEmpty()) simultaneous++;
                placedAt.add(tick);
                if (cell.stage() == PlacementStage.STRUCTURE) lastStructure = tick;
                if (cell.stage() == PlacementStage.DEPENDENT) {
                    firstDependent = Math.min(firstDependent, tick);
                    var waiting = pending.stream().filter(other -> other.stage() == PlacementStage.STRUCTURE).count();
                    if (waiting > 0) violations.add("tick " + tick + ": " + cell.state().getBlock() + " at " + helper.relativePos(cell.pos())
                            + " placed with " + waiting + " structure blocks missing");
                }
            }
            if (pending.isEmpty() && doneAt < 0) doneAt = tick;
        }
    }

    private static final class Scene {
        final GameTestHelper helper;
        final ServerSession session;
        final Village village;
        final ResolvedBlueprint house;
        final ChestBlockEntity chest;
        final List<Villager> villagers = new ArrayList<>();
        final BlockPos origin;
        /** Смены состава строителей по тикам — для диагностики сбоя. */
        final List<String> events = new ArrayList<>();
        private String lastBuilders = "";

        private Scene(GameTestHelper helper, ServerSession session, Village village, ResolvedBlueprint house, ChestBlockEntity chest) {
            this.helper = helper;
            this.session = session;
            this.village = village;
            this.house = house;
            this.chest = chest;
            this.origin = helper.absolutePos(ORIGIN);
        }

        /** Деревня из двенадцати взрослых, склад с материалами дома, открытая стройка; строителей назначит планировщик. */
        static Scene prepare(GameTestHelper helper, int builderQuota) {
            var level = helper.getLevel();
            var server = level.getServer();
            ColonyArena.daylight(helper, TICKS);
            ColonyArena.floor(helper, 64, 64, Blocks.GRASS_BLOCK);
            var defaults = AulConfig.defaults();
            var config = new AulConfig(AulConfig.SCHEMA_VERSION, defaults.general(), defaults.villages(),
                    new AulConfig.Citizens(true, 20, 0, 0, builderQuota, 0, 0, 0, 0, 0, 0, 0), defaults.economy(), defaults.construction(),
                    defaults.worldGeneration(), defaults.simulation());
            var session = new ServerSession(config);
            var village = ColonyArena.village(helper, 32, 32, RADIUS);
            session.villages().register(village);
            var house = BlueprintLibrary.load(server.getResourceManager()).blueprints().get(HOUSE);
            helper.assertTrue(house != null, "Missing " + HOUSE);
            helper.setBlock(CHEST, Blocks.CHEST);
            var chestPos = helper.absolutePos(CHEST);
            helper.assertTrue(SettlementContainers.register(level, village, session.warehouses(), chestPos).outcome().success(), "Chest must be registered");
            var chest = (ChestBlockEntity) level.getBlockEntity(chestPos);
            int slot = 0;
            for (var entry : house.materials().items().entrySet()) {
                var item = BuiltInRegistries.ITEM.getValue(Identifier.parse(entry.getKey()));
                for (int left = entry.getValue(); left > 0; left -= item.getDefaultMaxStackSize()) {
                    chest.setItem(slot++, new ItemStack(item, Math.min(left, item.getDefaultMaxStackSize())));
                }
            }
            var scene = new Scene(helper, session, village, house, chest);
            for (int i = 0; i < VILLAGERS; i++) {
                var citizen = ColonyArena.villager(helper, 16 + i * 2, 44, false);
                CitizenRoles.setHome(citizen, village.id());
                scene.villagers.add(citizen);
            }
            var result = session.citizens().constructions().start(level, village, house, scene.origin, BlueprintTransform.IDENTITY,
                    new VillageEconomy(), session.warehouses());
            helper.assertTrue(result.started(), "Construction must start: " + result.message());
            return scene;
        }

        Observer observer() { return new Observer(helper, house, origin); }

        /** Каждый тик: ИИ — жителю, получившему роль строителя (после первого обхода жителей), затем шаг контроллера и {@code after}. */
        void tickFor(int ticks, java.util.function.IntConsumer after) {
            var server = helper.getLevel().getServer();
            var finished = new java.util.concurrent.atomic.AtomicBoolean();
            for (int tick = 1; tick <= ticks; tick++) {
                int now = tick;
                helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                    if (finished.get()) return;
                    if (now > 41) {
                        for (var villager : villagers) {
                            boolean builder = CitizenRoles.get(villager).orElse(null) == Profession.BUILDER;
                            if (builder && villager.isNoAi()) villager.setNoAi(false);
                        }
                    }
                    session.citizens().tick(server);
                    var names = builders().stream().map(villager -> villager.getUUID().toString().substring(0, 4)).sorted().toList().toString();
                    if (!names.equals(lastBuilders)) {
                        lastBuilders = names;
                        events.add("tick " + now + " builders " + names);
                    }
                    after.accept(now);
                    if (done() && settled()) finished.set(true);
                }));
            }
        }

        List<Villager> builders() {
            var result = new ArrayList<Villager>();
            for (var villager : villagers) {
                if (CitizenRoles.get(villager).orElse(null) == Profession.BUILDER) result.add(villager);
            }
            return result;
        }

        ConstructionSites.Status status() {
            return session.citizens().constructions().status(helper.getLevel(), village.id()).orElseThrow();
        }

        boolean done() { return status().state() == ConstructionSites.State.DONE; }

        /** Никто не несёт материалы дома: строители отдали остаток на склад. */
        boolean settled() {
            for (var villager : villagers) {
                var inventory = villager.getInventory();
                for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
                    if (!inventory.getItem(slot).isEmpty()) return false;
                }
            }
            return true;
        }

        String describe(Observer observer) {
            var roles = new TreeMap<String, Integer>();
            villagers.forEach(villager -> roles.merge(CitizenRoles.get(villager).map(Profession::id).orElse("none"), 1, Integer::sum));
            var stages = new ArrayList<String>();
            for (var builder : builders()) stages.add(session.citizens().jobStage(builder.getUUID()).orElse("none") + "@"
                    + helper.relativePos(builder.blockPosition()) + "/abs" + builder.blockPosition().toShortString() + " carries " + ColonyArena.contents(builder.getInventory()));
            return "chest abs " + helper.absolutePos(CHEST).toShortString() + ", " + status() + ", placed " + observer.placements + "/" + observer.total + ", roles " + roles + ", builders " + stages
                    + ", chest " + ColonyArena.contents(chest) + ", events " + events;
        }

        /** Все клетки как в чертеже. */
        void assertHouse() {
            var identity = BlueprintTransform.IDENTITY;
            for (var step : house.steps(identity)) {
                var pos = BlueprintPlacer.worldPos(origin, step.target());
                var expected = house.state(step.paletteIndex(), identity);
                var actual = helper.getLevel().getBlockState(pos);
                helper.assertTrue(sameBlock(actual, expected), "At " + helper.relativePos(pos) + ": expected " + expected + ", got " + actual);
            }
        }

        /** Предметы сценария: склад, инвентари жителей и земля арены. */
        Map<String, Long> totals() {
            var result = new TreeMap<String, Long>(ColonyArena.contents(chest));
            for (var villager : villagers) ColonyArena.contents(villager.getInventory()).forEach((item, count) -> result.merge(item, count, Long::sum));
            ColonyArena.dropped(helper).forEach((item, count) -> result.merge(item, count, Long::sum));
            return result;
        }

        /** До = после + потрачено на дом; лишнего и потерянного нет. */
        void assertBalanced(Map<String, Long> before) {
            var after = totals();
            var spent = new HashMap<String, Long>();
            house.materials().items().forEach((item, count) -> spent.put(item, (long) count));
            var keys = new java.util.TreeSet<>(before.keySet());
            keys.addAll(after.keySet());
            for (var item : keys) {
                long expected = before.getOrDefault(item, 0L) - spent.getOrDefault(item, 0L);
                helper.assertTrue(after.getOrDefault(item, 0L) == expected,
                        item + ": before=" + before.getOrDefault(item, 0L) + ", spent=" + spent.getOrDefault(item, 0L) + ", after=" + after);
            }
        }

        void finish() {
            ColonyArena.release(helper);
        }
    }
}
