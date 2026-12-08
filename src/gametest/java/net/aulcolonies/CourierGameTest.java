package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.config.AulConfig;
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
            var world = new World(helper, null, null, null, null, List.of(), chest);
            for (int index = 0; index < beds; index++) world.bed(BEDS.get(index));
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
        private static void enclosure(GameTestHelper helper) {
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

        /** Ванильная кровать: изножье в {@code foot}, изголовье южнее; POI {@code HOME} регистрирует сама игра. */
        void bed(BlockPos foot) {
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
        List<Villager> villagers() {
            return helper.getLevel().getEntitiesOfClass(Villager.class, area(), Villager::isAlive);
        }

        List<Villager> babies() { return villagers().stream().filter(Villager::isBaby).toList(); }

        private AABB area() {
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

        /** Все предметы сценария: сундук, инвентари всех жителей загона и предметы на земле вокруг площадки. */
        Map<String, Long> totals() {
            var result = new TreeMap<>(contents(chest));
            for (var villager : villagers()) contents(villager.getInventory()).forEach((item, count) -> result.merge(item, count, Long::sum));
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
