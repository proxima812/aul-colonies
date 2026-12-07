package net.aulcolonies;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.aulcolonies.command.AulCommands;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.WarehouseStock;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.warehouse.WarehousePlan;
import net.aulcolonies.worldgen.WarehousePlanner;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Тестовые поселения живут в отдельных сессиях, а не в реестре игрового мода. */
public final class SettlementContainerGameTest {
    private static final String ARENA = "aul_colonies_test:worker_arena";
    private static final Identifier OAK_LOG = Identifier.withDefaultNamespace("oak_log");

    @GameTest(structure = ARENA)
    public void commandsRegisterSingleAndDoubleChestsWithOwnershipProtection(GameTestHelper helper) throws CommandSyntaxException {
        var level = helper.getLevel();
        var server = level.getServer();
        var bootstrap = new ModBootstrap(AulConfig.defaults(), "1.0", "1.21.11", ignored -> new ServerSession(AulConfig.defaults()));
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        AulCommands.register(dispatcher, bootstrap);
        var output = new CapturedOutput();
        var console = server.createCommandSourceStack().withSource(output).withLevel(level);
        var dimension = level.dimension().identifier().toString();
        var home = VillageId.create();
        var other = VillageId.create();
        var single = helper.absolutePos(new BlockPos(12, 1, 8));
        var left = helper.absolutePos(new BlockPos(12, 1, 12));
        var right = helper.absolutePos(new BlockPos(12, 1, 13));
        var outside = helper.absolutePos(new BlockPos(10, 1, 19));
        var loot = helper.absolutePos(new BlockPos(9, 1, 9));
        var stone = helper.absolutePos(new BlockPos(9, 1, 11));
        place(helper, single, ChestType.SINGLE, 5);
        place(helper, left, ChestType.LEFT, 7);
        place(helper, right, ChestType.RIGHT, 11);
        place(helper, outside, ChestType.SINGLE, 13);
        var lootChest = place(helper, loot, ChestType.SINGLE, 0);
        lootChest.setLootTable(BuiltInLootTables.SPAWN_BONUS_CHEST);
        level.setBlock(stone, Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);

        bootstrap.start(server);
        try {
            var session = bootstrap.session(server).orElseThrow();
            session.villages().register(village(home, dimension, helper.absolutePos(new BlockPos(10, 1, 10)), 8));
            // Территории пересекаются: сундуки внутри обеих, владелец определяется только реестром.
            session.villages().register(village(other, dimension, helper.absolutePos(new BlockPos(16, 1, 10)), 8));
            var registry = session.warehouses().containers();

            helper.assertTrue(run(dispatcher, console, output, "add " + home.value() + " " + xyz(single)) == 1
                    && output.last().contains("одиночный") && output.last().contains("зарегистрирован"), "Single chest: " + output.messages);
            helper.assertTrue(run(dispatcher, console, output, "add " + home.value() + " " + xyz(single)) == 1
                    && output.last().contains("уже зарегистрирован") && registry.containers().size() == 1, "Repeat must be a no-op");
            helper.assertTrue(run(dispatcher, console, output, "add " + home.value() + " " + xyz(right)) == 1
                    && output.last().contains("двойной") && registry.forVillage(home.value()).size() == 2,
                    "Double chest must register both halves: " + output.messages);
            helper.assertTrue(registry.at(location(dimension, left)).equals(registry.at(location(dimension, right))),
                    "Both halves belong to one container");
            helper.assertTrue(run(dispatcher, console, output, "add " + other.value() + " " + xyz(left)) == 0
                    && output.last().contains(home.value().toString()), "Other village must not take the double chest: " + output.messages);
            helper.assertTrue(run(dispatcher, console, output, "add " + other.value() + " " + xyz(single)) == 0
                    && registry.forVillage(other.value()).isEmpty(), "Other village must not take the single chest");
            helper.assertTrue(run(dispatcher, console, output, "add " + home.value() + " " + xyz(outside)) == 0
                    && output.last().contains("вне территории"), "Chest outside the territory: " + output.messages);
            helper.assertTrue(run(dispatcher, console, output, "add " + home.value() + " " + xyz(loot)) == 0
                    && output.last().contains("таблицей добычи")
                    && BuiltInLootTables.SPAWN_BONUS_CHEST.equals(lootChest.getLootTable()), "Loot chest must be refused untouched");
            helper.assertTrue(run(dispatcher, console, output, "add " + home.value() + " " + xyz(stone)) == 0
                    && output.last().contains("нет обычного сундука"), "Non-chest block");
            helper.assertTrue(run(dispatcher, console, output, "add " + VillageId.create().value() + " " + xyz(single)) == 0,
                    "Unknown village");

            helper.assertTrue(dispatcher.execute("aul warehouses stock " + home.value(), console.withSource(output.reset())) == 1
                    && output.messages.getFirst().contains("пар доступно=2") && output.messages.contains("minecraft:oak_log = 23"),
                    "Stock must include both registered containers once: " + output.messages);
            helper.assertTrue(dispatcher.execute("aul warehouses stock " + other.value(), console.withSource(output.reset())) == 1
                    && output.messages.getFirst().contains("пар доступно=0") && output.messages.size() == 1,
                    "Other village must see none of them: " + output.messages);
            helper.assertTrue(run(dispatcher, console, output, "list " + home.value()) == 1
                    && output.messages.getFirst().contains(": 2")
                    && output.messages.stream().filter(line -> line.endsWith("AVAILABLE")).count() == 2, "List: " + output.messages);

            var node = dispatcher.getRoot().getChild("aul").getChild("warehouses").getChild("containers");
            helper.assertTrue(!node.canUse(console.withPermission(LevelBasedPermissionSet.MODERATOR))
                    && node.canUse(console.withPermission(LevelBasedPermissionSet.GAMEMASTER)), "Containers require permission level 2");

            helper.assertTrue(run(dispatcher, console, output, "remove " + xyz(left)) == 1
                    && registry.at(location(dimension, right)).isEmpty() && registry.containers().size() == 1,
                    "Removing by one half removes the whole double chest");
            helper.assertTrue(run(dispatcher, console, output, "remove " + xyz(left)) == 0, "Second removal must fail");
            helper.assertTrue(dispatcher.execute("aul warehouses stock " + home.value(), console.withSource(output.reset())) == 1
                    && output.messages.contains("minecraft:oak_log = 5"), "Removed chest leaves the stock: " + output.messages);

            // Сундук внутри стеклянного склада учитывается планом и вручную не регистрируется.
            var inWarehouse = helper.absolutePos(new BlockPos(5, 1, 5));
            place(helper, inWarehouse, ChestType.SINGLE, 1);
            session.warehouses().importPlan(plan(home, dimension, helper.absolutePos(new BlockPos(10, 1, 10)),
                    helper.absolutePos(new BlockPos(4, 0, 4))));
            helper.assertTrue(run(dispatcher, console, output, "add " + home.value() + " " + xyz(inWarehouse)) == 0
                    && output.last().contains("стеклянный склад"), "Generated warehouse chest: " + output.messages);
        } finally {
            bootstrap.stop(server);
        }
        helper.succeed();
    }

