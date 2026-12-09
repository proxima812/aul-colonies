package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.ProtectedBlocks;
import net.aulcolonies.integration.fabric.WarehouseStock;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.WarehousePlan;
import net.aulcolonies.worldgen.WarehousePlanner;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class LumberjackGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";

    @GameTest(structure = ARENA, maxTicks = 500)
    public void harvestsAndDeliversWithoutPlayer(GameTestHelper helper) {
        var chest = prepareGroundAndChest(helper);
        for (int x = 0; x <= 9; x++) {
            buildTestWall(helper, x, 0);
            buildTestWall(helper, x, 7);
        }
        for (int z = 1; z < 7; z++) {
            buildTestWall(helper, 0, z);
            buildTestWall(helper, 9, z);
            helper.setBlock(arenaPos(8, 0, z), Blocks.DIRT);
        }
        var tree = growTestTree(helper, 7);
        var control = arenaPos(5, 1, 6);
        helper.setBlock(control, Blocks.OAK_LOG);
        var worker = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        worker.getInventory().setItem(0, new ItemStack(Items.OAK_SAPLING));
        var session = session(helper, 1, 1);
        tickCitizens(helper, session, 490);

        helper.succeedWhen(() -> {
            helper.assertTrue(CitizenRoles.get(worker).orElse(null) == Profession.LUMBERJACK, "Expected automatic role");
            long displays = worker.getPassengers().stream().filter(Display.TextDisplay.class::isInstance)
                    .filter(display -> display.getTags().contains(CitizenRoles.DISPLAY_MARKER)).count();
            helper.assertTrue(displays == 1, "Expected one profession display, got " + displays);
            int delivered = logs(chest);
            helper.assertTrue(delivered == 3 && logs(worker.getInventory()) == 0,
                    "Expected exactly three delivered logs, got chest=" + delivered + ", worker=" + logs(worker.getInventory())
                            + ", worker position=" + worker.blockPosition() + ", tree position=" + helper.absolutePos(tree)
                            + ", tree=" + helper.getBlockState(tree) + ", leaves=" + helper.getBlockState(tree.above(3)));
            helper.assertTrue(helper.getBlockState(tree).is(Blocks.OAK_SAPLING), "Tree must be replanted");
            helper.assertTrue(helper.getBlockState(tree.above()).isAir() && helper.getBlockState(tree.above(2)).isAir(),
                    "Both upper logs must be harvested");
            helper.assertTrue(helper.getBlockState(control).is(Blocks.OAK_LOG), "Separate bare log must remain");
        });
    }

    private static void buildTestWall(GameTestHelper helper, int x, int z) {
        // Стена на блок выше прыжка с крышки сундука (1,875 + прыжок ≈ 3,1): иначе житель уходил из загона (нестабильный тест).
        for (int y = 0; y <= 3; y++) helper.setBlock(arenaPos(x, y, z), Blocks.STONE);
    }

    @GameTest(structure = ARENA, maxTicks = 650)
    public void respectsMobGriefingAndStillDeliversExistingLogs(GameTestHelper helper) {
        var chest = prepareGroundAndChest(helper);
        var tree = growTestTree(helper, 4);
        var worker = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        // Дерево и сундук в пределах доступа, чтобы проверка правила не зависела от блуждания.
        worker.setNoAi(true);
        worker.getInventory().setItem(0, new ItemStack(Items.OAK_LOG, 2));
        worker.getInventory().setItem(1, new ItemStack(Items.OAK_SAPLING));
        var session = session(helper, 1, 1);
        var level = helper.getLevel();
        var server = level.getServer();
        var rules = level.getGameRules();
        for (int tick = 1; tick <= 200; tick++) {
            helper.runAtTickTime(tick, () -> {
                var previous = rules.get(GameRules.MOB_GRIEFING);
                rules.set(GameRules.MOB_GRIEFING, false, server);
                try {
                    session.citizens().tick(server);
                } finally {
                    rules.set(GameRules.MOB_GRIEFING, previous, server);
                }
            });
        }
        helper.runAtTickTime(200, () -> {
            for (int y = 0; y < 3; y++) {
                helper.assertTrue(helper.getBlockState(tree.above(y)).is(Blocks.OAK_LOG),
                        "mob_griefing=false must preserve tree logs");
            }
            helper.assertTrue(logs(chest) == 2 && logs(worker.getInventory()) == 0,
                    "The two existing logs must still be delivered");
        });
        for (int tick = 201; tick <= 640; tick++) {
            helper.runAtTickTime(tick, () -> session.citizens().tick(server));
        }
        helper.succeedWhen(() -> {
            helper.assertTrue(logs(chest) == 5 && logs(worker.getInventory()) == 0,
                    "Worker must resume harvesting after mob_griefing=true: chest=" + logs(chest)
                            + ", worker=" + logs(worker.getInventory()) + ", tree=" + helper.getBlockState(tree)
                            + ", leaves=" + helper.getBlockState(tree.above(3)));
            helper.assertTrue(helper.getBlockState(tree).is(Blocks.OAK_SAPLING), "Tree must be replanted after resuming");
        });
    }

    private static BlockPos growTestTree(GameTestHelper helper, int x) {
        return growTestTree(helper, x, 3);
    }

    private static BlockPos growTestTree(GameTestHelper helper, int x, int z) {
        var tree = arenaPos(x, 1, z);
        for (int y = 0; y < 3; y++) helper.setBlock(tree.above(y), Blocks.OAK_LOG);
        helper.setBlock(tree.above(3), Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.DISTANCE, 1));
        return tree;
    }

    @GameTest(structure = ARENA, maxTicks = 600)
    public void skipsTreeConnectedToBuildingAndHarvestsAnAlternative(GameTestHelper helper) {
        var chest = prepareGroundAndChest(helper);
        var mixed = growTestTree(helper, 3, 3);
        var beam = mixed.south();
        var wall = beam.south();
        helper.setBlock(beam, Blocks.OAK_LOG);
        helper.setBlock(wall, Blocks.OAK_PLANKS);
        var free = growTestTree(helper, 4, 1);
        var worker = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        worker.setNoAi(true);
        worker.getInventory().setItem(0, new ItemStack(Items.OAK_SAPLING, 2));
        var session = session(helper, 1, 1);
        tickCitizens(helper, session, 580);

        helper.runAtTickTime(579, () -> {
            helper.assertTrue(helper.getBlockState(beam).is(Blocks.OAK_LOG), "Building beam must survive");
            helper.assertTrue(helper.getBlockState(wall).is(Blocks.OAK_PLANKS), "Building wall must survive");
            for (int y = 0; y < 3; y++) {
                helper.assertTrue(helper.getBlockState(mixed.above(y)).is(Blocks.OAK_LOG), "Joined trunk must remain whole");
            }
            helper.assertTrue(helper.getBlockState(free).is(Blocks.OAK_SAPLING), "Separate tree must be harvested and replanted");
            helper.assertTrue(logs(chest) == 3 && logs(worker.getInventory()) == 0, "Deliver exactly the three separate tree logs");
            helper.succeed();
        });
    }

    /** Дом из одних брёвен под естественной кроной: без отметок игрока его не отличить от дерева. */
    @GameTest(structure = ARENA, maxTicks = 1000)
    public void keepsPlayerLogHouseTouchingNaturalCrown(GameTestHelper helper) {
        var chest = prepareGroundAndChest(helper);
        var house = buildLogHouseUnderCrown(helper, true);
        var trunk = arenaPos(6, 1, 5);
        var free = growTestTree(helper, 4, 1);
        var worker = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        worker.getInventory().setItem(0, new ItemStack(Items.OAK_SAPLING, 2));
        var session = session(helper, 1, 1);
        tickCitizens(helper, session, 990);

        helper.succeedWhen(() -> {
            for (var log : house) helper.assertTrue(helper.getBlockState(log).is(Blocks.OAK_LOG), "Player log house must survive");
            for (int y = 0; y < 3; y++) {
                helper.assertTrue(helper.getBlockState(trunk.above(y)).is(Blocks.OAK_LOG), "Trunk joined to the house must remain whole");
            }
            helper.assertTrue(helper.getBlockState(free).is(Blocks.OAK_SAPLING), "Separate tree must be harvested and replanted");
            helper.assertTrue(logs(chest) == 3 && logs(worker.getInventory()) == 0, "Deliver exactly the three separate tree logs");
        });
    }

    /** Контроль: та же постройка без отметок рубится как дерево, значит защиту даёт именно учёт координат. */
    @GameTest(structure = ARENA, maxTicks = 1000)
    public void unmarkedLogHouseUnderCrownIsIndistinguishableFromTree(GameTestHelper helper) {
        prepareGroundAndChest(helper);
        var house = buildLogHouseUnderCrown(helper, false);
        helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        var session = session(helper, 1, 1);
        tickCitizens(helper, session, 990);

        helper.succeedWhen(() -> {
            for (var log : house) helper.assertTrue(!helper.getBlockState(log).is(Blocks.OAK_LOG), "Unmarked log house is harvested");
        });
    }

    /** Стена 2×2 из брёвен, к которой примыкают естественный ствол (6,1..3,5) и его крона. */
    private static List<BlockPos> buildLogHouseUnderCrown(GameTestHelper helper, boolean byPlayer) {
        var player = helper.makeMockPlayer(GameType.SURVIVAL);
        var house = List.of(arenaPos(5, 1, 6), arenaPos(6, 1, 6), arenaPos(5, 2, 6), arenaPos(6, 2, 6));
        for (var log : house) {
            if (byPlayer) ProtectedBlocksGameTest.placeAsPlayer(helper, player, Items.OAK_LOG, log);
            else helper.setBlock(log, Blocks.OAK_LOG);
        }
        var crown = Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.DISTANCE, 1);
        helper.setBlock(arenaPos(5, 3, 6), crown);
        helper.setBlock(arenaPos(6, 3, 6), crown);
        growTestTree(helper, 6, 5);
        for (var log : house) {
            helper.assertTrue(helper.getBlockState(log).is(Blocks.OAK_LOG), "House log must be placed");
            helper.assertTrue(ProtectedBlocks.isProtected(helper.getLevel(), helper.absolutePos(log)) == byPlayer,
                    "Only player-placed house logs are protected");
        }
        return house;
    }

    @GameTest(structure = ARENA, maxTicks = 300)
    public void allWorkersProgressUnderOneUpdateBudget(GameTestHelper helper) {
        var chest = prepareGroundAndChest(helper);
        var first = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        var second = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 4));
        CitizenRoles.set(first, Profession.LUMBERJACK);
        CitizenRoles.set(second, Profession.LUMBERJACK);
        first.getInventory().setItem(0, new ItemStack(Items.OAK_LOG, 2));
        second.getInventory().setItem(0, new ItemStack(Items.OAK_LOG, 3));
        var session = session(helper, 1, 0);
        tickCitizens(helper, session, 290);

        helper.succeedWhen(() -> {
            int delivered = logs(chest);
            helper.assertTrue(session.citizens().workers() == 2 && delivered == 5,
                    "Both registered workers must deliver with budget 1: chest=" + delivered
                            + ", first=" + logs(first.getInventory()) + ", second=" + logs(second.getInventory()));
            helper.assertTrue(logs(first.getInventory()) + logs(second.getInventory()) == 0,
                    "Delivered items must leave both inventories");
        });
    }

    @GameTest(structure = ARENA, maxTicks = 500)
    public void retriesAnotherChestWhenNearestHasNoCompatibleSpace(GameTestHelper helper) {
        var nearest = prepareGroundAndChest(helper);
        for (int slot = 0; slot < nearest.getContainerSize(); slot++) {
            nearest.setItem(slot, new ItemStack(Items.DIRT));
        }
        var farther = placeChest(helper, arenaPos(4, 1, 3));
        var worker = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        // Оба сундука в пределах доступа. Ванильное блуждание не должно выбирать другой сундук за контроллер.
        worker.setNoAi(true);
        worker.getInventory().setItem(0, new ItemStack(Items.OAK_LOG, 3));
        var session = session(helper, 1, 1);
        tickCitizens(helper, session, 490);

        helper.succeedWhen(() -> {
            helper.assertTrue(logs(farther) == 3 && logs(worker.getInventory()) == 0,
                    "Expected three logs in the farther chest: farther=" + logs(farther)
                            + ", worker=" + logs(worker.getInventory()));
            for (int slot = 0; slot < nearest.getContainerSize(); slot++) {
                var stack = nearest.getItem(slot);
                helper.assertTrue(stack.is(Items.DIRT) && stack.getCount() == 1, "Nearest chest must keep its contents");
            }
        });
    }

    @GameTest(structure = ARENA, maxTicks = 450)
    public void retainsCargoUntilAnAccessibleChestHasSpace(GameTestHelper helper) {
        var blocked = prepareGroundAndChest(helper);
        helper.setBlock(arenaPos(1, 2, 3), Blocks.STONE);
        var full = placeChest(helper, arenaPos(4, 1, 3));
        for (int slot = 0; slot < full.getContainerSize(); slot++) full.setItem(slot, new ItemStack(Items.DIRT, 64));
        var worker = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        worker.setNoAi(true);
        worker.getInventory().setItem(0, new ItemStack(Items.OAK_LOG, 48));
        var session = session(helper, 1, 1);
        tickCitizens(helper, session, 440);

        helper.runAtTickTime(190, () -> {
            helper.assertTrue(blocked.isEmpty(), "A chest with a blocked lid must not accept deliveries");
            helper.assertTrue(logs(full) == 0 && logs(worker.getInventory()) == 48,
                    "Worker must keep all cargo while storage is unavailable");
            full.setItem(0, ItemStack.EMPTY);
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(logs(full) == 48 && logs(worker.getInventory()) == 0, "Deliver all cargo once space opens");
            helper.assertTrue(blocked.isEmpty(), "Blocked chest must remain empty");
            for (int slot = 1; slot < full.getContainerSize(); slot++) {
                var stack = full.getItem(slot);
                helper.assertTrue(stack.is(Items.DIRT) && stack.getCount() == 64, "Untouched dirt stacks must stay full");
            }
        });
    }

    @GameTest(structure = ARENA, maxTicks = 240)
    public void neverDeliversToAStorageLinkedToAnotherVillage(GameTestHelper helper) {
        verifyForeignStorage(helper, false);
    }

    @GameTest(structure = ARENA, maxTicks = 240)
    public void rechecksWarehouseOwnershipBeforeUnloading(GameTestHelper helper) {
        verifyForeignStorage(helper, true);
    }

    @GameTest(structure = ARENA, maxTicks = 240)
    public void deliveryAppearsInStockInsteadOfInAnExtraChest(GameTestHelper helper) {
        prepareGroundAndChest(helper);
        var extra = placeChest(helper, arenaPos(3, 1, 3));
        placeWarehousePair(helper, 2);
        var worker = helper.spawn(EntityType.VILLAGER, arenaPos(4, 1, 3));
        worker.setNoAi(true);
        worker.getInventory().setItem(0, new ItemStack(Items.OAK_LOG, 48));
        var session = session(helper, 1, 1);
        var village = session.villages().villages().getFirst();
        session.warehouses().importPlan(plan(helper, village.id(), helper.absolutePos(arenaPos(2, 1, 3)), -3));
        tickCitizens(helper, session, 230);

        helper.succeedWhen(() -> {
            helper.assertTrue(extra.isEmpty(), "Unregistered chest received " + logs(extra) + " logs");
            var stock = WarehouseStock.read(helper.getLevel(), village, session.warehouses());
            helper.assertTrue(stock.items().getOrDefault(net.minecraft.resources.Identifier.withDefaultNamespace("oak_log"), 0L) == 48
                    && logs(worker.getInventory()) == 0, "Delivery must appear in registered stock exactly once");
        });
    }

    private static void verifyForeignStorage(GameTestHelper helper, boolean transferAfterSelection) {
        prepareGroundAndChest(helper);
        var foreignChests = placeWarehousePair(helper, 1);
        var localChest = placeChest(helper, arenaPos(4, 1, 3));
        var worker = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        worker.setNoAi(true);
        worker.getInventory().setItem(0, new ItemStack(Items.OAK_LOG, 48));
        var session = session(helper, 1, 1);
        var foreignCenter = helper.absolutePos(arenaPos(6, 1, 3));
        var dimension = helper.getLevel().dimension().identifier().toString();
        var foreign = VillageId.create();
        session.villages().register(new Village(foreign, new VillageLocation(dimension, foreignCenter.getX(),
                foreignCenter.getY(), foreignCenter.getZ()), 9, Set.of(), VillageState.DORMANT, 0));
        var initialOwner = transferAfterSelection ? session.villages().villages().getFirst().id() : foreign;
        var plan = plan(helper, initialOwner, foreignCenter, -4);
        session.warehouses().importPlan(plan);
        tickCitizens(helper, session, 230);
        if (transferAfterSelection) {
            // Первый рабочий тик выбирает сундук. На следующем тике начнётся передача.
            helper.runAtTickTime(41, () -> session.warehouses().linkVillage(plan.id(), Optional.of(foreign.value())));
        }

        helper.succeedWhen(() -> {
            int wrong = foreignChests.stream().mapToInt(LumberjackGameTest::logs).sum();
            helper.assertTrue(wrong == 0, "Foreign warehouse received " + wrong + " logs");
            helper.assertTrue(logs(localChest) == 48 && logs(worker.getInventory()) == 0,
                    "Deliver exactly 48 logs to storage outside the other village's warehouse");
        });
    }

    private static List<ChestBlockEntity> placeWarehousePair(GameTestHelper helper, int x) {
        var level = helper.getLevel();
        var left = helper.absolutePos(arenaPos(x, 1, 4));
        var right = helper.absolutePos(arenaPos(x, 1, 3));
        var state = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.WEST);
        level.setBlock(left, state.setValue(ChestBlock.TYPE, ChestType.LEFT), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        level.setBlock(right, state.setValue(ChestBlock.TYPE, ChestType.RIGHT), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        return List.of((ChestBlockEntity) level.getBlockEntity(left), (ChestBlockEntity) level.getBlockEntity(right));
    }

    private static WarehousePlan plan(GameTestHelper helper, VillageId owner, BlockPos center, int originX) {
        var dimension = helper.getLevel().dimension().identifier().toString();
        var origin = helper.absolutePos(arenaPos(originX, 0, 2));
        var sites = List.of(
                new WarehousePlanner.Site(origin.getX(), origin.getY(), origin.getZ(), 0, 0),
                new WarehousePlanner.Site(origin.getX() - 16, origin.getY(), origin.getZ(), 0, 1),
                new WarehousePlanner.Site(origin.getX() - 32, origin.getY(), origin.getZ(), 0, 2));
        var structure = "minecraft:village_plains";
        int chunkX = center.getX() >> 4;
        int chunkZ = center.getZ() >> 4;
        var warehouseId = WarehousePlan.keyId(dimension, structure, chunkX, chunkZ);
        return new WarehousePlan(warehouseId,
                dimension, structure, chunkX, chunkZ, 1, center.getX(), center.getY(), center.getZ(),
                new WarehousePlanner.Result(sites, WarehousePlanner.Reason.READY, Map.of(), 3, 0, 0),
                java.util.Collections.nCopies(3, WarehousePlan.Inspection.VERIFIED), Optional.of(owner.value()));
    }

    private static ChestBlockEntity prepareGroundAndChest(GameTestHelper helper) {
        for (int x = 0; x < 8; x++) {
            for (int z = 0; z < 8; z++) helper.setBlock(arenaPos(x, 0, z), Blocks.DIRT);
        }
        return placeChest(helper, arenaPos(1, 1, 3));
    }

    private static ChestBlockEntity placeChest(GameTestHelper helper, BlockPos chest) {
        helper.setBlock(chest, Blocks.CHEST);
        return (ChestBlockEntity) helper.getLevel().getBlockEntity(helper.absolutePos(chest));
    }

    private static ServerSession session(GameTestHelper helper, int budget, int quota) {
        var defaults = AulConfig.defaults();
        var session = new ServerSession(new AulConfig(1, defaults.general(), defaults.villages(),
                new AulConfig.Citizens(true, budget, quota, 0), defaults.economy(), defaults.construction()));
        var level = helper.getLevel();
        var center = helper.absolutePos(arenaPos(2, 1, 3));
        session.villages().register(new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                center.getX(), center.getY(), center.getZ()), 9, Set.of(), VillageState.ACTIVE, 0));
        return session;
    }

    private static BlockPos arenaPos(int x, int y, int z) {
        // Соседние Game Tests находятся за пределами поиска деревьев и сундуков.
        return new BlockPos(20 + x, y, 20 + z);
    }

    private static void tickCitizens(GameTestHelper helper, ServerSession session, int ticks) {
        var level = helper.getLevel();
        for (int tick = 1; tick <= ticks; tick++) {
            helper.runAtTickTime(tick, () -> session.citizens().tick(level.getServer()));
        }
    }

    private static int logs(Container container) {
        int count = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (stack.is(Items.OAK_LOG)) count += stack.getCount();
        }
        return count;
    }
}
