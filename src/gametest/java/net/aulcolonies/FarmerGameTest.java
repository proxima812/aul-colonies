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
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityProcessor;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.FarmBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.TagValueOutput;

import java.util.ArrayList;
import java.util.LinkedHashSet;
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

    /** Выгрузка посреди сбора и посреди доставки: задача начинается заново, урожай не теряется и не удваивается. */
    @GameTest(structure = ARENA, maxTicks = 400)
    public void resumesAfterUnloadDuringHarvestAndDelivery(GameTestHelper helper) {
        var chest = prepareGroundAndChest(helper);
        var crops = List.of(arenaPos(3, 1, 2), arenaPos(3, 1, 3), arenaPos(3, 1, 4));
        crops.forEach(crop -> matureWheat(helper, crop));
        var spawned = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        spawned.setNoAi(true);
        spawned.getInventory().setItem(0, new ItemStack(Items.WHEAT_SEEDS, 4));
        var resident = new Resident(spawned);
        var session = session(helper, 0, 1);
        var pending = unloadDuring(helper, session, resident, 390, 1, "WORK", "WALK_TO_CHEST");

        helper.succeedWhen(() -> {
            helper.assertTrue(pending.isEmpty() && crops.stream().allMatch(crop -> replanted(helper, crop)),
                    "Expected all crops replanted and unloads in every stage, missing " + pending + ", trace " + resident.trace);
            assertSingleResident(helper, resident);
            for (var crop : crops) assertReplanted(helper, crop);
            assertWheatDelivered(helper, chest, resident.entity, 3);
            assertSeedsAccounted(helper, chest, resident.entity, 4, crops.size(), crops.size());
        });
    }

    /** Выгрузка на ходу к сундуку и к грядке у жителя с ванильной навигацией. */
    @GameTest(structure = ARENA, maxTicks = 900)
    public void resumesAfterUnloadWhileWalking(GameTestHelper helper) {
        var chest = prepareGroundAndChest(helper);
        // Выгрузка на первом тике этапа: ванильный ИИ может сам подвести жителя к грядке, и переход длится один тик.
        // Стены на блок выше обычных: с сундука у стены житель не должен выбраться из загона.
        for (int x = 0; x <= 8; x++) {
            wall(helper, x, 0);
            wall(helper, x, 7);
            helper.setBlock(arenaPos(x, 3, 0), Blocks.STONE);
            helper.setBlock(arenaPos(x, 3, 7), Blocks.STONE);
        }
        for (int z = 1; z < 7; z++) {
            wall(helper, 0, z);
            wall(helper, 8, z);
            helper.setBlock(arenaPos(0, 3, z), Blocks.STONE);
            helper.setBlock(arenaPos(8, 3, z), Blocks.STONE);
        }
        var crops = List.of(arenaPos(6, 1, 2), arenaPos(7, 1, 2));
        crops.forEach(crop -> matureWheat(helper, crop));
        var spawned = helper.spawn(EntityType.VILLAGER, arenaPos(6, 1, 5));
        spawned.getInventory().setItem(0, new ItemStack(Items.WHEAT, 40));
        spawned.getInventory().setItem(1, new ItemStack(Items.WHEAT_SEEDS, 4));
        var resident = new Resident(spawned);
        var session = session(helper, 0, 1);
        var pending = unloadDuring(helper, session, resident, 890, 1, "WALK_TO_CHEST", "WALK_TO_FIELD");

        helper.succeedWhen(() -> {
            helper.assertTrue(pending.isEmpty() && crops.stream().allMatch(crop -> replanted(helper, crop)),
                    "Expected all crops replanted and unloads in every stage, missing " + pending + ", trace " + resident.trace);
            assertSingleResident(helper, resident);
            for (var crop : crops) assertReplanted(helper, crop);
            assertWheatDelivered(helper, chest, resident.entity, 42);
            assertSeedsAccounted(helper, chest, resident.entity, 4, crops.size(), crops.size());
        });
    }

    /** Склад заполнен: остаток урожая ждёт в инвентаре без повторных походов, после освобождения места уходит целиком. */
    @GameTest(structure = ARENA, maxTicks = 500)
    public void keepsHarvestWhileStorageIsFullAndDeliversOnceSpaceOpens(GameTestHelper helper) {
        var chest = prepareGroundAndChest(helper);
        chest.setItem(0, new ItemStack(Items.WHEAT, 60));
        for (int slot = 1; slot < chest.getContainerSize(); slot++) chest.setItem(slot, new ItemStack(Items.DIRT, 64));
        var crop = arenaPos(3, 1, 3);
        matureWheat(helper, crop);
        var worker = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        worker.setNoAi(true);
        worker.getInventory().setItem(0, new ItemStack(Items.WHEAT, 40));
        worker.getInventory().setItem(1, new ItemStack(Items.WHEAT_SEEDS, 4));
        var session = session(helper, 0, 1);
        var trips = countStageEntries(helper, session, worker, 490, "WALK_TO_CHEST", 250);

        helper.runAtTickTime(250, () -> {
            helper.assertTrue(trips[0] == 1, "Expected one partial delivery while storage is full, got " + trips[0]);
            helper.assertTrue(chest.getItem(0).is(Items.WHEAT) && chest.getItem(0).getCount() == 64,
                    "Partial delivery must fill the wheat stack: " + chest.getItem(0));
            assertReplanted(helper, crop);
            helper.assertTrue(count(worker.getInventory(), Items.WHEAT) == 37 && ground(helper, Items.WHEAT) == 0,
                    "Undelivered wheat must stay in the inventory: worker=" + count(worker.getInventory(), Items.WHEAT)
                            + ", ground=" + ground(helper, Items.WHEAT));
            chest.setItem(1, ItemStack.EMPTY);
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(trips[1] == 1, "Expected one delivery after space opens, got " + trips[1]);
            assertWheatDelivered(helper, chest, worker, 101);
            assertSeedsAccounted(helper, chest, worker, 4, 1, 1);
            for (int slot = 2; slot < chest.getContainerSize(); slot++) {
                var stack = chest.getItem(slot);
                helper.assertTrue(stack.is(Items.DIRT) && stack.getCount() == 64, "Untouched dirt stacks must stay full");
            }
        });
    }

    /** Инвентарь занят тем, что не сдаётся на склад: культура не срезается, урожай не падает на землю. */
    @GameTest(structure = ARENA, maxTicks = 500)
    public void leavesCropStandingWhileInventoryHasNoRoom(GameTestHelper helper) {
        var chest = prepareGroundAndChest(helper);
        var crop = arenaPos(3, 1, 3);
        matureWheat(helper, crop);
        var worker = helper.spawn(EntityType.VILLAGER, arenaPos(2, 1, 3));
        worker.setNoAi(true);
        var inventory = worker.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize() - 1; slot++) inventory.setItem(slot, new ItemStack(Items.BREAD, 64));
        inventory.setItem(inventory.getContainerSize() - 1, new ItemStack(Items.WHEAT_SEEDS, 16));
        var session = session(helper, 0, 1);
        var attempts = countStageEntries(helper, session, worker, 490, "WORK", 200);

        helper.runAtTickTime(200, () -> {
            var state = helper.getBlockState(crop);
            helper.assertTrue(state.is(Blocks.WHEAT) && ((CropBlock) Blocks.WHEAT).isMaxAge(state),
                    "Mature crop must stay while the drops do not fit");
            helper.assertTrue(helper.getEntities(EntityType.ITEM).isEmpty(), "No harvest may be dropped on the ground");
            helper.assertTrue(count(inventory, Items.BREAD) == 64 * 7 && count(inventory, Items.WHEAT_SEEDS) == 16,
                    "Inventory must stay unchanged");
            helper.assertTrue(attempts[0] <= 2, "Farmer must not retry the same crop every tick, attempts=" + attempts[0]);
            helper.assertTrue(chest.isEmpty(), "Nothing to deliver while the inventory holds no surplus");
            inventory.setItem(0, ItemStack.EMPTY);
        });
        helper.succeedWhen(() -> {
            assertReplanted(helper, crop);
            assertWheatDelivered(helper, chest, worker, 1);
            helper.assertTrue(count(inventory, Items.WHEAT_SEEDS) == 16, "Farmer keeps 16 seeds");
            assertSeedsAccounted(helper, chest, worker, 16, 1, 1);
        });
    }

    /** Житель, выгружаемый как при выгрузке чанка: NBT, удаление сущности, затем новая сущность с тем же UUID. */
    private static final class Resident {
        Villager entity;
        CompoundTag saved;
        /** Переходы этапов работы и выгрузки для сообщения об ошибке. */
        final List<String> trace = new ArrayList<>();

        Resident(Villager entity) { this.entity = entity; }

        void unload(GameTestHelper helper) {
            var output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, helper.getLevel().registryAccess());
            helper.assertTrue(entity.save(output), "Villager must be saved before unloading");
            saved = output.buildResult();
            for (var passenger : List.copyOf(entity.getPassengers())) passenger.remove(Entity.RemovalReason.UNLOADED_TO_CHUNK);
            entity.remove(Entity.RemovalReason.UNLOADED_TO_CHUNK);
        }

        void load(GameTestHelper helper) {
            var loaded = EntityType.loadEntityRecursive(saved, helper.getLevel(), EntitySpawnReason.LOAD, EntityProcessor.NOP);
            helper.assertTrue(loaded instanceof Villager && helper.getLevel().tryAddFreshEntityWithPassengers(loaded),
                    "Villager must load back with the same UUID");
            entity = (Villager) loaded;
            saved = null;
        }
    }

    /**
     * Тикает контроллер и выгружает жителя, когда его работа {@code dwell} тиков подряд находится в одном из ещё не
     * проверенных этапов. Порядок этапов не задан: житель с ИИ до назначения роли может сам подойти к сундуку.
     * Житель возвращается через 5 тиков, за которые контроллер успевает забыть его работу. Возвращает непроверенные этапы.
     */
    private static Set<String> unloadDuring(GameTestHelper helper, ServerSession session, Resident resident, int ticks,
                                            int dwell, String... stages) {
        var server = helper.getLevel().getServer();
        var pending = new LinkedHashSet<>(List.of(stages));
        int[] state = {-1, 0};
        String[] last = {""};
        for (int tick = 1; tick <= ticks; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> {
                if (resident.saved != null && now >= state[0]) {
                    resident.load(helper);
                    resident.trace.add(now + ":LOAD");
                }
                session.citizens().tick(server);
                if (resident.saved != null) return;
                var stage = session.citizens().jobStage(resident.entity.getUUID()).orElse("");
                if (!stage.equals(last[0])) {
                    resident.trace.add(now + ":" + stage + "@" + helper.relativePos(resident.entity.blockPosition()).toShortString()
                            + "/wheat=" + count(resident.entity.getInventory(), Items.WHEAT));
                    state[1] = 0;
                }
                last[0] = stage;
                if (!pending.contains(stage) || ++state[1] < dwell) return;
                pending.remove(stage);
                state[1] = 0;
                resident.unload(helper);
                resident.trace.add(now + ":UNLOAD");
                last[0] = "";
                state[0] = now + 5;
            });
        }
        return pending;
    }

    /** Сколько раз работа входила в этап: [0] — до тика {@code split} включительно, [1] — после. */
    private static int[] countStageEntries(GameTestHelper helper, ServerSession session, Villager worker, int ticks,
                                           String stage, int split) {
        var server = helper.getLevel().getServer();
        int[] entries = new int[2];
        String[] last = {""};
        for (int tick = 1; tick <= ticks; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> {
                session.citizens().tick(server);
                var current = session.citizens().jobStage(worker.getUUID()).orElse("");
                if (current.equals(stage) && !last[0].equals(stage)) entries[now <= split ? 0 : 1]++;
                last[0] = current;
            });
        }
        return entries;
    }

    private static void assertSingleResident(GameTestHelper helper, Resident resident) {
        var villagers = helper.getEntities(EntityType.VILLAGER);
        helper.assertTrue(villagers.size() == 1 && villagers.getFirst() == resident.entity,
                "Expected exactly one reloaded villager, got " + villagers);
        long displays = helper.getEntities(EntityType.TEXT_DISPLAY).stream()
                .filter(display -> display.getTags().contains(CitizenRoles.DISPLAY_MARKER)).count();
        helper.assertTrue(displays == 1 && resident.entity.getPassengers().size() == 1,
                "Expected one profession display, got " + displays);
        helper.assertTrue(CitizenRoles.get(resident.entity).orElse(null) == Profession.FARMER, "Farmer role must survive reload");
    }

    private static boolean replanted(GameTestHelper helper, BlockPos crop) {
        var state = helper.getBlockState(crop);
        return state.is(Blocks.WHEAT) && !((CropBlock) Blocks.WHEAT).isMaxAge(state);
    }

    private static void assertReplanted(GameTestHelper helper, BlockPos crop) {
        helper.assertTrue(replanted(helper, crop), "Crop at " + crop + " must be harvested and replanted, got " + helper.getBlockState(crop));
    }

    /** Вся пшеница в сундуке: ни в инвентаре, ни на земле, ни сверх ожидаемого. */
    private static void assertWheatDelivered(GameTestHelper helper, Container chest, Villager worker, int expected) {
        int inChest = count(chest, Items.WHEAT), carried = count(worker.getInventory(), Items.WHEAT), dropped = ground(helper, Items.WHEAT);
        helper.assertTrue(inChest == expected && carried == 0 && dropped == 0,
                "Expected " + expected + " wheat in the chest: chest=" + inChest + ", worker=" + carried + ", ground=" + dropped);
    }

    /** Каждая созревшая пшеница даёт от 1 до 4 семян, каждая посадка расходует одно. */
    private static void assertSeedsAccounted(GameTestHelper helper, Container chest, Villager worker, int initial, int harvested,
                                             int planted) {
        int dropped = ground(helper, Items.WHEAT_SEEDS);
        int total = count(chest, Items.WHEAT_SEEDS) + count(worker.getInventory(), Items.WHEAT_SEEDS) + dropped;
        int min = initial + harvested - planted, max = initial + 4 * harvested - planted;
        helper.assertTrue(total >= min && total <= max && dropped == 0,
                "Seeds out of range [" + min + ", " + max + "]: total=" + total + ", ground=" + dropped);
    }

    private static int ground(GameTestHelper helper, Item item) {
        int count = 0;
        for (var entity : helper.getEntities(EntityType.ITEM)) {
            if (entity.getItem().is(item)) count += entity.getItem().getCount();
        }
        return count;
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
