package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.ItemSpec;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.integration.fabric.VillageEconomy;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntConsumer;

/**
 * Лесоруб по заказам работ (docs/ECONOMY_PLAN.md, задача A18). У неподвижного жителя в пределах рубки дуб (ближе)
 * и ель (дальше), рядом сундук у центра поселения. Заказы публикуются прямо на доску сессии, как их будет публиковать
 * план запросов. Где проверяется «не рубить лишнее», тест сам снимает заказ, когда на складе набралось его количество, —
 * так план пересчитывает заказы по остаткам склада.
 */
public final class LumberjackOrdersGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final BlockPos WORKER = arenaPos(2, 1, 3);
    private static final BlockPos CHEST = arenaPos(1, 1, 3);
    /** Квадрат расстояния от жителя 5: ближайшее дерево. */
    private static final BlockPos OAK = arenaPos(3, 1, 1);
    /** Квадрат расстояния 8: дальше дуба, но тоже в пределах рубки (3 блока). */
    private static final BlockPos SPRUCE = arenaPos(4, 1, 5);
    private static final int TREE_HEIGHT = 3;

    @GameTest(structure = ARENA, maxTicks = 360)
    public void spruceOrderFellsSpruceAndKeepsNearerOak(GameTestHelper helper) {
        var scene = new Scene(helper, true);
        scene.publish(List.of(order("spruce", "minecraft:spruce_log", 3, 300)));
        scene.run(300, tick -> {
            scene.assertTree(OAK, Blocks.OAK_LOG, "Oak matches no order and must stay whole, tick " + tick);
            if (tick < 300) return;
            // В инвентаре дубовый саженец лежит первым: сажается всё равно еловый — порода срубленного дерева.
            helper.assertTrue(helper.getBlockState(SPRUCE).is(Blocks.SPRUCE_SAPLING),
                    "Spruce must be felled and replanted with spruce, got " + helper.getBlockState(SPRUCE));
            scene.assertDelivered(3, 0);
            scene.assertStage("нет деревьев для заказа minecraft:spruce_log");
            helper.succeed();
        });
    }

    @GameTest(structure = ARENA, maxTicks = 360)
    public void tagOrderFellsTheNearestTreeAndDeliversBeforeMore(GameTestHelper helper) {
        var scene = new Scene(helper, true);
        var pending = new ArrayList<>(List.of(order("logs", "#minecraft:logs", 3, 200)));
        scene.publish(pending);
        scene.run(300, tick -> {
            scene.replan(pending);
            // Три бревна дуба покрывают заказ: лесоруб сначала сдаёт их, и план снимает заказ до следующего дерева.
            scene.assertTree(SPRUCE, Blocks.SPRUCE_LOG, "Farther spruce must stay whole, tick " + tick);
            if (tick < 300) return;
            helper.assertTrue(helper.getBlockState(OAK).is(Blocks.OAK_SAPLING),
                    "Nearest oak must be felled and replanted, got " + helper.getBlockState(OAK));
            helper.assertTrue(pending.isEmpty(), "Delivered logs must fulfil the order: " + pending);
            scene.assertDelivered(0, 3);
            scene.assertStage("нет заказов");
            helper.succeed();
        });
    }

    @GameTest(structure = ARENA, maxTicks = 460)
    public void higherPriorityOrderFirstAndOrderWithoutTreesIsSkipped(GameTestHelper helper) {
        var scene = new Scene(helper, true);
        var pending = new ArrayList<>(List.of(
                order("birch", "minecraft:birch_log", 3, 500),
                order("spruce", "minecraft:spruce_log", 3, 300),
                order("oak", "minecraft:oak_log", 3, 100)));
        scene.publish(pending);
        int[] felled = new int[2];
        scene.run(400, tick -> {
            scene.replan(pending);
            if (felled[0] == 0 && !helper.getBlockState(OAK).is(BlockTags.LOGS)) felled[0] = tick;
            if (felled[1] == 0 && !helper.getBlockState(SPRUCE).is(BlockTags.LOGS)) felled[1] = tick;
            if (tick < 400) return;
            helper.assertTrue(felled[1] > 0 && felled[0] > felled[1],
                    "Spruce (300) must be felled before the nearer oak (100): spruce=" + felled[1] + ", oak=" + felled[0]);
            helper.assertTrue(helper.getBlockState(OAK).is(Blocks.OAK_SAPLING) && helper.getBlockState(SPRUCE).is(Blocks.SPRUCE_SAPLING),
                    "Each stump gets a sapling of its own species");
            helper.assertTrue(pending.size() == 1 && pending.getFirst().id().equals("birch"), "Only the birch order remains: " + pending);
            scene.assertDelivered(3, 3);
            scene.assertStage("нет деревьев для заказа minecraft:birch_log");
            helper.succeed();
        });
    }

    @GameTest(structure = ARENA, maxTicks = 700)
    public void managedVillageWithoutOrdersKeepsTreesAndDeliversCargo(GameTestHelper helper) {
        var scene = new Scene(helper, false);
        scene.worker.getInventory().setItem(2, new ItemStack(Items.OAK_LOG, 2));
        scene.publish(List.of());
        // Работа начинается после обхода жителей на 40-м тике: дерево стоит 600 рабочих тиков.
        scene.run(640, tick -> {
            scene.assertTree(OAK, Blocks.OAK_LOG, "Managed village without orders must not fell trees, tick " + tick);
            if (tick < 640) return;
            scene.assertDelivered(0, 2);
            scene.assertStage("нет заказов");
            helper.succeed();
        });
    }

    @GameTest(structure = ARENA, maxTicks = 360)
    public void orderWithdrawnWhileChoppingLeavesTheTreeStanding(GameTestHelper helper) {
        var scene = new Scene(helper, true);
        scene.publish(List.of(order("spruce", "minecraft:spruce_log", 64, 300)));
        scene.run(300, tick -> {
            if (tick == 70) {
                helper.assertTrue(scene.stage().equals("CHOP"), "Worker must already chop the spruce, stage=" + scene.stage());
                // План пересчитал остатки: брёвна больше не нужны.
                scene.publish(List.of());
            }
            scene.assertTree(SPRUCE, Blocks.SPRUCE_LOG, "Withdrawn order must stop chopping, tick " + tick);
            scene.assertTree(OAK, Blocks.OAK_LOG, "Oak matches no order, tick " + tick);
            if (tick < 300) return;
            scene.assertDelivered(0, 0);
            scene.assertStage("нет заказов");
            helper.succeed();
        });
    }

    /** Контроль: без публикаций поселение неуправляемое, и лесоруб, как раньше, рубит ближайшее дерево любой породы. */
    @GameTest(structure = ARENA, maxTicks = 360)
    public void unmanagedVillageFellsTheNearestTreeOfAnySpecies(GameTestHelper helper) {
        var scene = new Scene(helper, true);
        int[] felled = new int[2];
        scene.run(300, tick -> {
            if (felled[0] == 0 && !helper.getBlockState(OAK).is(BlockTags.LOGS)) felled[0] = tick;
            if (felled[1] == 0 && !helper.getBlockState(SPRUCE).is(BlockTags.LOGS)) felled[1] = tick;
            if (tick < 300) return;
            helper.assertTrue(!scene.session.citizens().orders().managed(scene.village.id()), "Village must stay unmanaged");
            helper.assertTrue(felled[0] > 0 && felled[1] > felled[0],
                    "Nearest oak first, then spruce: oak=" + felled[0] + ", spruce=" + felled[1]);
            helper.assertTrue(helper.getBlockState(OAK).is(Blocks.OAK_SAPLING) && helper.getBlockState(SPRUCE).is(Blocks.SPRUCE_SAPLING),
                    "Each stump gets a sapling of its own species");
            scene.assertDelivered(3, 3);
            scene.assertStage("SEARCH");
            helper.succeed();
        });
    }

    private static WorkOrder order(String id, String item, long count, int priority) {
        return new WorkOrder(id, Profession.LUMBERJACK, ItemSpec.parse(item), count, priority, "", "test");
    }

    private static BlockPos arenaPos(int x, int y, int z) {
        // Как в LumberjackGameTest: соседние Game Tests находятся за пределами поиска деревьев и сундуков.
        return new BlockPos(20 + x, y, 20 + z);
    }

    private static int count(Container container, Item item) {
        int count = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (stack.is(item)) count += stack.getCount();
        }
        return count;
    }

    private static final class Scene {
        final GameTestHelper helper;
        final ServerSession session = new ServerSession(AulConfig.defaults());
        final Village village;
        final Villager worker;
        final ChestBlockEntity chest;

        Scene(GameTestHelper helper, boolean spruce) {
            this.helper = helper;
            var level = helper.getLevel();
            // Лесоруб работает только днём; сценарий короче 800 тиков.
            if (level.getDayTime() % 24000 > 11500 - 800) level.setDayTime(1000);
            for (int x = 0; x < 8; x++) {
                for (int z = 0; z < 8; z++) helper.setBlock(arenaPos(x, 0, z), Blocks.DIRT);
            }
            helper.setBlock(CHEST, Blocks.CHEST);
            chest = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(CHEST));
            tree(OAK, Blocks.OAK_LOG, Blocks.OAK_LEAVES);
            if (spruce) tree(SPRUCE, Blocks.SPRUCE_LOG, Blocks.SPRUCE_LEAVES);
            worker = helper.spawn(EntityType.VILLAGER, WORKER);
            CitizenRoles.set(worker, Profession.LUMBERJACK);
            // Дерево и сундук в пределах доступа: выбор цели делает только контроллер, а не блуждание.
            worker.setNoAi(true);
            worker.getInventory().setItem(0, new ItemStack(Items.OAK_SAPLING));
            worker.getInventory().setItem(1, new ItemStack(Items.SPRUCE_SAPLING));
            var center = helper.absolutePos(WORKER);
            village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                    center.getX(), center.getY(), center.getZ()), 9, Set.of(), VillageState.ACTIVE, 0);
            session.villages().register(village);
        }

        private void tree(BlockPos base, Block log, Block leaves) {
            for (int y = 0; y < TREE_HEIGHT; y++) helper.setBlock(base.above(y), log);
            helper.setBlock(base.above(TREE_HEIGHT), leaves.defaultBlockState().setValue(LeavesBlock.DISTANCE, 1));
        }

        void publish(List<WorkOrder> orders) {
            session.citizens().orders().publish(village.id(), "test", orders);
        }

        /** Как план запросов: заказ снимается, когда на складе набралось его количество. */
        void replan(List<WorkOrder> pending) {
            if (pending.removeIf(order -> stock(order.item()) >= order.count())) publish(pending);
        }

        long stock(ItemSpec spec) {
            long count = 0;
            for (int slot = 0; slot < chest.getContainerSize(); slot++) {
                var stack = chest.getItem(slot);
                if (stack.isEmpty()) continue;
                if (spec.matches(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), VillageEconomy.CATALOG)) {
                    count += stack.getCount();
                }
            }
            return count;
        }

        void run(int ticks, IntConsumer afterTick) {
            var server = helper.getLevel().getServer();
            for (int tick = 1; tick <= ticks; tick++) {
                int current = tick;
                helper.runAtTickTime(tick, () -> {
                    session.citizens().tick(server);
                    afterTick.accept(current);
                });
            }
        }

        void assertTree(BlockPos base, Block log, String message) {
            for (int y = 0; y < TREE_HEIGHT; y++) helper.assertTrue(helper.getBlockState(base.above(y)).is(log), message);
        }

        void assertDelivered(int spruceLogs, int oakLogs) {
            var inventory = worker.getInventory();
            helper.assertTrue(count(chest, Items.SPRUCE_LOG) == spruceLogs && count(chest, Items.OAK_LOG) == oakLogs,
                    "Expected chest spruce=" + spruceLogs + ", oak=" + oakLogs + "; got spruce=" + count(chest, Items.SPRUCE_LOG)
                            + ", oak=" + count(chest, Items.OAK_LOG) + ", stage=" + stage());
            helper.assertTrue(count(inventory, Items.SPRUCE_LOG) + count(inventory, Items.OAK_LOG) == 0,
                    "Worker must keep no logs: spruce=" + count(inventory, Items.SPRUCE_LOG) + ", oak=" + count(inventory, Items.OAK_LOG));
        }

        String stage() { return session.citizens().jobStage(worker.getUUID()).orElse("none"); }

        void assertStage(String expected) {
            helper.assertTrue(stage().equals(expected), "Expected stage '" + expected + "', got '" + stage() + "'");
        }
    }
}
