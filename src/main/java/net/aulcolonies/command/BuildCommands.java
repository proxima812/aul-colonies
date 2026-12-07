package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.ConstructionSites;
import net.aulcolonies.village.VillageId;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.permissions.Permissions;

import java.util.UUID;

/** {@code /aul build start|status|cancel} (уровень 2): стройка по чертежу, которую выполняет житель-строитель. */
final class BuildCommands {
    private BuildCommands() {}

    static LiteralArgumentBuilder<CommandSourceStack> node(ModBootstrap bootstrap) {
        return Commands.literal("build")
                .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER))
                .executes(context -> usage(context.getSource()))
                .then(Commands.literal("start").then(Commands.argument("village", UuidArgument.uuid())
                        .then(Commands.argument("blueprint", IdentifierArgument.id())
                                .suggests((context, builder) -> SharedSuggestionProvider.suggest(
                                        BlueprintLibrary.load(context.getSource().getServer().getResourceManager()).blueprints().keySet(), builder))
                                .then(Commands.argument("pos", BlockPosArgument.blockPos())
                                        .then(Commands.argument("rotation", IntegerArgumentType.integer(0, 270))
                                                .suggests((context, builder) -> SharedSuggestionProvider.suggest(new String[] {"0", "90", "180", "270"}, builder))
                                                .executes(context -> start(context, bootstrap, false))
                                                .then(Commands.argument("mirror", BoolArgumentType.bool())
                                                        .executes(context -> start(context, bootstrap, BoolArgumentType.getBool(context, "mirror")))))))))
                .then(Commands.literal("status").executes(context -> status(context.getSource(), bootstrap)))
                .then(Commands.literal("cancel").then(Commands.argument("village", UuidArgument.uuid())
                        .executes(context -> cancel(context.getSource(), bootstrap, UuidArgument.getUuid(context, "village")))));
    }

    private static int usage(CommandSourceStack source) {
        source.sendSuccess(() -> Component.literal("AUL Colonies: /aul build start <UUID_поселения> <чертёж> <x y z> <0|90|180|270> [отражение], "
                + "/aul build status, /aul build cancel <UUID_поселения>. Стройку выполняет житель с ролью builder."), false);
        return Command.SINGLE_SUCCESS;
    }

    private static ServerSession session(CommandSourceStack source, ModBootstrap bootstrap) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty()) { source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена.")); return null; }
        if (!session.get().villages().writable() || !session.get().warehouses().writable()) {
            source.sendFailure(Component.literal("AUL Colonies: стройки недоступны — защитный режим сохранений; см. /aul status."));
            return null;
        }
        return session.get();
    }

    private static int start(CommandContext<CommandSourceStack> context, ModBootstrap bootstrap, boolean mirror) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        var source = context.getSource();
        var session = session(source, bootstrap);
        if (session == null) return 0;
        var economy = bootstrap.economy(source.getServer());
        if (economy.isEmpty()) { source.sendFailure(Component.literal("AUL Colonies: учёт резервов недоступен.")); return 0; }
        int rotation = IntegerArgumentType.getInteger(context, "rotation");
        if (rotation % 90 != 0) { source.sendFailure(Component.literal("AUL Colonies: поворот — 0, 90, 180 или 270.")); return 0; }
        var village = session.villages().find(new VillageId(UuidArgument.getUuid(context, "village")));
        if (village.isEmpty()) { source.sendFailure(Component.literal("AUL Colonies: неизвестное поселение.")); return 0; }
        var level = source.getServer().getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(village.get().center().dimension())));
        if (level == null) { source.sendFailure(Component.literal("AUL Colonies: измерение поселения недоступно.")); return 0; }
        var id = IdentifierArgument.getId(context, "blueprint").toString();
        var library = BlueprintLibrary.load(source.getServer().getResourceManager());
        var blueprint = library.blueprints().get(id);
        if (blueprint == null) {
            var error = library.errors().get(id);
            source.sendFailure(Component.literal("AUL Colonies: чертёж " + id + (error == null ? " не найден." : " отклонён: " + error)));
            return 0;
        }
        var pos = BlockPosArgument.getBlockPos(context, "pos");
        var result = session.citizens().constructions().start(level, village.get(), blueprint, pos,
                new BlueprintTransform(rotation / 90, mirror), economy.get(), session.warehouses());
        if (!result.started()) { source.sendFailure(Component.literal("AUL Colonies: " + result.message() + ".")); return 0; }
        source.sendSuccess(() -> Component.literal("AUL Colonies: " + result.message() + "."), true);
        return Command.SINGLE_SUCCESS;
    }

    private static int status(CommandSourceStack source, ModBootstrap bootstrap) {
        var session = session(source, bootstrap);
        if (session == null) return 0;
        var statuses = session.citizens().constructions().statuses(source.getServer());
        source.sendSuccess(() -> Component.literal("AUL Colonies: строек " + statuses.size() + " | хранение: только память сессии"), false);
        for (var status : statuses) {
            var origin = status.origin();
            String progress = status.completed() < 0 ? "площадка выгружена" : status.completed() + "/" + status.total() + " шагов";
            source.sendSuccess(() -> Component.literal(status.id() + " | поселение " + status.village().value() + " | " + status.blueprint()
                    + " | " + origin.getX() + " " + origin.getY() + " " + origin.getZ() + " | поворот " + status.turns() * 90
                    + (status.mirror() ? " с отражением" : "") + " | " + label(status.state()) + " | " + progress
                    + (status.reason().isEmpty() ? "" : " | причина: " + status.reason())
                    + (status.missing().isEmpty() ? "" : " | не хватает " + status.missing())), false);
        }
        return Command.SINGLE_SUCCESS;
    }

    private static String label(ConstructionSites.State state) {
        return switch (state) {
            case ACTIVE -> "идёт";
            case PAUSED -> "приостановлена";
            case DONE -> "завершена";
            case CANCELLED -> "отменена";
        };
    }

    private static int cancel(CommandSourceStack source, ModBootstrap bootstrap, UUID village) {
        var session = session(source, bootstrap);
        if (session == null) return 0;
        var cancelled = session.citizens().constructions().cancel(new VillageId(village));
        if (cancelled.isEmpty()) { source.sendFailure(Component.literal("AUL Colonies: у поселения нет открытой стройки.")); return 0; }
        source.sendSuccess(() -> Component.literal("AUL Colonies: стройка " + cancelled.get()
                + " отменена; резерв снят, поставленные блоки остаются, строитель отнесёт материалы на склад."), true);
        return Command.SINGLE_SUCCESS;
    }
}
