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
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Тестовые записи живут в отдельном bootstrap, а не в реестре игрового мода. */
public final class VillageRegistryGameTest {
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
