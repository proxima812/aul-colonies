package net.aulcolonies;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.aulcolonies.command.AulCommands;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModBootstrap;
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
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Тестовые записи живут в отдельном bootstrap, а не в реестре игрового мода. */
public final class VillageRegistryGameTest {
    @GameTest(structure = "aul_colonies_test:worker_arena")
    public void stockCountsBothHalvesOnceAndExcludesAnotherVillage(GameTestHelper helper) throws CommandSyntaxException {
        var level = helper.getLevel();
        var server = level.getServer();
        var bootstrap = new ModBootstrap(AulConfig.defaults(), "1.0", "1.21.11",
                ignored -> new net.aulcolonies.core.ServerSession(AulConfig.defaults()));
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        AulCommands.register(dispatcher, bootstrap);
        var output = new CapturedOutput();
        var console = server.createCommandSourceStack().withSource(output);
        var home = helper.absolutePos(new BlockPos(8, 1, 8));
        var other = helper.absolutePos(new BlockPos(8, 1, 25));
        var first = VillageId.create();
        var second = VillageId.create();
        var dimension = level.dimension().identifier().toString();
        var left = home.offset(1, 1, 1);
        var right = home.offset(1, 1, 2);
        var unloaded = unloadedStockSite(helper, home);
        placeHalf(helper, left, ChestType.LEFT, 19);
        var rightChest = placeHalf(helper, right, ChestType.RIGHT, 29);
        placeHalf(helper, other.offset(1, 1, 1), ChestType.LEFT, 1);
        placeHalf(helper, other.offset(1, 1, 2), ChestType.RIGHT, 2);

        bootstrap.start(server);
        try {
            var session = bootstrap.session(server).orElseThrow();
            session.villages().register(village(first, dimension, home));
            session.villages().register(village(second, dimension, other));
            session.warehouses().importPlan(plan(first, dimension, home, unloaded));
            session.warehouses().importPlan(plan(second, dimension, other, other.offset(32, 0, 0)));
            int loaded = level.getChunkSource().getLoadedChunksCount();
            var command = "aul warehouses stock " + first.value();
            helper.assertTrue(dispatcher.execute(command, console) == 1
                    && output.messages.getFirst().contains("пар доступно=1")
                    && output.messages.getFirst().contains("выгружено=4")
                    && output.messages.contains("minecraft:oak_log = 48"), "Count only the owned pair and both its halves");
            helper.assertTrue(level.getChunkSource().getLoadedChunksCount() == loaded, "Stock must not load chunks");

            output.messages.clear();
            rightChest.setItem(0, new ItemStack(Items.OAK_LOG, 17));
            helper.assertTrue(dispatcher.execute(command, console) == 1 && output.messages.contains("minecraft:oak_log = 36"),
                    "Next read must reflect an external inventory change");
            output.messages.clear();
            level.setBlock(right.above(), Blocks.STONE.defaultBlockState(), Block.UPDATE_CLIENTS);
            helper.assertTrue(dispatcher.execute(command, console) == 1 && output.messages.getFirst().contains("пар доступно=0")
                    && output.messages.size() == 1 && rightChest.getItem(0).getCount() == 17,
                    "Obstruction hides the whole pair without moving items");
            level.setBlock(right.above(), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            rightChest.setLootTable(BuiltInLootTables.SPAWN_BONUS_CHEST);
            output.messages.clear();
            helper.assertTrue(dispatcher.execute(command, console) == 1 && output.messages.getFirst().contains("пар доступно=0")
                    && output.messages.size() == 1 && BuiltInLootTables.SPAWN_BONUS_CHEST.equals(rightChest.getLootTable()),
                    "An unopened loot table must not be triggered by reading stock");
            helper.assertTrue(dispatcher.execute(command + " 2147483647", console) == 0, "Invalid page must fail safely");
            helper.assertTrue(!dispatcher.getRoot().getChild("aul").getChild("warehouses")
                    .canUse(console.withPermission(PermissionSet.NO_PERMISSIONS)), "Stock must inherit warehouse command permissions");
        } finally {
            bootstrap.stop(server);
        }
        helper.succeed();
    }

    private static ChestBlockEntity placeHalf(GameTestHelper helper, BlockPos pos, ChestType type, int logs) {
        var level = helper.getLevel();
        level.setBlock(pos, Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.EAST)
                .setValue(ChestBlock.TYPE, type), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        var chest = (ChestBlockEntity) level.getBlockEntity(pos);
        chest.setItem(0, new ItemStack(Items.OAK_LOG, logs));
        return chest;
    }

    private static Village village(VillageId id, String dimension, BlockPos center) {
        return new Village(id, new VillageLocation(dimension, center.getX(), center.getY(), center.getZ()),
                16, Set.of(), VillageState.ACTIVE, 0);
    }

    private static BlockPos unloadedStockSite(GameTestHelper helper, BlockPos origin) {
        int chunkX = origin.getX() >> 4;
        int chunkZ = origin.getZ() >> 4;
        for (int offsetX : new int[]{-8, 8}) for (int offsetZ : new int[]{-8, 8}) {
            int x = chunkX + offsetX;
            int z = chunkZ + offsetZ;
            if (helper.getLevel().getChunkSource().getChunkNow(x, z) == null) {
                return new BlockPos(x * 16 + 4, origin.getY(), z * 16 + 4);
            }
        }
        throw new AssertionError("Expected an unloaded corner for stock coverage");
    }

    private static WarehousePlan plan(VillageId owner, String dimension, BlockPos origin, BlockPos third) {
        var structure = "minecraft:village_plains";
        int chunkX = origin.getX() >> 4;
        int chunkZ = origin.getZ() >> 4;
        var sites = List.of(
                new WarehousePlanner.Site(origin.getX(), origin.getY(), origin.getZ(), 0, 0),
                new WarehousePlanner.Site(origin.getX() + 16, origin.getY(), origin.getZ(), 0, 1),
                new WarehousePlanner.Site(third.getX(), third.getY(), third.getZ(), 0, 2));
        return new WarehousePlan(WarehousePlan.keyId(dimension, structure, chunkX, chunkZ), dimension, structure,
                chunkX, chunkZ, 1, origin.getX(), origin.getY(), origin.getZ(),
                new WarehousePlanner.Result(sites, WarehousePlanner.Reason.READY, Map.of(), 3, 0, 0),
                List.of(WarehousePlan.Inspection.VERIFIED, WarehousePlan.Inspection.UNCHECKED, WarehousePlan.Inspection.UNCHECKED),
                Optional.of(owner.value()));
    }

    @GameTest
    public void paginatedRegistryAndSpatialQuery(GameTestHelper helper) throws CommandSyntaxException {
        var server = helper.getLevel().getServer();
        var initialRealRegistry = AulColoniesMod.bootstrap().session(server).orElseThrow().villages().villages();
        var bootstrap = new ModBootstrap(AulConfig.defaults(), "1.0", "1.21.11",
                ignored -> new net.aulcolonies.core.ServerSession(AulConfig.defaults()));
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        AulCommands.register(dispatcher, bootstrap);
        var output = new CapturedOutput();
        var console = server.createCommandSourceStack().withSource(output).withPosition(new Vec3(0, 64, 0));
        helper.assertTrue(dispatcher.execute("aul villages", console) == 0, "Missing session must fail safely");
        helper.assertTrue(dispatcher.execute("aul warehouses", console) == 0, "Warehouse command without session must fail safely");
        bootstrap.start(server);
        try {
            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul villages", console) == 1, "Empty registry must succeed");
            helper.assertTrue(output.messages.size() == 1 && output.messages.getFirst().contains("поселений: 0"),
                    "Empty registry must report its actual size");
            var manager = bootstrap.session(server).orElseThrow().villages();
            var journal = bootstrap.session(server).orElseThrow().warehouses();
            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul warehouses", console) == 1 && output.messages.getFirst().contains("планов складов: 0"), "Empty warehouse journal must report zero");
            for (int i = 10; i >= 0; i--) {
                int chunkX = i * 32;
                journal.importPlan(new net.aulcolonies.warehouse.WarehousePlan(
                        net.aulcolonies.warehouse.WarehousePlan.keyId("minecraft:overworld", "minecraft:village_plains", chunkX, 0),
                        "minecraft:overworld", "minecraft:village_plains", chunkX, 0, 1, chunkX * 16, 64, 0,
                        new net.aulcolonies.worldgen.WarehousePlanner.Result(List.of(), net.aulcolonies.worldgen.WarehousePlanner.Reason.NO_SPACE, java.util.Map.of(), 0, 0, 0),
                        List.of(), java.util.Optional.empty()));
            }
            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul warehouses", console) == 1 && output.messages.size() == 11 && output.messages.getFirst().contains("1/2"), "Warehouse page one must contain ten entries");
            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul warehouses 2", console) == 1 && output.messages.size() == 2, "Warehouse page two must contain one entry");
            helper.assertTrue(dispatcher.execute("aul warehouses 2147483647", console) == 0, "Warehouse huge page must fail before offset overflow");
            for (int i = 10; i >= 0; i--) {
                manager.register(new Village(new VillageId(new UUID(0, i + 1)),
                        new VillageLocation("minecraft:overworld", i * 100, 64, 0),
                        16, Set.of(), VillageState.ACTIVE, 0));
            }
            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul villages", console) == 1, "First page must succeed");
            helper.assertTrue(output.messages.size() == 11 && output.messages.getFirst().contains("1/2"),
                    "First page must contain a header and at most ten villages");
            helper.assertTrue(output.messages.get(1).startsWith(new UUID(0, 1).toString()),
                    "Output must be ordered independently of insertion");
            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul villages 2", console) == 1, "Last page must succeed");
            helper.assertTrue(output.messages.size() == 2 && output.messages.get(1).contains("1000 64 0"),
                    "Last page must contain remaining village once");
            helper.assertTrue(dispatcher.execute("aul villages 2147483647", console) == 0,
                    "Huge page must be rejected before offset arithmetic");
            output.messages.clear();
            helper.assertTrue(dispatcher.execute("aul villages here", console) == 1, "Spatial query must succeed");
            helper.assertTrue(output.messages.size() == 1 && output.messages.getFirst().startsWith(new UUID(0, 1).toString()),
                    "Spatial query must return containing village");
            output.messages.clear();
            dispatcher.execute("aul villages here", console.withPosition(new Vec3(50, 64, 50)));
            helper.assertTrue(output.messages.getFirst().contains("нет зарегистрированного поселения"),
                    "Query outside every territory must not invent a village");
            var unprivileged = console.withPermission(PermissionSet.NO_PERMISSIONS);
            boolean denied = false;
            try {
                dispatcher.execute("aul villages 2", unprivileged);
            } catch (CommandSyntaxException expected) {
                denied = true;
            }
            helper.assertTrue(denied, "Page arguments must not bypass permission checks");
            denied = false;
            try { dispatcher.execute("aul warehouses detail bad-id", unprivileged); }
            catch (CommandSyntaxException expected) { denied = true; }
            helper.assertTrue(denied, "Warehouse detail must not bypass permission checks");
            helper.assertTrue(AulColoniesMod.bootstrap().session(server).orElseThrow().villages().villages().equals(initialRealRegistry),
                    "Fixtures must not pollute the real mod session");
        } finally {
            bootstrap.stop(server);
        }
        var protectedBootstrap = new ModBootstrap(AulConfig.defaults(), "1.0", "1.21.11", ignored ->
                new net.aulcolonies.core.ServerSession(AulConfig.defaults(),
                        new net.aulcolonies.village.VillageManager(() -> {}, false), false, "test corruption"));
        var protectedCommands = new CommandDispatcher<CommandSourceStack>();
        AulCommands.register(protectedCommands, protectedBootstrap);
        protectedBootstrap.start(server);
        try {
            output.messages.clear();
            helper.assertTrue(protectedCommands.execute("aul status", console) == 1, "Protected status must remain available");
            helper.assertTrue(output.messages.getFirst().contains("недоступно"), "Protected state must not be reported as an empty world");
            helper.assertTrue(protectedCommands.execute("aul villages", console) == 0, "Protected registry must not list false empty results");
            helper.assertTrue(protectedCommands.execute("aul villages here", console) == 0, "Protected spatial query must fail diagnostically");
            helper.assertTrue(protectedCommands.execute("aul warehouses", console) == 0, "Protected warehouse journal must not report false empty results");
        } finally {
            protectedBootstrap.stop(server);
        }
        helper.succeed();
    }

    private static final class CapturedOutput implements CommandSource {
        private final List<String> messages = new ArrayList<>();
        @Override public void sendSystemMessage(Component message) { messages.add(message.getString()); }
        @Override public boolean acceptsSuccess() { return true; }
        @Override public boolean acceptsFailure() { return true; }
        @Override public boolean shouldInformAdmins() { return false; }
    }
}
