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
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.FarmBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;

/**
 * Фермер по заказам работ (docs/ECONOMY_PLAN.md, задача A21). Неподвижный житель стоит среди восьми грядок, до каждой
 * он дотягивается без ходьбы, сундук поселения — в двух блоках. В инвентаре семена нескольких культур, первыми лежат
 * семена пшеницы. Заказы публикуются прямо на доску сессии, как их публикует план запросов; где проверяется сдача,
 * тест сам снимает заказ, когда на складе набралось его количество, — так план пересчитывает заказы по остаткам склада.
 */
public final class FarmerOrdersGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final BlockPos WORKER = arenaPos(3, 1, 3);
    private static final BlockPos CHEST = arenaPos(1, 1, 3);
    /** Восемь клеток вокруг жителя: соседние по стороне — в одном блоке, по диагонали — в √2. */
    private static final List<BlockPos> PLOTS = List.of(arenaPos(2, 1, 2), arenaPos(3, 1, 2), arenaPos(4, 1, 2),
            arenaPos(2, 1, 3), arenaPos(4, 1, 3), arenaPos(2, 1, 4), arenaPos(3, 1, 4), arenaPos(4, 1, 4));
    private static final BlockPos NEAR_EAST = arenaPos(4, 1, 3);
    private static final BlockPos NEAR_WEST = arenaPos(2, 1, 3);
    private static final BlockPos NEAR_NORTH = arenaPos(3, 1, 2);
    private static final BlockPos NEAR_SOUTH = arenaPos(3, 1, 4);

    @GameTest(structure = ARENA, maxTicks = 300)
    public void beetrootOrderSowsEveryEmptyPlotWithBeetrootFromMixedInventory(GameTestHelper helper) {
        var scene = new Scene(helper, mixedSeeds());
        PLOTS.forEach(scene::emptyPlot);
        scene.publish(List.of(order("beetroot", "minecraft:beetroot", 64, 300)));
        scene.run(240, tick -> {
            for (var plot : PLOTS) {
                var state = helper.getBlockState(plot);
                helper.assertTrue(state.isAir() || state.is(Blocks.BEETROOTS), "Only beetroot may be sown, got " + state + " at tick " + tick);
            }
            if (tick < 240) return;
            for (var plot : PLOTS) scene.assertYoung(plot, Blocks.BEETROOTS);
            scene.assertCarried(Items.WHEAT_SEEDS, 16);
            scene.assertCarried(Items.CARROT, 16);
            scene.assertCarried(Items.BEETROOT_SEEDS, 16 - PLOTS.size());
            helper.assertTrue(scene.chest.isEmpty(), "Seeds within the keep limit stay with the farmer");
            scene.assertStage("SEARCH");
            helper.succeed();
        });
    }

    @GameTest(structure = ARENA, maxTicks = 300)
    public void higherPriorityOrderFirstGrowingCropsCoverOrdersAndOrderWithoutSeedsIsSkipped(GameTestHelper helper) {
        var scene = new Scene(helper, mixedSeeds());
        PLOTS.forEach(scene::emptyPlot);
        scene.publish(List.of(
                order("potato", "minecraft:potato", 64, 500),
                order("beetroot", "minecraft:beetroot", 3, 300),
                order("carrot", "minecraft:carrot", 4, 100)));
        var sown = new ArrayList<Block>();
        var seen = new HashMap<BlockPos, Block>();
        scene.run(240, tick -> {
            for (var plot : PLOTS) {
                var block = helper.getBlockState(plot).getBlock();
                if (block != Blocks.AIR && seen.put(plot, block) == null) sown.add(block);
            }
            if (tick < 240) return;
            // Картофеля нет — заказ 500 пропущен. Свёкла (300) раньше моркови (100); каждого — ровно по количеству заказа:
            // посаженная культура засчитывается заказу, хотя план её ещё не видит.
            helper.assertTrue(sown.equals(List.of(Blocks.BEETROOTS, Blocks.BEETROOTS, Blocks.BEETROOTS,
                            Blocks.CARROTS, Blocks.CARROTS, Blocks.CARROTS, Blocks.CARROTS)),
                    "Expected 3 beetroots then 4 carrots, sown " + sown);
            long empty = PLOTS.stream().filter(plot -> helper.getBlockState(plot).isAir()).count();
            helper.assertTrue(empty == 1, "Covered orders leave the last plot empty, empty=" + empty);
            scene.assertCarried(Items.BEETROOT_SEEDS, 13);
            scene.assertCarried(Items.CARROT, 12);
            scene.assertCarried(Items.WHEAT_SEEDS, 16);
            scene.assertStage("нет семян для заказа minecraft:potato");
            helper.succeed();
        });
    }

    @GameTest(structure = ARENA, maxTicks = 360)
    public void foodOrderKeepsTheHarvestedFoodCropAndSowsCarrotsFirst(GameTestHelper helper) {
        var scene = new Scene(helper, new ItemStack(Items.WHEAT_SEEDS, 16), new ItemStack(Items.POTATO, 16),
                new ItemStack(Items.CARROT, 16), new ItemStack(Items.BEETROOT_SEEDS, 16));
        scene.ripePlot(NEAR_EAST, Blocks.BEETROOTS);
        var empty = List.of(arenaPos(2, 1, 2), arenaPos(3, 1, 2), arenaPos(4, 1, 2));
        empty.forEach(scene::emptyPlot);
        scene.publish(List.of(order("food", "@food", 64, 300)));
        scene.run(300, tick -> {
            if (tick < 300) return;
            // Свёкла — еда, поэтому на её месте снова свёкла; на пустых грядках — морковь: она первая из еды в таблице
            // культур, хотя картофель лежит в инвентаре раньше. Пшеница — не еда и не сажается.
            scene.assertYoung(NEAR_EAST, Blocks.BEETROOTS);
            for (var plot : empty) scene.assertYoung(plot, Blocks.CARROTS);
            scene.assertCarried(Items.WHEAT_SEEDS, 16);
            scene.assertCarried(Items.POTATO, 16);
            scene.assertCarried(Items.CARROT, 13);
            scene.assertTotal(Items.BEETROOT, 1, 1);
            scene.assertTotal(Items.BEETROOT_SEEDS, 16 + 1 - 1, 16 + 4 - 1);
            helper.succeed();
        });
    }

    @GameTest(structure = ARENA, maxTicks = 360)
    public void managedVillageWithoutOrdersReplantsTheSameCropsAndLeavesEmptyPlots(GameTestHelper helper) {
        var scene = new Scene(helper, mixedSeeds());
        scene.ripePlot(NEAR_EAST, Blocks.BEETROOTS);
        scene.ripePlot(NEAR_NORTH, Blocks.CARROTS);
        scene.ripePlot(NEAR_SOUTH, Blocks.WHEAT);
        scene.emptyPlot(NEAR_WEST);
        scene.publish(List.of());
        scene.run(300, tick -> {
            helper.assertTrue(helper.getBlockState(NEAR_WEST).isAir(), "Empty plot must stay empty without orders, tick " + tick);
            if (tick < 300) return;
            scene.assertYoung(NEAR_EAST, Blocks.BEETROOTS);
            scene.assertYoung(NEAR_NORTH, Blocks.CARROTS);
            scene.assertYoung(NEAR_SOUTH, Blocks.WHEAT);
            scene.assertDelivered(Items.BEETROOT, 1);
            scene.assertDelivered(Items.WHEAT, 1);
            scene.assertTotal(Items.CARROT, 16 + 2 - 1, 16 + 5 - 1);
            scene.assertTotal(Items.BEETROOT_SEEDS, 16 + 1 - 1, 16 + 4 - 1);
            scene.assertTotal(Items.WHEAT_SEEDS, 16 + 1 - 1, 16 + 4 - 1);
            scene.assertStage("нет заказов");
            helper.succeed();
        });
    }

    /** Без публикаций поселение неуправляемое: пустая грядка — первым семенем инвентаря, собранная — той же культурой. */
    @GameTest(structure = ARENA, maxTicks = 360)
    public void unmanagedVillageReplantsTheSameCropAndSowsEmptyPlotWithTheFirstSeed(GameTestHelper helper) {
        var scene = new Scene(helper, mixedSeeds());
        scene.ripePlot(NEAR_EAST, Blocks.BEETROOTS);
        scene.ripePlot(NEAR_NORTH, Blocks.CARROTS);
        scene.ripePlot(NEAR_SOUTH, Blocks.WHEAT);
        scene.emptyPlot(NEAR_WEST);
        scene.run(300, tick -> {
            if (tick < 300) return;
            helper.assertTrue(!scene.session.citizens().orders().managed(scene.village.id()), "Village must stay unmanaged");
            // До исправления на месте свёклы и моркови сажалась пшеница — первое семя инвентаря.
            scene.assertYoung(NEAR_EAST, Blocks.BEETROOTS);
            scene.assertYoung(NEAR_NORTH, Blocks.CARROTS);
            scene.assertYoung(NEAR_SOUTH, Blocks.WHEAT);
            scene.assertYoung(NEAR_WEST, Blocks.WHEAT);
            scene.assertDelivered(Items.BEETROOT, 1);
            scene.assertDelivered(Items.WHEAT, 1);
            scene.assertTotal(Items.CARROT, 16 + 2 - 1, 16 + 5 - 1);
            scene.assertTotal(Items.BEETROOT_SEEDS, 16 + 1 - 1, 16 + 4 - 1);
            // Пшеница посажена дважды: на месте собранной и на пустой грядке.
            scene.assertTotal(Items.WHEAT_SEEDS, 16 + 1 - 2, 16 + 4 - 2);
            scene.assertStage("SEARCH");
            helper.succeed();
        });
    }

    @GameTest(structure = ARENA, maxTicks = 360)
    public void harvestCoveringAnOrderIsDeliveredBeforeMoreWork(GameTestHelper helper) {
        var scene = new Scene(helper, new ItemStack(Items.WHEAT_SEEDS, 16), new ItemStack(Items.BEETROOT_SEEDS, 16));
        var wheat = List.of(arenaPos(4, 1, 2), arenaPos(4, 1, 4));
        scene.ripePlot(NEAR_EAST, Blocks.BEETROOTS);
        wheat.forEach(plot -> scene.ripePlot(plot, Blocks.WHEAT));
        var pending = new ArrayList<>(List.of(order("beetroot", "minecraft:beetroot", 1, 300)));
        scene.publish(pending);
        int[] at = new int[2];
        scene.run(300, tick -> {
            scene.replan(pending);
            if (at[0] == 0 && count(scene.chest, Items.BEETROOT) > 0) at[0] = tick;
            if (at[1] == 0 && wheat.stream().anyMatch(plot -> !scene.ripe(plot, Blocks.WHEAT))) at[1] = tick;
            if (tick < 300) return;
            // Срезанная свёкла покрывает заказ: фермер сначала сдаёт её, и план снимает заказ до сбора пшеницы.
            helper.assertTrue(at[0] > 0 && at[1] > at[0], "Beetroot must reach the chest before wheat harvest: beetroot="
                    + at[0] + ", wheat=" + at[1]);
            helper.assertTrue(pending.isEmpty(), "Delivered beetroot must fulfil the order: " + pending);
            scene.assertYoung(NEAR_EAST, Blocks.BEETROOTS);
            for (var plot : wheat) scene.assertYoung(plot, Blocks.WHEAT);
            scene.assertDelivered(Items.BEETROOT, 1);
            scene.assertDelivered(Items.WHEAT, 2);
            scene.assertStage("нет заказов");
            helper.succeed();
        });
    }

    private static ItemStack[] mixedSeeds() {
        return new ItemStack[] {new ItemStack(Items.WHEAT_SEEDS, 16), new ItemStack(Items.CARROT, 16), new ItemStack(Items.BEETROOT_SEEDS, 16)};
    }

    private static WorkOrder order(String id, String item, long count, int priority) {
        return new WorkOrder(id, Profession.FARMER, ItemSpec.parse(item), count, priority, "", "test");
    }

    private static BlockPos arenaPos(int x, int y, int z) {
        // Как в FarmerGameTest: соседние Game Tests находятся за пределами территории поселения.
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
        final ServerSession session;
        final Village village;
        final Villager worker;
        final ChestBlockEntity chest;

        Scene(GameTestHelper helper, ItemStack... inventory) {
            this.helper = helper;
            var level = helper.getLevel();
            // Фермер работает только днём; сценарий короче 400 тиков.
            if (level.getDayTime() % 24000 > 11500 - 400) level.setDayTime(1000);
            for (int x = 0; x < 8; x++) {
                for (int z = 0; z < 8; z++) helper.setBlock(arenaPos(x, 0, z), Blocks.DIRT);
            }
            helper.setBlock(CHEST, Blocks.CHEST);
            chest = (ChestBlockEntity) level.getBlockEntity(helper.absolutePos(CHEST));
            worker = helper.spawn(EntityType.VILLAGER, WORKER);
            CitizenRoles.set(worker, Profession.FARMER);
            // Грядки и сундук в пределах досягаемости: выбор цели делает только контроллер, а не блуждание.
            worker.setNoAi(true);
            for (int slot = 0; slot < inventory.length; slot++) worker.getInventory().setItem(slot, inventory[slot]);
            var defaults = AulConfig.defaults();
            session = new ServerSession(new AulConfig(1, defaults.general(), defaults.villages(),
                    new AulConfig.Citizens(true, 4, 0, 1), defaults.economy(), defaults.construction()));
            var center = helper.absolutePos(WORKER);
            village = new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                    center.getX(), center.getY(), center.getZ()), 9, Set.of(), VillageState.ACTIVE, 0);
            session.villages().register(village);
        }

        void emptyPlot(BlockPos plot) {
            helper.setBlock(plot.below(), Blocks.FARMLAND.defaultBlockState().setValue(FarmBlock.MOISTURE, FarmBlock.MAX_MOISTURE));
            helper.setBlock(plot, Blocks.AIR);
        }

        void ripePlot(BlockPos plot, Block block) {
            emptyPlot(plot);
            var crop = (CropBlock) block;
            helper.setBlock(plot, crop.getStateForAge(crop.getMaxAge()));
        }

        boolean ripe(BlockPos plot, Block block) {
            var state = helper.getBlockState(plot);
            return state.is(block) && ((CropBlock) block).isMaxAge(state);
        }

        void assertYoung(BlockPos plot, Block block) {
            var state = helper.getBlockState(plot);
            helper.assertTrue(state.is(block) && !((CropBlock) block).isMaxAge(state),
                    "Expected young " + block + " at " + plot + ", got " + state + ", stage=" + stage());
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

        int ground(Item item) {
            int count = 0;
            for (var entity : helper.getEntities(EntityType.ITEM)) {
                if (entity.getItem().is(item)) count += entity.getItem().getCount();
            }
            return count;
        }

        void assertCarried(Item item, int expected) {
            int carried = count(worker.getInventory(), item);
            helper.assertTrue(carried == expected, "Expected the farmer to carry " + expected + " " + item + ", got " + carried
                    + ", stage=" + stage());
        }

        /** Весь урожай этого вида в сундуке: ни в инвентаре, ни на земле. */
        void assertDelivered(Item item, int expected) {
            int inChest = count(chest, item), carried = count(worker.getInventory(), item), dropped = ground(item);
            helper.assertTrue(inChest == expected && carried == 0 && dropped == 0, "Expected " + expected + " " + item
                    + " in the chest: chest=" + inChest + ", worker=" + carried + ", ground=" + dropped + ", stage=" + stage());
        }

        /**
         * Сверка: сундук + инвентарь в пределах [min, max], на земле ничего. Созревшая культура даёт 1 пшеницу или свёклу
         * и 1–4 семени, морковь — 2–5 штук (ванильные таблицы добычи 1.21.11).
         */
        void assertTotal(Item item, int min, int max) {
            int total = count(chest, item) + count(worker.getInventory(), item), dropped = ground(item);
            helper.assertTrue(total >= min && total <= max && dropped == 0, item + " out of range [" + min + ", " + max
                    + "]: total=" + total + ", ground=" + dropped);
        }

        String stage() { return session.citizens().jobStage(worker.getUUID()).orElse("none"); }

        void assertStage(String expected) {
            helper.assertTrue(stage().equals(expected), "Expected stage '" + expected + "', got '" + stage() + "'");
        }
    }
}
