package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.EconomyStatistics;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageEconomy;
import net.aulcolonies.integration.fabric.WarehouseStock;
import net.aulcolonies.mixin.VillagerAccessor;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Курьер — настоящий ванильный житель с ролью {@code COURIER} — кормит жителей поселения из зарегистрированного сундука,
 * чтобы ванильное размножение дало ребёнка. Сессия и поселение собственные (не настоящая сессия мода), поселение
 * регистрируется напрямую. Площадка — загон 11×11 со стеной в два блока: жители не уходят, а чужие жители соседних арен
 * не занимают его кровати. Сверка предметов: сундук, инвентари всех жителей (включая ребёнка) и предметы на земле.
 */
public final class CourierGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    /** Загон: внутренняя область 5..15 по X и Z, стена по контуру 4..16 высотой два блока. */
    private static final int LOW = 4;
    private static final int HIGH = 16;
    private static final BlockPos CHEST = new BlockPos(6, 1, 6);
    private static final BlockPos CENTER = new BlockPos(10, 1, 10);
    private static final int RADIUS = 12;
    /** Изножья кроватей; изголовье южнее. */
    private static final List<BlockPos> BEDS = List.of(new BlockPos(14, 1, 5), new BlockPos(14, 1, 7), new BlockPos(14, 1, 9),
            new BlockPos(14, 1, 11), new BlockPos(14, 1, 13));
    private static final String BREAD = "minecraft:bread";
    /** Полный цикл: заказ хлеба, выпечка, назначение курьера, кормление и рождение; с запасом на случайность размножения. */
    private static final int CYCLE_TICKS = 7200;

    /**
     * Двое голодных жителей, курьер и четыре кровати на троих взрослых: правило кормления видит одну свободную кровать и
     * одну пару. Курьер берёт со склада ровно 6 хлеба (по 3 на каждого — 12 очков до порога) и раскладывает по
     * инвентарям; ванильное размножение съедает их (каждый родитель ест до порога и переваривает 12), ребёнок занимает
     * свободную кровать. Сверка: из сундука ушло 6 хлеба, родители съели по 3, остальные предметы на месте.
     */
    @GameTest(structure = ARENA, maxTicks = 6000)
    public void fedPairWithAFreeBedHasAChild(GameTestHelper helper) {
        var world = World.prepare(helper, 6000, 4);
        world.put(Items.BREAD, 10);
        var before = world.totals();
        var mostBread = new HashMap<Villager, Integer>();
        var bornAt = new AtomicInteger(-1);
        var givenAt = new AtomicInteger(-1);
        for (int tick = 1; tick <= 5950; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> {
                world.tick();
                for (var resident : world.residents) mostBread.merge(resident, count(resident.getInventory(), Items.BREAD), Math::max);
                if (givenAt.get() < 0 && world.residents.stream().allMatch(resident -> mostBread.get(resident) == 3)) givenAt.set(now);
                if (bornAt.get() < 0 && !world.babies().isEmpty()) bornAt.set(now);
            });
        }
        helper.succeedWhen(() -> {
            helper.assertTrue(world.babies().size() == 1, "A child must be born: " + world.describe());
            for (var resident : world.residents) {
                helper.assertTrue(mostBread.get(resident) == 3, "Each parent must get exactly 3 bread: " + mostBread.values());
                helper.assertTrue(resident.getAge() > 0, "Parents wait after the birth: age " + resident.getAge());
                helper.assertTrue(foodLevel(resident) == 0, "Each parent ate 12 points and digested 12: " + foodLevel(resident));
            }
            world.assertChest(Map.of(BREAD, 4L));
            world.assertIdle();
            // Съедено по правилам ванильного размножения: каждый родитель ел до порога 12 (3 хлеба), больше ничего не менялось.
            world.assertBalanced(before, Map.of(BREAD, -6L));
            world.assertStatistics(6, 0);
            ModConstants.LOGGER.info("[AUL Colonies test] Courier feeding: bread given to both parents by tick {}, child born at tick {}",
                    givenAt.get(), bornAt.get());
        });
    }

    /**
     * Без свободной кровати еда не раздаётся; с кроватью, но при чужом резерве на хлеб — тоже (на пару нужно 6, свободно 4);
     * после снятия резерва курьер кормит пару. Чужой резерв не тронут ни на одном тике.
     */
    @GameTest(structure = ARENA, maxTicks = 2400)
    public void noFoodWithoutAFreeBedOrForeignReservedBread(GameTestHelper helper) {
        var world = World.prepare(helper, 2400, 3);
        world.put(Items.BREAD, 10);
        var before = world.totals();
        var ledger = world.economy.ledger(world.village.id());
        var phase = new AtomicInteger(1);
        var reasons = new TreeSet<String>();
        var mostBread = new HashMap<Villager, Integer>();
        for (int tick = 1; tick <= 2350; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> {
                world.tick();
                var stage = world.stage(world.courier);
                if (stage.startsWith("WAIT: ")) reasons.add(stage);
                for (var resident : world.residents) mostBread.merge(resident, count(resident.getInventory(), Items.BREAD), Math::max);
                switch (phase.get()) {
                    case 1 -> {
                        world.assertChest(Map.of(BREAD, 10L));
                        helper.assertTrue(mostBread.values().stream().allMatch(count -> count == 0) && world.carried().isEmpty(),
                                "No bread may leave the chest without a free bed: " + world.describe());
                        if (now == 400) {
                            helper.assertTrue(reasons.contains("WAIT: нет свободных кроватей"), "Courier must name the missing bed: " + reasons);
                            world.bed(BEDS.get(3));
                            helper.assertTrue(ledger.reserve("task:other", 50, BREAD, 6, world.stock()) == 6, "Foreign reservation");
                            phase.set(2);
                        }
                    }
                    case 2 -> {
                        world.assertChest(Map.of(BREAD, 10L));
                        helper.assertTrue(ledger.find("task:other", BREAD).orElseThrow().count() == 6, "Foreign reservation must stay intact");
                        helper.assertTrue(world.carried().isEmpty(), "Only 4 bread are free, a pair needs 6: " + world.describe());
                        if (now == 800) {
                            helper.assertTrue(reasons.contains("WAIT: не хватает еды на складе"), "Courier must name the shortage: " + reasons);
                            ledger.releaseOwner("task:other");
                            phase.set(3);
                        }
                    }
                    default -> {}
                }
            });
        }
        helper.succeedWhen(() -> {
            helper.assertTrue(phase.get() == 3, "Phases not passed: " + world.describe());
            for (var resident : world.residents) {
                helper.assertTrue(mostBread.get(resident) == 3, "Each resident must get exactly 3 bread: " + mostBread.values());
            }
            world.assertChest(Map.of(BREAD, 4L));
            helper.assertTrue(world.carried().isEmpty() && ledger.reservations().isEmpty(), "Courier done: " + world.describe());
            // Если пара успела родить ребёнка, хлеб съеден по правилам размножения; иначе он у неё в инвентарях.
            long eaten = world.babies().isEmpty() ? 0 : 6;
            world.assertBalanced(before, Map.of(BREAD, -eaten));
            world.assertStatistics(6, 0);
        });
    }

    /**
     * Еду, которую не удалось отдать, курьер возвращает на склад: второму из пары «игрок» забил инвентарь, пока курьер
     * шёл к нему. Первый получатель сохранил свою долю, остальное вернулось в сундук; статистика курьера: взято 6, сдано 3.
     */
    @GameTest(structure = ARENA, maxTicks = 2400)
    public void undeliveredFoodReturnsToTheWarehouse(GameTestHelper helper) {
        var world = World.prepare(helper, 2400, 4);
        world.put(Items.BREAD, 10);
        var before = world.totals();
        var blocked = new AtomicReference<Villager>();
        for (int tick = 1; tick <= 2350; tick++) {
            helper.runAtTickTime(tick, () -> {
                world.tick();
                if (blocked.get() != null || !world.stage(world.courier).startsWith("DELIVER 1/2")) return;
                // Первый получатель уже с хлебом; второму забивается инвентарь — восемь клеток булыжника.
                var second = world.residents.stream().filter(resident -> count(resident.getInventory(), Items.BREAD) == 0).findFirst().orElseThrow();
                for (int slot = 0; slot < second.getInventory().getContainerSize(); slot++) second.getInventory().setItem(slot, new ItemStack(Items.COBBLESTONE));
                blocked.set(second);
            });
        }
        helper.succeedWhen(() -> {
            var second = blocked.get();
            helper.assertTrue(second != null, "Courier never went to the second resident: " + world.describe());
            var first = world.residents.stream().filter(resident -> resident != second).findFirst().orElseThrow();
            helper.assertTrue(count(first.getInventory(), Items.BREAD) == 3, "First resident keeps the gift: " + world.describe());
            helper.assertTrue(count(second.getInventory(), Items.BREAD) == 0, "Second resident got nothing: " + world.describe());
            world.assertChest(Map.of(BREAD, 7L));
            world.assertIdle();
            helper.assertTrue(world.stage(world.courier).equals("WAIT: некого кормить"), "Nobody else can be fed: " + world.describe());
            world.assertBalanced(before, Map.of("minecraft:cobblestone", 8L));
            world.assertStatistics(6, 3);
        });
    }

    /**
     * Еду забрали со склада, пока курьер шёл за ней («игрок» вынул весь хлеб): курьер ничего не берёт, снимает резерв
     * поездки и ждёт с причиной, где названо, чего не хватило; затем видит пустой склад.
     */
    @GameTest(structure = ARENA, maxTicks = 1200)
    public void foodTakenFromTheWarehouseCancelsTheTrip(GameTestHelper helper) {
        var world = World.prepare(helper, 1200, 4);
        world.put(Items.BREAD, 10);
        var before = world.totals();
        var takenAt = new AtomicInteger(-1);
        var reasons = new TreeSet<String>();
        for (int tick = 1; tick <= 1150; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> {
                world.tick();
                var stage = world.stage(world.courier);
                if (stage.startsWith("WAIT: ")) reasons.add(stage);
                if (takenAt.get() >= 0 || !stage.startsWith("FETCH 0/2")) return;
                helper.assertTrue(world.economy.ledger(world.village.id()).find("task:feed:" + world.courier.getUUID(), BREAD)
                        .orElseThrow().count() == 6, "Trip food is reserved: " + world.describe());
                for (int slot = 0; slot < world.chest.getContainerSize(); slot++) world.chest.setItem(slot, ItemStack.EMPTY);
                takenAt.set(now);
            });
        }
        helper.succeedWhen(() -> {
            helper.assertTrue(takenAt.get() > 0, "Courier never went for the food: " + world.describe());
            helper.assertTrue(reasons.contains("WAIT: склад не отдаёт еду для поездки: не хватает {minecraft:bread=6}")
                    && reasons.contains("WAIT: не хватает еды на складе"), "Courier must name what was missing: " + reasons);
            world.assertChest(Map.of());
            world.assertIdle();
            for (var resident : world.residents) helper.assertTrue(count(resident.getInventory(), Items.BREAD) == 0, "Nothing given");
            world.assertBalanced(before, Map.of(BREAD, -10L));
            world.assertStatistics(0, 0);
        });
    }

    /**
     * Свободная кровать пропала, пока курьер нёс еду (игрок убрал четвёртую кровать): перед передачей курьер проверяет
     * кровать заново, никому ничего не отдаёт и возвращает весь груз на склад; дальше ждёт с причиной.
     */
    @GameTest(structure = ARENA, maxTicks = 2400)
    public void bedLostOnTheWayCancelsTheTrip(GameTestHelper helper) {
        var world = World.prepare(helper, 2400, 4);
        world.put(Items.BREAD, 10);
        var before = world.totals();
        var removedAt = new AtomicInteger(-1);
        var mostBread = new HashMap<Villager, Integer>();
        for (int tick = 1; tick <= 2350; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> {
                world.tick();
                for (var resident : world.residents) mostBread.merge(resident, count(resident.getInventory(), Items.BREAD), Math::max);
                if (removedAt.get() >= 0 || !world.stage(world.courier).startsWith("DELIVER 0/2")) return;
                helper.assertTrue(world.carried().equals(Map.of(BREAD, 6L)), "Courier carries the trip: " + world.describe());
                var foot = helper.absolutePos(BEDS.get(3));
                helper.getLevel().setBlockAndUpdate(foot.south(), Blocks.AIR.defaultBlockState());
                helper.getLevel().setBlockAndUpdate(foot, Blocks.AIR.defaultBlockState());
                removedAt.set(now);
            });
        }
        helper.succeedWhen(() -> {
            helper.assertTrue(removedAt.get() > 0, "Courier never started the trip: " + world.describe());
            helper.assertTrue(mostBread.values().stream().allMatch(count -> count == 0), "Nobody may get food without a bed: " + mostBread.values());
            world.assertChest(Map.of(BREAD, 10L));
            world.assertIdle();
            helper.assertTrue(world.stage(world.courier).equals("WAIT: нет свободных кроватей"), "Courier waits for a bed: " + world.describe());
            world.assertBalanced(before, Map.of());
            world.assertStatistics(6, 6);
        });
    }

    /**
     * Полный цикл без команд через настоящий {@link ModBootstrap#tick}: на складе только пшеница (18), три жителя без ролей
     * и четыре кровати. План запросов просит хлеб для размножения → заказ ремесленнику по рецепту игры → третий житель
     * становится ремесленником и печёт 6 хлеба → план видит хлеб на складе и работу для курьера → планировщик переводит
     * ремесленника без заказов в курьеры → курьер кормит лесоруба и фермера → ребёнок. Сверка: 18 пшеницы превратились
     * в 6 хлеба по рецепту, хлеб съеден родителями по правилам ванильного размножения, больше ничего не изменилось.
     */
    @GameTest(structure = ARENA, maxTicks = CYCLE_TICKS + 100)
    public void villageBakesBreadAssignsCourierAndHasAChildWithoutCommands(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        if (level.getDayTime() % 24000 > 11000 - CYCLE_TICKS - 600) level.setDayTime(1000);
        World.enclosure(helper);
        helper.setBlock(CHEST, Blocks.CHEST);
        var chest = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(CHEST));
        for (int index = 0; index < 4; index++) World.bed(helper, BEDS.get(index));
        var config = AulConfig.defaults();
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var economy = bootstrap.economy(server).orElseThrow();
        var center = helper.absolutePos(CENTER);
        var village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                center.getX(), center.getY(), center.getZ()), RADIUS, Set.of(), VillageState.ACTIVE, 0);
        session.villages().register(village);
        helper.assertTrue(SettlementContainers.register(level, village, session.warehouses(), helper.absolutePos(CHEST)).outcome().success(),
                "Chest must be registered");
        chest.setItem(0, new ItemStack(Items.WHEAT, 18));
        var villagers = List.of(helper.spawn(EntityType.VILLAGER, new BlockPos(8, 1, 8)), helper.spawn(EntityType.VILLAGER, new BlockPos(11, 1, 11)),
                helper.spawn(EntityType.VILLAGER, new BlockPos(12, 1, 9)));
        var before = World.totals(helper, chest);
        helper.assertTrue(before.equals(Map.of("minecraft:wheat", 18L)), "Only wheat at the start: " + before);

        var now = new AtomicInteger();
        var bakeAt = new AtomicInteger(-1);
        var stockAt = new AtomicInteger(-1);
        var courierAt = new AtomicInteger(-1);
        var bornAt = new AtomicInteger(-1);
        var roles = new HashMap<Villager, List<Profession>>();
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= CYCLE_TICKS; tick++) {
            int current = tick;
            helper.runAtTickTime(tick, () -> {
                if (finished.get()) return;
                now.set(current);
                bootstrap.tick(server);
                var plan = economy.requests().plan(village.id()).orElse(null);
                var bread = plan == null ? null : plan.plan().requests().stream()
                        .filter(resolution -> resolution.request().id().equals("need:breeding/minecraft:bread")).findFirst().orElse(null);
                if (bread != null && bakeAt.get() < 0 && bread.craft().isPresent() && plan.plan().orders().stream().anyMatch(order ->
                        order.profession() == Profession.CRAFTER && order.recipe().equals("minecraft:bread") && order.count() == 6)) {
                    helper.assertTrue(bread.request().count() == 6, "Bread for one pair: " + bread);
                    bakeAt.set(current);
                }
                if (bread != null && stockAt.get() < 0 && bread.fromStock() == 6) stockAt.set(current);
                for (var villager : villagers) {
                    var role = CitizenRoles.get(villager).orElse(Profession.UNASSIGNED);
                    var history = roles.computeIfAbsent(villager, ignored -> new ArrayList<>());
                    if (history.isEmpty() || history.getLast() != role) history.add(role);
                    if (role == Profession.COURIER && courierAt.get() < 0) courierAt.set(current);
                }
                if (bornAt.get() < 0 && level.getEntitiesOfClass(Villager.class, World.area(helper), Villager::isBaby).size() == 1) bornAt.set(current);
            });
        }
        helper.succeedWhen(() -> {
            if (finished.get()) return;
            helper.assertTrue(bornAt.get() > 0, "No child yet: bake " + bakeAt + ", stock " + stockAt + ", courier " + courierAt
                    + ", roles " + roles.values() + ", chest " + World.contents(chest) + ", stages " + villagers.stream()
                    .map(villager -> session.citizens().jobStage(villager.getUUID()).orElse("none")).toList());
            helper.assertTrue(bakeAt.get() > 0 && stockAt.get() > bakeAt.get() && courierAt.get() > bakeAt.get(),
                    "Order of events: bake " + bakeAt + ", bread on the stock " + stockAt + ", courier " + courierAt);
            // Курьером становится бывший ремесленник без заказов. После рождения ребёнка (кровать занята) деревне может
            // понадобиться дом, и тот же житель затем уходит в строители — проверяется история ролей, а не роль в конце.
            var courier = villagers.stream().filter(villager -> {
                var history = roles.get(villager);
                int crafter = history.indexOf(Profession.CRAFTER);
                return crafter >= 0 && history.subList(crafter, history.size()).contains(Profession.COURIER);
            }).toList();
            helper.assertTrue(courier.size() == 1, "The crafter without orders becomes the courier: " + roles.values());
            for (var villager : villagers) helper.assertTrue(!CitizenRoles.pinned(villager), "Roles come from the planner, not commands");
            var parents = villagers.stream().filter(villager -> villager != courier.getFirst()).toList();
            for (var parent : parents) {
                helper.assertTrue(parent.getAge() > 0 && foodLevel(parent) == 0, "Parent ate 12 points and waits: age " + parent.getAge()
                        + ", food " + foodLevel(parent));
            }
            var after = World.totals(helper, chest);
            helper.assertTrue(after.isEmpty(), "18 wheat became 6 bread and the parents ate them: " + after);
            var summary = session.warehouses().statistics().summary(village.id(), level.getGameTime(), EconomyStatistics.DAYS);
            helper.assertTrue(summary.withdrawnBySource().equals(Map.of("crafter", 18L, "courier", 6L))
                            && summary.deliveredBySource().equals(Map.of("crafter", 6L)),
                    "Crafter took 18 wheat and delivered 6 bread, courier took 6 bread: " + summary);
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Population without commands: bread order at tick {}, bread on the stock at tick {},"
                            + " courier at tick {}, child at tick {}, roles {}", bakeAt.get(), stockAt.get(), courierAt.get(), bornAt.get(),
                    roles.values());
            bootstrap.stop(server);
        });
    }

    static int foodLevel(Villager villager) { return ((VillagerAccessor) villager).aulColonies$foodLevel(); }

    static int count(Container container, Item item) {
        int count = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (stack.is(item)) count += stack.getCount();
        }
        return count;
    }

    // --- окружение ---

    static final class World {
        final GameTestHelper helper;
        final ServerSession session;
        final VillageEconomy economy;
        final Village village;
        final Villager courier;
        /** Двое жителей, которых кормит курьер. */
        final List<Villager> residents;
        final ChestBlockEntity chest;

        private World(GameTestHelper helper, ServerSession session, VillageEconomy economy, Village village, Villager courier,
                      List<Villager> residents, ChestBlockEntity chest) {
            this.helper = helper;
            this.session = session;
            this.economy = economy;
            this.village = village;
            this.courier = courier;
            this.residents = List.copyOf(residents);
            this.chest = chest;
        }

        /** Загон, сундук, {@code beds} кроватей, курьер и двое голодных жителей с ИИ; поселение своей сессии. */
        static World prepare(GameTestHelper helper, int ticks, int beds) {
            var level = helper.getLevel();
            // Курьер работает днём, а ванильное размножение идёт в дневном распорядке: время переводится, если до вечера мало.
            if (level.getDayTime() % 24000 > 11000 - ticks - 600) level.setDayTime(1000);
            enclosure(helper);
            helper.setBlock(CHEST, Blocks.CHEST);
            var chest = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(CHEST));
            for (int index = 0; index < beds; index++) bed(helper, BEDS.get(index));
            var courier = helper.spawn(EntityType.VILLAGER, new BlockPos(8, 1, 8));
            CitizenRoles.set(courier, Profession.COURIER);
            var residents = List.of(helper.spawn(EntityType.VILLAGER, new BlockPos(11, 1, 11)),
                    helper.spawn(EntityType.VILLAGER, new BlockPos(12, 1, 9)));
            var center = helper.absolutePos(CENTER);
            var village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                    center.getX(), center.getY(), center.getZ()), RADIUS, Set.of(), VillageState.ACTIVE, 0);
            var session = new ServerSession(config());
            session.villages().register(village);
            var registration = SettlementContainers.register(level, village, session.warehouses(), helper.absolutePos(CHEST));
            helper.assertTrue(registration.outcome().success(), "Chest must be registered: " + registration);
            var economy = new VillageEconomy(session.reservations());
            // Экономика привязывается так же, как на первом тике сессии (ModBootstrap.tick).
            session.citizens().constructions().restore(level.getServer(), session.villages(), economy);
            return new World(helper, session, economy, village, courier, residents, chest);
        }

        /** Квоты лесорубов и фермеров 0: роли меняет только тест, курьер сохраняет свою роль без спроса. */
        private static AulConfig config() {
            var defaults = AulConfig.defaults();
            return new AulConfig(1, defaults.general(), defaults.villages(), new AulConfig.Citizens(true, 4, 0, 0), defaults.economy(),
                    defaults.construction());
        }

        /** Каменный пол 21×21 и стена в два блока по контуру {@link #LOW}..{@link #HIGH}. */
        static void enclosure(GameTestHelper helper) {
            for (int x = 0; x <= 20; x++) for (int z = 0; z <= 20; z++) helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
            for (int i = LOW; i <= HIGH; i++) {
                for (int y = 1; y <= 2; y++) {
                    helper.setBlock(new BlockPos(i, y, LOW), Blocks.STONE);
                    helper.setBlock(new BlockPos(i, y, HIGH), Blocks.STONE);
                    helper.setBlock(new BlockPos(LOW, y, i), Blocks.STONE);
                    helper.setBlock(new BlockPos(HIGH, y, i), Blocks.STONE);
                }
            }
        }

        void bed(BlockPos foot) { bed(helper, foot); }

        /** Ванильная кровать: изножье в {@code foot}, изголовье южнее; POI {@code HOME} регистрирует сама игра. */
        static void bed(GameTestHelper helper, BlockPos foot) {
            var level = helper.getLevel();
            var absolute = helper.absolutePos(foot);
            var state = Blocks.RED_BED.defaultBlockState().setValue(BedBlock.FACING, Direction.SOUTH);
            level.setBlockAndUpdate(absolute, state.setValue(BedBlock.PART, BedPart.FOOT));
            level.setBlockAndUpdate(absolute.south(), state.setValue(BedBlock.PART, BedPart.HEAD));
        }

        void put(Item item, int count) {
            int left = count;
            for (int slot = 0; slot < chest.getContainerSize() && left > 0; slot++) {
                if (!chest.getItem(slot).isEmpty()) continue;
                int size = Math.min(left, item.getDefaultMaxStackSize());
                chest.setItem(slot, new ItemStack(item, size));
                left -= size;
            }
        }

        void tick() { session.citizens().tick(helper.getLevel().getServer()); }

        Map<String, Long> stock() {
            return VillageEconomy.stockById(WarehouseStock.read(helper.getLevel(), village, session.warehouses()));
        }

        String stage(Villager villager) { return session.citizens().jobStage(villager.getUUID()).orElse("none"); }

        /** Все жители загона: курьер, двое взрослых и дети. */
        List<Villager> villagers() { return villagers(helper); }

        static List<Villager> villagers(GameTestHelper helper) {
            return helper.getLevel().getEntitiesOfClass(Villager.class, area(helper), Villager::isAlive);
        }

        List<Villager> babies() { return villagers().stream().filter(Villager::isBaby).toList(); }

        static AABB area(GameTestHelper helper) {
            return new AABB(helper.absolutePos(new BlockPos(LOW, 0, LOW)).getCenter(), helper.absolutePos(new BlockPos(HIGH, 4, HIGH)).getCenter())
                    .inflate(1);
        }

        String describe() {
            var parts = new ArrayList<String>();
            for (var villager : villagers()) {
                parts.add((villager == courier ? "courier" : villager.isBaby() ? "baby" : "resident") + "{age=" + villager.getAge()
                        + ", food=" + foodLevel(villager) + ", inventory=" + contents(villager.getInventory()) + ", at " + villager.blockPosition() + "}");
            }
            return "courier stage=" + stage(courier) + ", chest=" + contents(chest) + ", villagers=" + parts
                    + ", reservations=" + economy.ledger(village.id()).reservations();
        }

        Map<String, Long> carried() { return contents(courier.getInventory()); }

        Map<String, Long> totals() { return totals(helper, chest); }

        /** Все предметы сценария: сундук, инвентари всех жителей загона и предметы на земле вокруг площадки. */
        static Map<String, Long> totals(GameTestHelper helper, ChestBlockEntity chest) {
            var result = new TreeMap<>(contents(chest));
            for (var villager : villagers(helper)) contents(villager.getInventory()).forEach((item, count) -> result.merge(item, count, Long::sum));
            var around = new AABB(helper.absolutePos(new BlockPos(-2, -1, -2)).getCenter(), helper.absolutePos(new BlockPos(22, 8, 22)).getCenter());
            for (var drop : helper.getLevel().getEntitiesOfClass(ItemEntity.class, around)) {
                var stack = drop.getItem();
                result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
            }
            return result;
        }

        void assertChest(Map<String, Long> expected) {
            helper.assertTrue(contents(chest).equals(new TreeMap<>(expected)), "Chest must hold exactly " + expected + ": " + describe());
        }

        /** Поездки закончены: курьер ничего не несёт, резервов нет. */
        void assertIdle() {
            helper.assertTrue(carried().isEmpty(), "Courier must carry nothing: " + describe());
            helper.assertTrue(economy.ledger(village.id()).reservations().isEmpty(), "Reservations must be released: " + describe());
        }

        /** После = до + изменение; учитываются сундук, инвентари и предметы на земле. */
        void assertBalanced(Map<String, Long> before, Map<String, Long> delta) {
            var after = totals();
            var keys = new TreeSet<>(before.keySet());
            keys.addAll(after.keySet());
            keys.addAll(delta.keySet());
            for (var item : keys) {
                long expected = before.getOrDefault(item, 0L) + delta.getOrDefault(item, 0L);
                helper.assertTrue(after.getOrDefault(item, 0L) == expected,
                        item + ": before=" + before.getOrDefault(item, 0L) + ", delta=" + delta.getOrDefault(item, 0L) + ", after=" + after);
            }
        }

        /** Суточная статистика складов: курьер взял {@code withdrawn} хлеба и сдал обратно {@code delivered}. */
        void assertStatistics(long withdrawn, long delivered) {
            var summary = session.warehouses().statistics().summary(village.id(), helper.getLevel().getGameTime(), EconomyStatistics.DAYS);
            long took = summary.withdrawnBySource().getOrDefault(Profession.COURIER.id(), 0L);
            long returned = summary.deliveredBySource().getOrDefault(Profession.COURIER.id(), 0L);
            helper.assertTrue(took == withdrawn && returned == delivered && summary.items().stream().allMatch(line -> line.item().equals(BREAD)),
                    "Courier statistics: withdrawn " + took + " (expected " + withdrawn + "), delivered " + returned + " (expected "
                            + delivered + "), items " + summary.items());
        }

        static Map<String, Long> contents(Container container) {
            var result = new TreeMap<String, Long>();
            for (int slot = 0; slot < container.getContainerSize(); slot++) {
                var stack = container.getItem(slot);
                if (!stack.isEmpty()) result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
            }
            return result;
        }
    }
}
