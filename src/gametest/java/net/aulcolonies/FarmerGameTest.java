package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.FarmBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.List;
import java.util.Set;

public final class FarmerGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";

    @GameTest(structure = ARENA, maxTicks = 600)
    public void harvestsReplantsAndDeliversWithoutPlayer(GameTestHelper helper) {
        var chest = prepareGroundAndChest(helper);
        for (int x = 0; x <= 8; x++) {
            wall(helper, x, 0);
            wall(helper, x, 7);
        }
        for (int z = 1; z < 7; z++) {
            wall(helper, 0, z);
            wall(helper, 8, z);
        }
        var crops = List.of(arenaPos(4, 1, 3), arenaPos(5, 1, 3), arenaPos(6, 1, 3));
        crops.forEach(crop -> matureWheat(helper, crop));
        var empty = arenaPos(5, 1, 5);
        farmland(helper, empty);
        var worker = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 5));
        worker.getInventory().setItem(0, new ItemStack(Items.WHEAT_SEEDS, 4));
        var session = session(helper, 0, 1);
        tickCitizens(helper, session, 590);

        helper.succeedWhen(() -> {
            helper.assertTrue(CitizenRoles.get(worker).orElse(null) == Profession.FARMER, "Expected automatic farmer role");
            long displays = worker.getPassengers().stream().filter(Display.TextDisplay.class::isInstance)
                    .filter(display -> display.getTags().contains(CitizenRoles.DISPLAY_MARKER)).count();
            helper.assertTrue(displays == 1, "Expected one profession display, got " + displays);
            helper.assertTrue(count(chest, Items.WHEAT) == 3 && count(worker.getInventory(), Items.WHEAT) == 0,
                    "Expected exactly three delivered wheat: chest=" + count(chest, Items.WHEAT)
                            + ", worker=" + count(worker.getInventory(), Items.WHEAT) + ", position=" + worker.blockPosition());
            helper.assertTrue(count(chest, Items.WHEAT_SEEDS) == 0, "Seeds below the keep limit stay with the farmer");
            for (var crop : crops) helper.assertTrue(helper.getBlockState(crop).is(Blocks.WHEAT), "Harvested plot must be replanted");
            helper.assertTrue(helper.getBlockState(empty).is(Blocks.WHEAT), "Empty farmland must be sown from inventory");
        });
    }

    @GameTest(structure = ARENA, maxTicks = 220)
    public void leavesFarmlandEmptyWithoutSeeds(GameTestHelper helper) {
        var chest = prepareGroundAndChest(helper);
        var empty = arenaPos(3, 1, 3);
        farmland(helper, empty);
        var worker = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        worker.setNoAi(true);
        worker.getInventory().setItem(0, new ItemStack(Items.WHEAT, 2));
        var session = session(helper, 0, 1);
        tickCitizens(helper, session, 210);

        helper.succeedWhen(() -> {
            helper.assertTrue(helper.getBlockState(empty).isAir(), "No crop may appear without a seed");
            helper.assertTrue(count(chest, Items.WHEAT) == 2 && count(worker.getInventory(), Items.WHEAT) == 0,
                    "Existing harvest must still be delivered");
        });
    }

    @GameTest(structure = ARENA, maxTicks = 450)
    public void respectsMobGriefingAndResumes(GameTestHelper helper) {
        var chest = prepareGroundAndChest(helper);
        var crop = arenaPos(3, 1, 3);
        matureWheat(helper, crop);
        var worker = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        worker.setNoAi(true);
        worker.getInventory().setItem(0, new ItemStack(Items.WHEAT_SEEDS));
        var session = session(helper, 0, 1);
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
            var state = helper.getBlockState(crop);
            helper.assertTrue(state.is(Blocks.WHEAT) && ((CropBlock) Blocks.WHEAT).isMaxAge(state),
                    "mob_griefing=false must leave the mature crop untouched");
        });
        for (int tick = 201; tick <= 440; tick++) {
            helper.runAtTickTime(tick, () -> session.citizens().tick(server));
        }
        helper.succeedWhen(() -> {
            var state = helper.getBlockState(crop);
            helper.assertTrue(state.is(Blocks.WHEAT) && !((CropBlock) Blocks.WHEAT).isMaxAge(state),
                    "Crop must be harvested and replanted after mob_griefing=true");
            helper.assertTrue(count(chest, Items.WHEAT) == 1 && count(worker.getInventory(), Items.WHEAT) == 0,
                    "Exactly one wheat must be delivered");
        });
    }

    @GameTest(structure = ARENA, maxTicks = 100)
    public void vanillaFarmerIsPreferredForFarmerRole(GameTestHelper helper) {
        prepareGroundAndChest(helper);
        var other = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 2));
        var farmer = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 4));
        other.setNoAi(true);
        farmer.setNoAi(true);
        farmer.setVillagerData(farmer.getVillagerData().withProfession(helper.getLevel().registryAccess(), VillagerProfession.FARMER));
        farmer.setVillagerXp(1);
        var session = session(helper, 1, 1);
        tickCitizens(helper, session, 60);

        helper.runAtTickTime(60, () -> {
            helper.assertTrue(CitizenRoles.get(farmer).orElse(null) == Profession.FARMER,
                    "Vanilla farmer must take the farmer quota, got " + CitizenRoles.get(farmer));
            helper.assertTrue(CitizenRoles.get(other).orElse(null) == Profession.LUMBERJACK,
                    "The other villager must take the lumberjack quota, got " + CitizenRoles.get(other));
            helper.assertTrue(session.citizens().workers() == 2, "Both roles must register a worker");
            helper.succeed();
        });
    }

    private static void wall(GameTestHelper helper, int x, int z) {
        for (int y = 0; y <= 2; y++) helper.setBlock(arenaPos(x, y, z), Blocks.STONE);
    }

    private static void farmland(GameTestHelper helper, BlockPos crop) {
        helper.setBlock(crop.below(), Blocks.FARMLAND.defaultBlockState().setValue(FarmBlock.MOISTURE, FarmBlock.MAX_MOISTURE));
        helper.setBlock(crop, Blocks.AIR);
    }

    private static void matureWheat(GameTestHelper helper, BlockPos crop) {
        farmland(helper, crop);
        helper.setBlock(crop, ((CropBlock) Blocks.WHEAT).getStateForAge(CropBlock.MAX_AGE));
    }

    private static ChestBlockEntity prepareGroundAndChest(GameTestHelper helper) {
        for (int x = 0; x < 8; x++) {
            for (int z = 0; z < 8; z++) helper.setBlock(arenaPos(x, 0, z), Blocks.DIRT);
        }
        var chest = arenaPos(1, 1, 3);
        helper.setBlock(chest, Blocks.CHEST);
        return (ChestBlockEntity) helper.getLevel().getBlockEntity(helper.absolutePos(chest));
    }

    private static ServerSession session(GameTestHelper helper, int lumberjacks, int farmers) {
        var defaults = AulConfig.defaults();
        var session = new ServerSession(new AulConfig(1, defaults.general(), defaults.villages(),
                new AulConfig.Citizens(true, 4, lumberjacks, farmers), defaults.economy(), defaults.construction()));
        var level = helper.getLevel();
        var center = helper.absolutePos(arenaPos(2, 1, 3));
        session.villages().register(new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                center.getX(), center.getY(), center.getZ()), 9, Set.of(), VillageState.ACTIVE, 0));
        return session;
    }

    private static BlockPos arenaPos(int x, int y, int z) {
        return new BlockPos(20 + x, y, 20 + z);
    }

    private static void tickCitizens(GameTestHelper helper, ServerSession session, int ticks) {
        var level = helper.getLevel();
        for (int tick = 1; tick <= ticks; tick++) {
            helper.runAtTickTime(tick, () -> session.citizens().tick(level.getServer()));
        }
    }

    private static int count(Container container, Item item) {
        int count = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (stack.is(item)) count += stack.getCount();
        }
        return count;
    }
}
