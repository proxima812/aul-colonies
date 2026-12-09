package net.aulcolonies;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntConsumer;

/**
 * Лесоруб и путь, прерванный препятствием: недостижимая цель исключается после одной ограниченной попытки,
 * житель выбирает другое дерево или сундук, чужие блоки и груз сохраняются. Жители движутся ванильным мозгом.
 */
public final class LumberjackPathGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";

    @GameTest(structure = ARENA, maxTicks = 1150)
    public void skipsTreesBehindWallAndOnLedgeThenHarvestsReachableTree(GameTestHelper helper) {
        floor(helper);
        var chest = placeChest(helper, arenaPos(-2, 1, 3));
        var walled = growTree(helper, arenaPos(6, 1, 3), 3);
        var wall = ring(helper, 3, 9, 0, 6);
        var ledge = arenaPos(0, 5, -5);
        for (int y = 0; y < 5; y++) helper.setBlock(arenaPos(0, y, -5), Blocks.DIRT);
        growTree(helper, ledge, 2);
        var reachable = growTree(helper, arenaPos(-7, 1, 8), 3);
        var worker = spawnLumberjack(helper, arenaPos(0, 1, 3));
        worker.getInventory().setItem(0, new ItemStack(Items.OAK_SAPLING));
        var walledAttempts = new Attempts(helper, worker, Set.of(walled));
        var ledgeAttempts = new Attempts(helper, worker, Set.of(ledge));
        run(helper, session(helper), 1100, tick -> { walledAttempts.poll(tick); ledgeAttempts.poll(tick); });

        helper.succeedWhen(() -> {
            helper.assertTrue(helper.getBlockState(reachable).is(Blocks.OAK_SAPLING), "Reachable tree must be harvested and replanted");
            helper.assertTrue(logs(chest) == 3 && logs(worker.getInventory()) == 0,
                    "Deliver exactly the reachable tree: chest=" + logs(chest) + ", worker=" + logs(worker.getInventory()) + ", worker at "
                            + helper.relativePos(worker.blockPosition()) + ", walled attempts " + walledAttempts + ", ledge attempts " + ledgeAttempts
                            + ", walled tree " + helper.getBlockState(walled) + ", ledge tree " + helper.getBlockState(ledge) + ", tags " + worker.getTags());
            assertLogs(helper, walled, 3, "Walled tree must stay whole");
            assertLogs(helper, ledge, 2, "Tree on the ledge must stay whole");
            assertStone(helper, wall);
            helper.assertTrue(walledAttempts.count() == 1 && ledgeAttempts.count() == 1,
                    "Each unreachable tree gets one bounded attempt: walled=" + walledAttempts
                            + ", ledge=" + ledgeAttempts);
        });
    }

    @GameTest(structure = ARENA, maxTicks = 950)
    public void abandonsTreeWhosePathIsBlockedWhileWalking(GameTestHelper helper) {
        floor(helper);
        var chest = placeChest(helper, arenaPos(-2, 1, 3));
        var blocked = growTree(helper, arenaPos(8, 1, 3), 3);
        var reachable = growTree(helper, arenaPos(-7, 1, 8), 3);
        var worker = spawnLumberjack(helper, arenaPos(0, 1, 3));
        worker.getInventory().setItem(0, new ItemStack(Items.OAK_SAPLING));
        var attempts = new Attempts(helper, worker, Set.of(blocked));
        var wall = new ArrayList<BlockPos>();
        run(helper, session(helper), 900, tick -> {
            attempts.poll(tick);
            if (tick != 52) return;
            helper.assertTrue(attempts.count() == 1, "Worker must already be walking to the nearest tree");
            helper.assertTrue(worker.getX() < helper.absolutePos(arenaPos(5, 1, 3)).getX(), "Wall must close in front of the worker");
            wall.addAll(ring(helper, 5, 11, 0, 6));
        });

        helper.succeedWhen(() -> {
            helper.assertTrue(!wall.isEmpty(), "Wall must be built during the walk");
            helper.assertTrue(helper.getBlockState(reachable).is(Blocks.OAK_SAPLING), "Alternative tree must be harvested and replanted");
            helper.assertTrue(logs(chest) == 3 && logs(worker.getInventory()) == 0,
                    "Deliver exactly the alternative tree: chest=" + logs(chest) + ", worker=" + logs(worker.getInventory()));
            assertLogs(helper, blocked, 3, "Enclosed tree must stay whole");
            assertStone(helper, wall);
            helper.assertTrue(attempts.count() == 1, "Blocked tree must not be retried, attempts=" + attempts);
        });
    }

    @GameTest(structure = ARENA, maxTicks = 650)
    public void deliversElsewhereWhenWarehouseChestIsCutOffDuringDelivery(GameTestHelper helper) {
        floor(helper);
        var near = placeDoubleChest(helper, arenaPos(5, 1, 4), arenaPos(5, 1, 3));
        var far = placeChest(helper, arenaPos(-6, 1, 3));
        var worker = spawnLumberjack(helper, arenaPos(0, 1, 3));
        worker.getInventory().setItem(0, new ItemStack(Items.OAK_LOG, 48));
        var attempts = new Attempts(helper, worker, Set.of(arenaPos(5, 1, 3), arenaPos(5, 1, 4)));
        var wall = new ArrayList<BlockPos>();
        run(helper, session(helper), 600, tick -> {
            attempts.poll(tick);
            if (tick != 50) return;
            helper.assertTrue(attempts.count() == 1, "Worker must already be walking to the nearest chest");
            helper.assertTrue(worker.getX() < helper.absolutePos(arenaPos(3, 1, 3)).getX(), "Wall must close in front of the worker");
            wall.addAll(ring(helper, 3, 7, 1, 6));
        });

        helper.succeedWhen(() -> {
            helper.assertTrue(!wall.isEmpty(), "Wall must be built during the delivery");
            helper.assertTrue(logs(far) == 48 && logs(worker.getInventory()) == 0,
                    "All cargo must reach the other chest: far=" + logs(far) + ", worker=" + logs(worker.getInventory()));
            helper.assertTrue(logs(near) == 0 && droppedLogs(helper) == 0, "No cargo may end up elsewhere");
            assertStone(helper, wall);
            helper.assertTrue(attempts.count() == 1, "Both halves of the cut-off chest count as one target, attempts=" + attempts);
        });
    }

    @GameTest(structure = ARENA, maxTicks = 500)
    public void keepsCargoWhenTheOnlyChestIsUnreachable(GameTestHelper helper) {
        floor(helper);
        var chest = placeChest(helper, arenaPos(5, 1, 3));
        var wall = ring(helper, 3, 7, 1, 5);
        var worker = spawnLumberjack(helper, arenaPos(0, 1, 3));
        worker.getInventory().setItem(0, new ItemStack(Items.OAK_LOG, 48));
        var attempts = new Attempts(helper, worker, Set.of(arenaPos(5, 1, 3)));
        run(helper, session(helper), 480, attempts::poll);

        helper.succeedWhen(() -> {
            helper.assertTrue(logs(worker.getInventory()) == 48 && logs(chest) == 0 && droppedLogs(helper) == 0,
                    "Worker must keep all 48 logs: worker=" + logs(worker.getInventory()) + ", chest=" + logs(chest)
                            + ", dropped=" + droppedLogs(helper));
            assertStone(helper, wall);
            helper.assertTrue(attempts.count() == 1 && !attempts.active(), "Unreachable chest gets one bounded attempt, attempts="
                    + attempts);
        });
    }

    /**
     * Попытка — непрерывный отрезок времени, когда цель ходьбы жителя указывает на отслеживаемые блоки.
     * Разрывы короче {@link #GAP} относятся к той же попытке (ванильный мозг может на тик стереть цель).
     */
    private static final class Attempts {
        private static final int GAP = 40;
        private final Villager worker;
        private final Set<BlockPos> targets;
        private int count;
        private int last = -GAP - 1;
        private int lastPoll;
        private final List<String> starts = new ArrayList<>();

        Attempts(GameTestHelper helper, Villager worker, Set<BlockPos> relative) {
            this.worker = worker;
            this.targets = Set.copyOf(relative.stream().map(helper::absolutePos).toList());
        }

        void poll(int tick) {
            lastPoll = tick;
            var target = worker.getBrain().getMemory(MemoryModuleType.WALK_TARGET)
                    .map(walk -> walk.getTarget().currentBlockPosition()).orElse(null);
            if (target == null || !targets.contains(target)) return;
            if (tick - last > GAP) {
                count++;
                starts.add(tick + "@" + target.toShortString());
            }
            last = tick;
        }

        int count() { return count; }

        boolean active() { return lastPoll - last <= GAP; }

        @Override
        public String toString() { return count + " " + starts; }
    }

    private static void run(GameTestHelper helper, ServerSession session, int ticks, IntConsumer afterTick) {
        var server = helper.getLevel().getServer();
        // Жители арены сразу свои: обход сессии соседнего сценария (с обнаружением деревень) иначе мог присвоить их первым.
        var village = session.villages().villages().getFirst().id();
        for (var villager : helper.getLevel().getEntitiesOfClass(Villager.class, helper.getBounds())) CitizenRoles.setHome(villager, village);
        for (int tick = 1; tick <= ticks; tick++) {
            int current = tick;
            helper.runAtTickTime(tick, () -> {
                session.citizens().tick(server);
                afterTick.accept(current);
            });
        }
    }

    private static Villager spawnLumberjack(GameTestHelper helper, BlockPos pos) {
        var worker = helper.spawn(EntityType.VILLAGER, pos);
        CitizenRoles.set(worker, Profession.LUMBERJACK);
        // Работа начинается после первого обхода жителей (тик 40); до него житель не блуждает.
        worker.setNoAi(true);
        helper.runAtTickTime(39, () -> worker.setNoAi(false));
        return worker;
    }

    private static void floor(GameTestHelper helper) {
        for (int x = -9; x <= 11; x++) {
            for (int z = -6; z <= 10; z++) helper.setBlock(arenaPos(x, 0, z), Blocks.DIRT);
        }
    }

    /** Замкнутая каменная стена высотой три блока по периметру прямоугольника. */
    private static List<BlockPos> ring(GameTestHelper helper, int minX, int maxX, int minZ, int maxZ) {
        var blocks = new ArrayList<BlockPos>();
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (x != minX && x != maxX && z != minZ && z != maxZ) continue;
                for (int y = 0; y <= 2; y++) {
                    var pos = arenaPos(x, y, z);
                    helper.setBlock(pos, Blocks.STONE);
                    blocks.add(pos);
                }
            }
        }
        return blocks;
    }

    private static BlockPos growTree(GameTestHelper helper, BlockPos base, int height) {
        for (int y = 0; y < height; y++) helper.setBlock(base.above(y), Blocks.OAK_LOG);
        helper.setBlock(base.above(height), Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.DISTANCE, 1));
        return base;
    }

    private static void assertLogs(GameTestHelper helper, BlockPos base, int height, String message) {
        for (int y = 0; y < height; y++) helper.assertTrue(helper.getBlockState(base.above(y)).is(Blocks.OAK_LOG), message);
    }

    private static void assertStone(GameTestHelper helper, List<BlockPos> wall) {
        for (var pos : wall) helper.assertTrue(helper.getBlockState(pos).is(Blocks.STONE), "Wall block at " + pos + " must survive");
    }

    private static ChestBlockEntity placeChest(GameTestHelper helper, BlockPos chest) {
        helper.setBlock(chest, Blocks.CHEST);
        return (ChestBlockEntity) helper.getLevel().getBlockEntity(helper.absolutePos(chest));
    }

    private static Container placeDoubleChest(GameTestHelper helper, BlockPos left, BlockPos right) {
        var level = helper.getLevel();
        var state = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.WEST);
        var leftAbsolute = helper.absolutePos(left);
        var rightAbsolute = helper.absolutePos(right);
        level.setBlock(leftAbsolute, state.setValue(ChestBlock.TYPE, ChestType.LEFT), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        level.setBlock(rightAbsolute, state.setValue(ChestBlock.TYPE, ChestType.RIGHT), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        return ChestBlock.getContainer((ChestBlock) Blocks.CHEST, level.getBlockState(leftAbsolute), level, leftAbsolute, true);
    }

    private static ServerSession session(GameTestHelper helper) {
        var defaults = AulConfig.defaults();
        var session = new ServerSession(new AulConfig(1, defaults.general(), defaults.villages(),
                new AulConfig.Citizens(true, 1, 1, 0), defaults.economy(), defaults.construction()));
        var level = helper.getLevel();
        var center = helper.absolutePos(arenaPos(2, 1, 3));
        session.villages().register(new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                center.getX(), center.getY(), center.getZ()), 9, Set.of(), VillageState.ACTIVE, 0));
        return session;
    }

    private static BlockPos arenaPos(int x, int y, int z) {
        // Как в LumberjackGameTest: соседние Game Tests находятся за пределами поиска деревьев и сундуков.
        return new BlockPos(20 + x, y, 20 + z);
    }

    private static int droppedLogs(GameTestHelper helper) {
        var area = AABB.encapsulatingFullBlocks(helper.absolutePos(arenaPos(-12, -2, -10)), helper.absolutePos(arenaPos(14, 8, 14)));
        return helper.getLevel().getEntitiesOfClass(ItemEntity.class, area, item -> item.getItem().is(Items.OAK_LOG))
                .stream().mapToInt(item -> item.getItem().getCount()).sum();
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
