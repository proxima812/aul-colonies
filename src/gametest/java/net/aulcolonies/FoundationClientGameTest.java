package net.aulcolonies;

import net.aulcolonies.core.ServerSession;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.permissions.PermissionSet;

import java.util.Set;
import java.util.UUID;

/** Изолированные миры Fabric: команды игрока, освобождение и независимость сессий. */
@SuppressWarnings("UnstableApiUsage")
public final class FoundationClientGameTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        MinecraftServer firstServer;
        ServerSession firstSession;
        TestWorldSave firstSave;
        var fixtureId = new VillageId(UUID.randomUUID());
        try (var first = context.worldBuilder().create()) {
            firstServer = first.getServer().computeOnServer(server -> server);
            firstSession = verifyWorld(first);
            firstSave = first.getWorldSave();
            first.getServer().runOnServer(server -> {
                firstSession.villages().register(new Village(fixtureId,
                        new VillageLocation("minecraft:overworld", 0, 64, 0), 16, Set.of(), VillageState.ACTIVE, 0));
                require(firstSession.villages().villages().size() == 1, "Test fixture must be registered");
            });
            first.getClientWorld().waitForChunksRender();
            context.takeScreenshot("foundation-first-world");
        }
        verifyReleased(context, firstServer);
        MinecraftServer secondServer;
        try (var second = context.worldBuilder().create()) {
            secondServer = second.getServer().computeOnServer(server -> server);
            require(verifyWorld(second) != firstSession, "Second world must have a new session");
            second.getClientWorld().waitForChunksRender();
            context.takeScreenshot("foundation-second-world");
        }
        verifyReleased(context, secondServer);
        MinecraftServer reopenedServer;
        try (var reopened = firstSave.open()) {
            reopenedServer = reopened.getServer().computeOnServer(server -> server);
            require(verifyWorld(reopened, 1) != firstSession, "Reopening must create a new session");
            reopened.getServer().runOnServer(server -> require(AulColoniesMod.bootstrap().session(server)
                    .orElseThrow().villages().find(fixtureId).isPresent(), "Saved village UUID must survive reopening"));
            reopened.getClientWorld().waitForChunksRender();
            context.takeScreenshot("foundation-reopened-world");
        }
        verifyReleased(context, reopenedServer);
    }

    private static ServerSession verifyWorld(TestSingleplayerContext world) {
        return verifyWorld(world, 0);
    }

    private static ServerSession verifyWorld(TestSingleplayerContext world, int expectedVillages) {
        try {
            return world.getServer().computeOnServer(server -> {
                var session = AulColoniesMod.bootstrap().session(server).orElseThrow();
                require(session.persistenceAvailable(), "Persistence must be available");
                require(session.villages().villages().size() == expectedVillages, "World must load only its own saved villages");
                var players = server.getPlayerList().getPlayers();
                require(players.size() == 1, "A real singleplayer player must be connected");
                var player = players.getFirst().createCommandSourceStack();
                var dispatcher = server.getCommands().getDispatcher();
                require(dispatcher.execute("aul help", player) == 1, "Player help must succeed");
                require(dispatcher.execute("aul version", player) == 1, "Player version must succeed");
                var operator = player.withPermission(PermissionSet.ALL_PERMISSIONS);
                require(dispatcher.execute("aul status", operator) == 1, "Operator status must succeed");
                require(dispatcher.execute("aul villages", operator) == 1, "Player registry command must succeed");
                require(dispatcher.execute("aul villages here", operator) == 1, "Player position query must succeed");
                var unprivileged = player.withPermission(PermissionSet.NO_PERMISSIONS);
                require(dispatcher.execute("aul help", unprivileged) == 1, "Public help must succeed");
                require(dispatcher.execute("aul version", unprivileged) == 1, "Public version must succeed");
                boolean denied = false;
                try {
                    dispatcher.execute("aul status", unprivileged);
                } catch (com.mojang.brigadier.exceptions.CommandSyntaxException expected) {
                    denied = true;
                }
                require(denied, "Unprivileged status execution must be denied");
                denied = false;
                try {
                    dispatcher.execute("aul villages here", unprivileged);
                } catch (com.mojang.brigadier.exceptions.CommandSyntaxException expected) {
                    denied = true;
                }
                require(denied, "Unprivileged village query must be denied");
                return session;
            });
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            throw new AssertionError("Player commands failed", e);
        }
    }

    private static void verifyReleased(ClientGameTestContext context, MinecraftServer server) {
        context.runOnClient(client -> require(AulColoniesMod.bootstrap().session(server).isEmpty(),
                "Stopped integrated server session must be released"));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
