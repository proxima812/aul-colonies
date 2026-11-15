package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import net.aulcolonies.core.ModBootstrap;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.Permissions;

public final class AulCommands {
    private AulCommands() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, ModBootstrap bootstrap) {
        dispatcher.register(Commands.literal("aul")
                .executes(context -> help(context.getSource()))
                .then(Commands.literal("help").executes(context -> help(context.getSource())))
                .then(Commands.literal("version").executes(context -> {
                    context.getSource().sendSuccess(() -> Component.literal("AUL Colonies " + bootstrap.version()
                            + " | Minecraft " + bootstrap.minecraftVersion()), false);
                    return Command.SINGLE_SUCCESS;
                }))
                .then(Commands.literal("status")
                        .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_MODERATOR))
                        .executes(context -> status(context.getSource(), bootstrap))));
    }

    private static int help(CommandSourceStack source) {
        source.sendSuccess(() -> Component.literal("AUL Colonies: /aul help, /aul version; "
                + "/aul status — для операторов. Авторы: proxima812 и const_proxima."), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int status(CommandSourceStack source, ModBootstrap bootstrap) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена."));
            return 0;
        }
        var active = session.orElseThrow();
        source.sendSuccess(() -> Component.literal("AUL Colonies " + bootstrap.version()
                + " | Foundation | enabled=" + active.config().general().enabled()
                + " | поселений: " + active.villages().villages().size()
                + " | обнаружение, сохранение поселений, AI, экономика, строительство: не реализованы."), false);
        return Command.SINGLE_SUCCESS;
    }
}
