package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageLocation;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.util.Mth;

import java.util.Comparator;

public final class AulCommands {
    private static final int PAGE_SIZE = 10;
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
                        .executes(context -> status(context.getSource(), bootstrap)))
                .then(Commands.literal("villages")
                        .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_MODERATOR))
                        .executes(context -> villages(context.getSource(), bootstrap, 1))
                        .then(Commands.argument("page", IntegerArgumentType.integer(1))
                                .executes(context -> villages(context.getSource(), bootstrap,
                                        IntegerArgumentType.getInteger(context, "page"))))
                        .then(Commands.literal("here")
                                .executes(context -> villageHere(context.getSource(), bootstrap)))));
    }

    private static int help(CommandSourceStack source) {
        source.sendSuccess(() -> Component.literal("AUL Colonies: /aul help, /aul version; "
                + "/aul status, /aul villages [страница|here] — для операторов. Авторы: proxima812 и const_proxima."), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int villages(CommandSourceStack source, ModBootstrap bootstrap, int page) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена."));
            return 0;
        }
        if (!session.orElseThrow().villages().writable()) {
            source.sendFailure(Component.literal("AUL Colonies: реестр недоступен — защитный режим сохранений; см. /aul status."));
            return 0;
        }
        var entries = session.orElseThrow().villages().villages().stream()
                .sorted(Comparator.comparing((Village village) -> village.center().dimension())
                        .thenComparingInt(village -> village.center().x())
                        .thenComparingInt(village -> village.center().z())
                        .thenComparing(village -> village.id().value())).toList();
        int pages = Math.max(1, (entries.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        if (page > pages) {
            source.sendFailure(Component.literal("AUL Colonies: нет страницы " + page + "; всего страниц: " + pages));
            return 0;
        }
        source.sendSuccess(() -> Component.literal("AUL Colonies: поселений: " + entries.size()
                + " | страница " + page + "/" + pages
                + " | сохранение=" + (session.orElseThrow().persistenceAvailable() ? "ready" : "protected")
                + " | обнаружение=" + (session.orElseThrow().discovery().enabled() ? "enabled" : "disabled")), false);
        int start = (page - 1) * PAGE_SIZE;
        for (var village : entries.subList(start, Math.min(start + PAGE_SIZE, entries.size()))) {
            source.sendSuccess(() -> describeVillage(village), false);
        }
        return Command.SINGLE_SUCCESS;
    }

    private static int villageHere(CommandSourceStack source, ModBootstrap bootstrap) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена."));
            return 0;
        }
        if (!session.orElseThrow().villages().writable()) {
            source.sendFailure(Component.literal("AUL Colonies: реестр недоступен — защитный режим сохранений; см. /aul status."));
            return 0;
        }
        var position = source.getPosition();
        var point = new VillageLocation(source.getLevel().dimension().identifier().toString(),
                Mth.floor(position.x), Mth.floor(position.y), Mth.floor(position.z));
        var village = session.orElseThrow().villages().findContaining(point);
        source.sendSuccess(() -> village.map(AulCommands::describeVillage)
                .orElseGet(() -> Component.literal("AUL Colonies: в этой точке нет зарегистрированного поселения; "
                        + "обнаружение=" + (session.orElseThrow().discovery().enabled() ? "enabled" : "disabled"))), false);
        return Command.SINGLE_SUCCESS;
    }

    private static Component describeVillage(Village village) {
        var center = village.center();
        return Component.literal(village.id().value() + " | " + center.dimension()
                + " | " + center.x() + " " + center.y() + " " + center.z()
                + " | радиус=" + village.radius() + " | " + village.state()
                + " | жителей: " + village.citizens().size());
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
                + " | поселений: " + (active.villages().writable() ? active.villages().villages().size() : "недоступно")
                + " | сохранение=" + (active.persistenceAvailable() ? "ready" : "protected")
                + (active.persistenceAvailable() ? "" : " (" + active.diagnostic() + ")")
                + " | обнаружение=" + (active.discovery().enabled() ? "enabled" : "disabled")
                + " | очередь чанков=" + active.discovery().queuedChunks()
                + " | пропуски/рестарты=" + active.discovery().rejectedChunks() + "/" + active.discovery().scanRestarts()
                + "/" + active.discovery().rejectedCandidates()
                + " | AI, экономика, строительство: не реализованы."), false);
        return Command.SINGLE_SUCCESS;
    }
}