    @GameTest(structure = ARENA)
    public void destroyedContainersAreDetachedOrReportedUnavailable(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        var bootstrap = new ModBootstrap(AulConfig.defaults(), "1.0", "1.21.11", ignored -> new ServerSession(AulConfig.defaults()));
        var dimension = level.dimension().identifier().toString();
        var home = VillageId.create();
        var left = helper.absolutePos(new BlockPos(12, 1, 12));
        var right = helper.absolutePos(new BlockPos(12, 1, 13));
        place(helper, left, ChestType.LEFT, 7);
        place(helper, right, ChestType.RIGHT, 11);
        bootstrap.start(server);
        try {
            var session = bootstrap.session(server).orElseThrow();
            var village = village(home, dimension, helper.absolutePos(new BlockPos(10, 1, 10)), 8);
            session.villages().register(village);
            var journal = session.warehouses();
            var registry = journal.containers();
            helper.assertTrue(SettlementContainers.register(level, village, journal, left).outcome() == SettlementContainers.Outcome.ADDED,
                    "Register double chest");

            // Игрок ломает одну половину: остаётся одиночный сундук с её содержимым.
            level.destroyBlock(right, false);
            bootstrap.chestBroken(level, right);
            helper.assertTrue(registry.at(location(dimension, right)).isEmpty()
                    && registry.at(location(dimension, left)).orElseThrow().blocks().size() == 1, "Broken half must be detached");
            var stock = WarehouseStock.read(level, village, journal);
            helper.assertTrue(stock.available() == 1 && stock.items().get(OAK_LOG) == 7L, "Surviving half is a single chest: " + stock);

            // Разрушение без события игрока: запись остаётся, но контейнер недоступен и ничего не учитывает.
            level.setBlock(left, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
            stock = WarehouseStock.read(level, village, journal);
            helper.assertTrue(stock.available() == 0 && stock.unavailable() == 1 && stock.items().isEmpty(), "Missing chest: " + stock);
            helper.assertTrue(SettlementContainers.list(level, village, journal).getFirst().status() == SettlementContainers.Status.UNAVAILABLE,
                    "List must report the missing chest");

            // Пристроенная незарегистрированная половина не открывает доступ к себе через старую запись.
            place(helper, left, ChestType.LEFT, 2);
            place(helper, right, ChestType.RIGHT, 3);
            stock = WarehouseStock.read(level, village, journal);
            helper.assertTrue(stock.available() == 0 && stock.unavailable() == 1, "Attached unregistered half: " + stock);
            var again = SettlementContainers.register(level, village, journal, right);
            helper.assertTrue(again.outcome() == SettlementContainers.Outcome.REPLACED && again.container().orElseThrow().blocks().size() == 2,
                    "Re-registration upgrades to a double chest");
            stock = WarehouseStock.read(level, village, journal);
            helper.assertTrue(stock.available() == 1 && stock.items().get(OAK_LOG) == 5L, "Re-registered double chest: " + stock);

            helper.assertTrue(!SettlementContainers.blockBroken(level, journal, helper.absolutePos(new BlockPos(1, 1, 1))),
                    "Breaking an unregistered block changes nothing");
        } finally {
            bootstrap.stop(server);
        }
        helper.succeed();
    }

    @GameTest(structure = ARENA, maxTicks = 240)
    public void deliveryUsesOwnRegisteredChestOnly(GameTestHelper helper) {
        var scene = scene(helper);
        var own = place(helper, helper.absolutePos(new BlockPos(24, 1, 25)), ChestType.SINGLE, 0);
        var unregistered = place(helper, helper.absolutePos(new BlockPos(23, 1, 23)), ChestType.SINGLE, 0);
        var foreign = place(helper, helper.absolutePos(new BlockPos(25, 1, 23)), ChestType.SINGLE, 0);
        register(helper, scene, scene.home, own.getBlockPos());
        register(helper, scene, scene.foreign, foreign.getBlockPos());
        tick(helper, scene.session, 230);

        helper.succeedWhen(() -> {
            helper.assertTrue(logs(foreign) == 0 && logs(unregistered) == 0, "Only the own registered chest may receive logs");
            helper.assertTrue(logs(own) == 48 && logs(scene.worker.getInventory()) == 0, "Deliver all 48 logs: own=" + logs(own));
            var stock = WarehouseStock.read(helper.getLevel(), scene.home, scene.session.warehouses());
            helper.assertTrue(stock.items().getOrDefault(OAK_LOG, 0L) == 48, "Delivery appears in stock");
        });
    }

    @GameTest(structure = ARENA, maxTicks = 240)
    public void fallbackDeliverySkipsChestRegisteredToAnotherVillage(GameTestHelper helper) {
        var scene = scene(helper);
        var foreign = place(helper, helper.absolutePos(new BlockPos(25, 1, 23)), ChestType.SINGLE, 0);
        var free = place(helper, helper.absolutePos(new BlockPos(24, 1, 25)), ChestType.SINGLE, 0);
        register(helper, scene, scene.foreign, foreign.getBlockPos());
        tick(helper, scene.session, 230);

        helper.succeedWhen(() -> {
            helper.assertTrue(logs(foreign) == 0, "Foreign registered chest received " + logs(foreign) + " logs");
            helper.assertTrue(logs(free) == 48 && logs(scene.worker.getInventory()) == 0, "Fallback chest receives all logs");
        });
    }

    private record Scene(ServerSession session, Village home, Village foreign, net.minecraft.world.entity.npc.villager.Villager worker) {}

    private static Scene scene(GameTestHelper helper) {
        for (int x = 18; x <= 30; x++) {
            for (int z = 18; z <= 28; z++) helper.setBlock(new BlockPos(x, 0, z), Blocks.DIRT);
        }
        var worker = helper.spawn(EntityType.VILLAGER, new BlockPos(24, 1, 23));
        worker.setNoAi(true);
        worker.getInventory().setItem(0, new ItemStack(Items.OAK_LOG, 48));
        var defaults = AulConfig.defaults();
        var session = new ServerSession(new AulConfig(1, defaults.general(), defaults.villages(),
                new AulConfig.Citizens(true, 1, 1, 0), defaults.economy(), defaults.construction()));
        var dimension = helper.getLevel().dimension().identifier().toString();
        var home = village(VillageId.create(), dimension, helper.absolutePos(new BlockPos(22, 1, 23)), 9);
        var foreignCenter = helper.absolutePos(new BlockPos(28, 1, 23));
        var foreign = new Village(VillageId.create(), location(dimension, foreignCenter), 9, Set.of(), VillageState.DORMANT, 0);
        session.villages().register(home);
        session.villages().register(foreign);
        return new Scene(session, home, foreign, worker);
    }

    private static void register(GameTestHelper helper, Scene scene, Village village, BlockPos pos) {
        var result = SettlementContainers.register(helper.getLevel(), village, scene.session.warehouses(), pos);
        helper.assertTrue(result.outcome() == SettlementContainers.Outcome.ADDED, "Registration failed: " + result);
    }

    private static void tick(GameTestHelper helper, ServerSession session, int ticks) {
        var server = helper.getLevel().getServer();
        for (int tick = 1; tick <= ticks; tick++) helper.runAtTickTime(tick, () -> session.citizens().tick(server));
    }

    private static int run(CommandDispatcher<CommandSourceStack> dispatcher, CommandSourceStack console, CapturedOutput output,
                           String arguments) throws CommandSyntaxException {
        return dispatcher.execute("aul warehouses containers " + arguments, console.withSource(output.reset()));
    }

    private static ChestBlockEntity place(GameTestHelper helper, BlockPos pos, ChestType type, int logs) {
        var level = helper.getLevel();
        level.setBlock(pos, Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.EAST)
                .setValue(ChestBlock.TYPE, type), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        var chest = (ChestBlockEntity) level.getBlockEntity(pos);
        if (logs > 0) chest.setItem(0, new ItemStack(Items.OAK_LOG, logs));
        return chest;
    }

    private static Village village(VillageId id, String dimension, BlockPos center, int radius) {
        return new Village(id, new VillageLocation(dimension, center.getX(), center.getY(), center.getZ()), radius, Set.of(), VillageState.ACTIVE, 0);
    }

    private static VillageLocation location(String dimension, BlockPos pos) {
        return new VillageLocation(dimension, pos.getX(), pos.getY(), pos.getZ());
    }

    private static String xyz(BlockPos pos) { return pos.getX() + " " + pos.getY() + " " + pos.getZ(); }

    private static WarehousePlan plan(VillageId owner, String dimension, BlockPos center, BlockPos origin) {
        var structure = "minecraft:village_plains";
        int chunkX = center.getX() >> 4;
        int chunkZ = center.getZ() >> 4;
        var sites = List.of(
                new WarehousePlanner.Site(origin.getX(), origin.getY(), origin.getZ(), 0, 0),
                new WarehousePlanner.Site(origin.getX() + 32, origin.getY(), origin.getZ(), 0, 1),
                new WarehousePlanner.Site(origin.getX() + 64, origin.getY(), origin.getZ(), 0, 2));
        return new WarehousePlan(WarehousePlan.keyId(dimension, structure, chunkX, chunkZ), dimension, structure,
                chunkX, chunkZ, 1, center.getX(), center.getY(), center.getZ(),
                new WarehousePlanner.Result(sites, WarehousePlanner.Reason.READY, Map.of(), 3, 0, 0),
                java.util.Collections.nCopies(3, WarehousePlan.Inspection.UNCHECKED), Optional.of(owner.value()));
    }

    private static int logs(Container container) {
        int count = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (stack.is(Items.OAK_LOG)) count += stack.getCount();
        }
        return count;
    }

    private static final class CapturedOutput implements CommandSource {
        private final List<String> messages = new ArrayList<>();
        CapturedOutput reset() { messages.clear(); return this; }
        String last() { return messages.isEmpty() ? "" : messages.getLast(); }
        @Override public void sendSystemMessage(Component message) { messages.add(message.getString()); }
        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return false; }
    }
}
