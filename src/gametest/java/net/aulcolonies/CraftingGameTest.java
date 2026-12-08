package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.ItemSpec;
import net.aulcolonies.economy.ReservationJournal;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageEconomy;
import net.aulcolonies.integration.fabric.WarehouseStock;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Ремесленник — настоящий ванильный житель с ролью {@code CRAFTER} — выполняет заказы с доски по настоящим рецептам
 * игры: забирает входы из зарегистрированного сундука своего поселения, изготавливает и сдаёт результат обратно.
 * Каждый сценарий сверяет предметы в сундуке, инвентаре жителя и на земле до и после: изменилось ровно то, что
 * израсходовали и дали рецепты.
 */
public final class CraftingGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final BlockPos CHEST = new BlockPos(3, 1, 3);
    private static final BlockPos SPAWN = new BlockPos(9, 1, 9);
    private static final String LOG = "minecraft:spruce_log";
    private static final String PLANKS = "minecraft:spruce_planks";

    @GameTest(structure = ARENA, maxTicks = 1200)
    public void craftsSprucePlanksFromLogsAndKeepsTheRest(GameTestHelper helper) {
        var world = World.prepare(helper, 1200);
        world.put(Items.SPRUCE_LOG, 10);
        var before = world.totals();
        world.publish(order("test/planks", PLANKS, 20, 100, PLANKS));
        world.tickFor(1150);
        helper.succeedWhen(() -> {
            world.assertChest(Map.of(LOG, 5L, PLANKS, 20L));
            world.assertIdle();
            world.assertBalanced(before, Map.of(LOG, -5L, PLANKS, 20L));
        });
    }

    @GameTest(structure = ARENA, maxTicks = 2400)
    public void craftsSlabsDoorAndTorchesInPriorityOrder(GameTestHelper helper) {
        var world = World.prepare(helper, 2400);
        // Шесть плит — одно изготовление из трёх досок в ряд; три двери — одно изготовление 2×3 из шести досок.
        world.put(Items.SPRUCE_PLANKS, 3);
        world.put(Items.OAK_PLANKS, 6);
        world.put(Items.COAL, 1);
        world.put(Items.CHARCOAL, 1);
        world.put(Items.STICK, 2);
        var before = world.totals();
        // Рецепт задан только у двери; для плит и факелов ремесленник выбирает рецепт из книги сам.
        world.publish(order("test/torches", "minecraft:torch", 8, 100, ""),
                order("test/door", "minecraft:oak_door", 3, 200, "minecraft:oak_door"),
                order("test/slabs", "minecraft:spruce_slab", 6, 300, ""));
        var appeared = new ArrayList<String>();
        for (int tick = 1; tick <= 2350; tick++) {
            helper.runAtTickTime(tick, () -> {
                world.tick();
                for (var item : world.chestItems().keySet()) {
                    if (!appeared.contains(item) && !before.containsKey(item)) appeared.add(item);
                }
            });
        }
        helper.succeedWhen(() -> {
            world.assertChest(Map.of("minecraft:spruce_slab", 6L, "minecraft:oak_door", 3L, "minecraft:torch", 8L));
            world.assertIdle();
            helper.assertTrue(appeared.equals(List.of("minecraft:spruce_slab", "minecraft:oak_door", "minecraft:torch")),
                    "Orders must be done by priority: " + appeared);
            world.assertBalanced(before, Map.of(PLANKS, -3L, "minecraft:oak_planks", -6L, "minecraft:coal", -1L, "minecraft:charcoal", -1L,
                    "minecraft:stick", -2L, "minecraft:spruce_slab", 6L, "minecraft:oak_door", 3L, "minecraft:torch", 8L));
        });
    }

    @GameTest(structure = ARENA, maxTicks = 1800)
    public void craftsTagRecipesFromMixedPlanks(GameTestHelper helper) {
        var world = World.prepare(helper, 1800);
        world.put(Items.OAK_PLANKS, 3);
        world.put(Items.SPRUCE_PLANKS, 4);
        world.put(Items.WHITE_WOOL, 3);
        var before = world.totals();
        // Верстак из #planks: в одной сетке три дубовые и одна еловая доска. Для кровати рецепт не задан: из двух рецептов
        // белой кровати перекраска (краситель и другая кровать) невыполнима, выбирается кровать из шерсти и досок.
        world.publish(order("test/table", "minecraft:crafting_table", 1, 200, ""),
                order("test/bed", "minecraft:white_bed", 1, 100, ""));
        world.tickFor(1750);
        helper.succeedWhen(() -> {
            world.assertChest(Map.of("minecraft:crafting_table", 1L, "minecraft:white_bed", 1L));
            world.assertIdle();
            world.assertBalanced(before, Map.of("minecraft:oak_planks", -3L, PLANKS, -4L, "minecraft:white_wool", -3L,
                    "minecraft:crafting_table", 1L, "minecraft:white_bed", 1L));
        });
    }

    @GameTest(structure = ARENA, maxTicks = 1200)
    public void returnsRecipeRemaindersToTheWarehouse(GameTestHelper helper) {
        var world = World.prepare(helper, 1200);
        world.put(Items.HONEY_BOTTLE, 2);
        var before = world.totals();
        // Рецепт не задан: из двух рецептов сахара выполним только рецепт из мёда; пустые бутылки — остаток рецепта.
        world.publish(order("test/sugar", "minecraft:sugar", 6, 100, ""));
        world.tickFor(1150);
        helper.succeedWhen(() -> {
            world.assertChest(Map.of("minecraft:sugar", 6L, "minecraft:glass_bottle", 2L));
            world.assertIdle();
            world.assertBalanced(before, Map.of("minecraft:honey_bottle", -2L, "minecraft:sugar", 6L, "minecraft:glass_bottle", 2L));
        });
    }

    @GameTest(structure = ARENA, maxTicks = 2400)
    public void leavesForeignReservationUntouchedAndPausesWithReason(GameTestHelper helper) {
        var world = World.prepare(helper, 2400);
        world.put(Items.SPRUCE_LOG, 10);
        var ledger = world.economy.ledger(world.village.id());
        helper.assertTrue(ledger.reserve("task:other", 50, LOG, 8, world.stock()) == 8, "Foreign reservation must be made");
        var before = world.totals();
        world.publish(order("test/planks", PLANKS, 20, 100, PLANKS));
        var released = new AtomicInteger();
        var pause = new AtomicReference<String>();
        for (int tick = 1; tick <= 2350; tick++) {
            helper.runAtTickTime(tick, () -> {
                world.tick();
                if (released.get() > 0) return;
                helper.assertTrue(count(world.chest, Items.SPRUCE_LOG) >= 8, "Crafter took foreign reserved logs: " + world.describe());
                var stage = world.stage();
                if (stage.startsWith("WAIT") && stage.contains("не хватает") && world.carried().isEmpty()) {
                    // Свободных было только два бревна: две доски по четыре на складе, восемь брёвен остались за чужим резервом.
                    world.assertChest(Map.of(LOG, 8L, PLANKS, 8L));
                    helper.assertTrue(stage.contains("×3") && stage.contains("test/planks"), "Pause must name the shortage: " + stage);
                    var foreign = ledger.find("task:other", LOG).orElseThrow();
                    helper.assertTrue(foreign.count() == 8, "Foreign reservation must stay intact: " + foreign);
                    pause.set(stage);
                    ledger.releaseOwner("task:other");
                    released.set(1);
                }
            });
        }
        helper.succeedWhen(() -> {
            helper.assertTrue(released.get() == 1, "Shortage pause was not observed: " + world.describe());
            world.assertChest(Map.of(LOG, 5L, PLANKS, 20L));
            world.assertIdle();
            world.assertBalanced(before, Map.of(LOG, -5L, PLANKS, 20L));
        });
    }

    @GameTest(structure = ARENA, maxTicks = 800)
    public void withoutOrdersOnlyDeliversCargo(GameTestHelper helper) {
        var world = World.prepare(helper, 800);
        world.put(Items.OAK_PLANKS, 4);
        world.crafter.getInventory().addItem(new ItemStack(Items.OAK_PLANKS, 7));
        world.crafter.getInventory().addItem(new ItemStack(Items.STICK, 3));
        var before = world.totals();
        // Поселение управляется планом, но заказов ремесленнику нет: только лесорубу.
        world.publish(new WorkOrder("test/logs", Profession.LUMBERJACK, ItemSpec.item(LOG), 16, 200, "", "тест"));
        for (int tick = 1; tick <= 750; tick++) {
            helper.runAtTickTime(tick, () -> {
                world.tick();
                var chest = world.chestItems();
                helper.assertTrue(Set.of("minecraft:oak_planks", "minecraft:stick").containsAll(chest.keySet()),
                        "Nothing may be crafted without orders: " + chest);
            });
        }
        helper.succeedWhen(() -> {
            world.assertChest(Map.of("minecraft:oak_planks", 11L, "minecraft:stick", 3L));
            world.assertIdle();
            world.assertBalanced(before, Map.of());
        });
    }

    /**
     * Два ремесленника и два заказа: захват не даёт второму взять заказ, который выполняет первый, а общий счёт
     * изготовленного — повторить уже выполненный. Без них оба взялись бы за плиты (высший приоритет), а освободившийся
     * ремесленник сделал бы лишние доски из оставшихся брёвен.
     */
    @GameTest(structure = ARENA, maxTicks = 2400)
    public void twoCraftersTakeDifferentOrders(GameTestHelper helper) {
        var world = World.prepare(helper, 2400, 2);
        world.put(Items.SPRUCE_LOG, 10);
        world.put(Items.SPRUCE_PLANKS, 3);
        var before = world.totals();
        world.publish(order("test/slabs", "minecraft:spruce_slab", 6, 200, ""), order("test/planks", PLANKS, 20, 100, PLANKS));
        // Кто за какой заказ брался: ID заказа → жители.
        var workers = new TreeMap<String, Set<UUID>>();
        for (int tick = 1; tick <= 2350; tick++) {
            helper.runAtTickTime(tick, () -> {
                world.tick();
                for (var villager : world.crafters) {
                    var stage = world.stage(villager);
                    if (stage.startsWith("FETCH ") || stage.startsWith("CRAFT ")) {
                        workers.computeIfAbsent(stage.split(" ")[1], ignored -> new TreeSet<>()).add(villager.getUUID());
                    }
                }
            });
        }
        helper.succeedWhen(() -> {
            world.assertChest(Map.of(LOG, 5L, PLANKS, 20L, "minecraft:spruce_slab", 6L));
            world.assertIdle();
            world.assertBalanced(before, Map.of(LOG, -5L, PLANKS, 17L, "minecraft:spruce_slab", 6L));
            var slabs = workers.getOrDefault("test/slabs", Set.of());
            var planks = workers.getOrDefault("test/planks", Set.of());
            helper.assertTrue(slabs.size() == 1 && planks.size() == 1 && !slabs.equals(planks),
                    "Each order must be done by its own crafter: " + workers);
        });
    }

    @GameTest(structure = ARENA, maxTicks = 800)
    public void pausesWhileTheWarehouseIsFull(GameTestHelper helper) {
        var world = World.prepare(helper, 800);
        world.put(Items.COBBLESTONE, 27 * 64);
        world.crafter.getInventory().addItem(new ItemStack(Items.OAK_PLANKS, 5));
        var before = world.totals();
        var freed = new AtomicInteger();
        for (int tick = 1; tick <= 750; tick++) {
            helper.runAtTickTime(tick, () -> {
                world.tick();
                if (freed.get() > 0 || !world.stage().equals("WAIT: склад полон или недоступен")) return;
                helper.assertTrue(world.carried().equals(Map.of("minecraft:oak_planks", 5L)), "Cargo must stay with the crafter: " + world.describe());
                // Игрок освобождает место: забирает одну стопку булыжника.
                world.chest.setItem(0, ItemStack.EMPTY);
                freed.set(1);
            });
        }
        helper.succeedWhen(() -> {
            helper.assertTrue(freed.get() == 1, "Full warehouse pause was not observed: " + world.describe());
            world.assertChest(Map.of("minecraft:cobblestone", 26L * 64, "minecraft:oak_planks", 5L));
            world.assertIdle();
            world.assertBalanced(before, Map.of("minecraft:cobblestone", -64L));
        });
    }

    /**
     * «Рестарт» посреди партии: новая сессия получает только сохраняемую часть журнала резервов (как из файла), а
     * взятые входы и готовые доски остаются в инвентаре жителя. Ремесленник сдаёт их на склад, снимает резерв без
     * захвата и, получив заказ на оставшееся, доделывает его. Ничего не теряется и не удваивается.
     */
    @GameTest(structure = ARENA, maxTicks = 2400)
    public void restartMidCraftReturnsCarriedItemsAndFinishes(GameTestHelper helper) {
        var first = World.prepare(helper, 2400);
        first.put(Items.SPRUCE_LOG, 10);
        var before = first.totals();
        first.publish(order("test/planks", PLANKS, 20, 100, PLANKS));
        var second = new AtomicReference<World>();
        var crafted = new AtomicInteger(-1);
        var republished = new AtomicInteger();
        for (int tick = 1; tick <= 2350; tick++) {
            helper.runAtTickTime(tick, () -> {
                var restarted = second.get();
                if (restarted == null) {
                    first.tick();
                    var carried = first.carried();
                    long planks = carried.getOrDefault(PLANKS, 0L);
                    if (!first.stage().startsWith("CRAFT") || planks == 0 || carried.getOrDefault(LOG, 0L) == 0) return;
                    crafted.set((int) (planks / 4));
                    // Резерв исчезнувшего заказа, будто сохранённый до рестарта: без захвата его снимает ремесленник.
                    first.economy.ledger(first.village.id()).reserve("task:craft:vanished", 100, LOG, 2, first.stock());
                    second.set(first.restart());
                    return;
                }
                restarted.tick();
                if (republished.get() > 0) return;
                int done = crafted.get();
                // Груз сдан, а резерв без захвата снят (это происходит при следующем выборе заказа).
                if (!restarted.carried().isEmpty() || count(restarted.chest, Items.SPRUCE_PLANKS) != done * 4L
                        || !restarted.economy.ledger(restarted.village.id()).reservations().isEmpty()) return;
                restarted.assertChest(Map.of(LOG, 10L - done, PLANKS, done * 4L));
                restarted.publish(order("test/planks-rest", PLANKS, 20 - done * 4L, 100, PLANKS));
                republished.set(1);
            });
        }
        helper.succeedWhen(() -> {
            var restarted = second.get();
            helper.assertTrue(restarted != null && crafted.get() > 0, "Restart point was not reached: " + first.describe());
            helper.assertTrue(republished.get() == 1,
                    "Carried items were not returned or the unclaimed reservation stayed after the restart: " + restarted.describe());
            restarted.assertChest(Map.of(LOG, 5L, PLANKS, 20L));
            restarted.assertIdle();
            restarted.assertBalanced(before, Map.of(LOG, -5L, PLANKS, 20L));
        });
    }

    private static WorkOrder order(String id, String item, long count, int priority, String recipe) {
        return new WorkOrder(id, Profession.CRAFTER, ItemSpec.item(item), count, priority, recipe, "тест");
    }

    private static long count(Container container, Item item) {
        long count = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (stack.is(item)) count += stack.getCount();
        }
        return count;
    }

    // --- окружение ---

    private static final class World {
        final GameTestHelper helper;
        final ServerSession session;
        final VillageEconomy economy;
        final Village village;
        /** Первый ремесленник сценария. */
        final Villager crafter;
        final List<Villager> crafters;
        final ChestBlockEntity chest;

        private World(GameTestHelper helper, ServerSession session, VillageEconomy economy, Village village, List<Villager> crafters,
                      ChestBlockEntity chest) {
            this.helper = helper;
            this.session = session;
            this.economy = economy;
            this.village = village;
            this.crafter = crafters.getFirst();
            this.crafters = List.copyOf(crafters);
            this.chest = chest;
        }

        static World prepare(GameTestHelper helper, int ticks) { return prepare(helper, ticks, 1); }

        static World prepare(GameTestHelper helper, int ticks, int count) {
            // Ремесленник работает только днём; время переводится, только если до вечера меньше длины сценария.
            var level = helper.getLevel();
            if (level.getDayTime() % 24000 > 11500 - ticks - 600) level.setDayTime(1000);
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
            }
            helper.setBlock(CHEST, Blocks.CHEST);
            var chest = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(CHEST));
            var crafters = new ArrayList<Villager>();
            for (int index = 0; index < count; index++) {
                var crafter = helper.spawn(EntityType.VILLAGER, SPAWN.offset(2 * index, 0, 0));
                CitizenRoles.set(crafter, Profession.CRAFTER);
                crafters.add(crafter);
            }
            var center = helper.absolutePos(new BlockPos(8, 1, 8));
            var village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                    center.getX(), center.getY(), center.getZ()), 16, Set.of(), VillageState.ACTIVE, 0);
            return bind(helper, new ServerSession(config()), village, crafters, chest);
        }

        /** Сессия с поселением, зарегистрированным сундуком и экономикой, привязанной как на первом тике сессии. */
        private static World bind(GameTestHelper helper, ServerSession session, Village village, List<Villager> crafters,
                                  ChestBlockEntity chest) {
            session.villages().register(village);
            var registration = SettlementContainers.register(helper.getLevel(), village, session.warehouses(), helper.absolutePos(CHEST));
            helper.assertTrue(registration.outcome().success(), "Chest must be registered: " + registration);
            var economy = new VillageEconomy(session.reservations());
            session.citizens().constructions().restore(helper.getLevel().getServer(), session.villages(), economy);
            return new World(helper, session, economy, village, crafters, chest);
        }

        /** Новая сессия: из прежней переходит только сохраняемая часть журнала резервов, как после чтения файла мира. */
        World restart() {
            var journal = new ReservationJournal();
            for (var saved : session.reservations().saved()) journal.restore(saved);
            var next = new ServerSession(config(), new VillageManager(), false, "restart", new WarehouseJournal(), journal);
            return bind(helper, next, village, crafters, chest);
        }

        private static AulConfig config() {
            var defaults = AulConfig.defaults();
            return new AulConfig(1, defaults.general(), defaults.villages(), new AulConfig.Citizens(true, 1, 0, 0), defaults.economy(),
                    defaults.construction());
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

        void publish(WorkOrder... orders) {
            session.citizens().orders().publish(village.id(), "test", List.of(orders));
        }

        void tick() { session.citizens().tick(helper.getLevel().getServer()); }

        void tickFor(int ticks) {
            for (int tick = 1; tick <= ticks; tick++) helper.runAtTickTime(tick, this::tick);
        }

        Map<String, Long> stock() {
            return VillageEconomy.stockById(WarehouseStock.read(helper.getLevel(), village, session.warehouses()));
        }

        String stage() { return stage(crafter); }

        String stage(Villager villager) { return session.citizens().jobStage(villager.getUUID()).orElse("none"); }

        String describe() {
            var stages = crafters.stream().map(villager -> stage(villager) + " @" + villager.blockPosition()).toList();
            return "stages=" + stages + ", carried=" + carried() + ", chest=" + chestItems()
                    + ", reservations=" + economy.ledger(village.id()).reservations();
        }

        Map<String, Long> chestItems() {
            var result = new TreeMap<String, Long>();
            add(result, chest);
            return result;
        }

        /** Что несут все ремесленники сценария. */
        Map<String, Long> carried() {
            var result = new TreeMap<String, Long>();
            for (var villager : crafters) add(result, villager.getInventory());
            return result;
        }

        /** Все предметы сценария: сундук, инвентари ремесленников и предметы на земле вокруг площадки. */
        Map<String, Long> totals() {
            var result = new TreeMap<String, Long>();
            add(result, chest);
            for (var villager : crafters) add(result, villager.getInventory());
            var area = new AABB(helper.absolutePos(new BlockPos(-2, -1, -2)).getCenter(), helper.absolutePos(new BlockPos(18, 8, 18)).getCenter());
            for (var drop : helper.getLevel().getEntitiesOfClass(ItemEntity.class, area)) {
                var stack = drop.getItem();
                result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
            }
            return result;
        }

        void assertChest(Map<String, Long> expected) {
            helper.assertTrue(chestItems().equals(new TreeMap<>(expected)), "Chest must hold exactly " + expected + ": " + describe());
        }

        /** Работа закончена: инвентарь пуст, резервов нет, ремесленник ждёт новых заказов. */
        void assertIdle() {
            helper.assertTrue(carried().isEmpty(), "Crafter must deliver everything: " + describe());
            helper.assertTrue(economy.ledger(village.id()).reservations().isEmpty(), "Reservations must be released: " + describe());
            for (var villager : crafters) helper.assertTrue(stage(villager).equals("IDLE"), "Crafter must be idle: " + describe());
        }

        /** После = до + изменение по рецептам; на земле и в инвентаре предметов не остаётся (проверяется вместе). */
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

        private static void add(Map<String, Long> result, Container container) {
            for (int slot = 0; slot < container.getContainerSize(); slot++) {
                var stack = container.getItem(slot);
                if (!stack.isEmpty()) result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
            }
        }
    }
}
