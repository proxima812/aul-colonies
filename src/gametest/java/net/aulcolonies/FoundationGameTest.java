package net.aulcolonies;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.permissions.PermissionSet;

/** Запускается только явно на отдельном тестовом сервере, не входит в обычный build. */
public final class FoundationGameTest {
    @GameTest
    public void initializationAndConsoleCommands(GameTestHelper helper) throws CommandSyntaxException {
        var server = helper.getLevel().getServer();
        var session = AulColoniesMod.bootstrap().session(server).orElseThrow();
        helper.assertTrue(session.villages().villages().isEmpty(), "Foundation must not inject test villages");
        var dispatcher = server.getCommands().getDispatcher();
        var console = server.createCommandSourceStack();
        helper.assertTrue(dispatcher.execute("aul help", console) == 1, "Console help must succeed");
        helper.assertTrue(dispatcher.execute("aul version", console) == 1, "Console version must succeed");
        helper.assertTrue(dispatcher.execute("aul status", console) == 1, "Console status must succeed");
        helper.assertTrue(dispatcher.execute("aul villages", console) == 1, "Empty village registry must be readable");
        helper.assertTrue(dispatcher.execute("aul villages here", console) == 1, "Console position query must succeed");
        var unprivileged = console.withPermission(PermissionSet.NO_PERMISSIONS);
        helper.assertTrue(dispatcher.execute("aul help", unprivileged) == 1, "Help must be public");
        helper.assertTrue(dispatcher.execute("aul version", unprivileged) == 1, "Version must be public");
        helper.assertTrue(!dispatcher.getRoot().getChild("aul").getChild("status").canUse(unprivileged),
                "Status must require moderator permission");
        helper.assertTrue(!dispatcher.getRoot().getChild("aul").getChild("villages").canUse(unprivileged),
                "Village registry must require moderator permission");
        helper.succeed();
    }
}
