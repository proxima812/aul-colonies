package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.governance.Relation;
import net.aulcolonies.integration.fabric.VillageDiplomacy;
import net.aulcolonies.integration.fabric.VillageFactions;
import net.aulcolonies.integration.fabric.VillageGovernance;
import net.aulcolonies.integration.fabric.VillageStates;
import net.aulcolonies.village.VillageId;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.Permissions;

import java.util.UUID;

/**
 * Государство и раис (G15). Для всех игроков: {@code /aul state} — государство деревни, где стоит игрок; {@code /aul state vote
 * <деревня>} — голос мэра-игрока в совете мэров государства; {@code /aul state ally <деревня>} — предложение союза от главы-игрока.
 * Для оператора: {@code /aul village state [UUID]} — государство поселения (без UUID — под ногами или ближайшее) и
 * {@code /aul village state ally <UUID> <UUID>} — союз двух поселений без согласия глав.
 *
 * <p>Фракции (G16): {@code /aul faction} — фракция деревни, где стоит игрок; {@code /aul faction name [имя]} — имя фракции от
 * раиса-игрока государства, мэра-игрока одиночной деревни или оператора (без имени — имя по столице или деревне).
 *
 * <p>Дипломатия (G17): {@code /aul faction relations} — отношения фракции с оценкой, событиями и объяснением;
 * {@code /aul faction ally|peace|hostile <деревня>} — союз, мир (или разрыв союза) и вражда с фракцией названного поселения
 * от главы-игрока; оператор ставит статус без согласия сторон.
 */
final class StateCommand {
    private StateCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> node(ModBootstrap bootstrap) {
        return Commands.literal("state")
                .executes(context -> VillageStates.show(context.getSource().getPlayerOrException(), bootstrap))
                .then(Commands.literal("vote")
                        .executes(context -> VillageStates.vote(context.getSource().getPlayerOrException(), bootstrap, null))
                        .then(Commands.argument("village", StringArgumentType.greedyString())
                                .suggests((context, builder) -> SharedSuggestionProvider.suggest(
                                        VillageStates.candidates(context.getSource().getPlayerOrException(), bootstrap), builder))
                                .executes(context -> VillageStates.vote(context.getSource().getPlayerOrException(), bootstrap,
                                        StringArgumentType.getString(context, "village")))))
                .then(Commands.literal("ally")
                        .executes(context -> VillageStates.ally(context.getSource().getPlayerOrException(), bootstrap, null))
                        .then(Commands.argument("village", StringArgumentType.greedyString())
                                .executes(context -> VillageStates.ally(context.getSource().getPlayerOrException(), bootstrap,
                                        StringArgumentType.getString(context, "village")))));
    }

    static LiteralArgumentBuilder<CommandSourceStack> faction(ModBootstrap bootstrap) {
        return Commands.literal("faction")
                .executes(context -> VillageFactions.show(context.getSource().getPlayerOrException(), bootstrap))
                .then(Commands.literal("name")
                        .executes(context -> VillageFactions.rename(context.getSource().getPlayerOrException(), bootstrap, null,
                                context.getSource().permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)))
                        .then(Commands.argument("name", StringArgumentType.greedyString())
                                .executes(context -> VillageFactions.rename(context.getSource().getPlayerOrException(), bootstrap,
                                        StringArgumentType.getString(context, "name"),
                                        context.getSource().permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)))))
                .then(Commands.literal("relations")
                        .executes(context -> VillageDiplomacy.relations(context.getSource().getPlayerOrException(), bootstrap)))
                .then(diplomacy(bootstrap, "ally", Relation.Status.ALLIANCE))
                .then(diplomacy(bootstrap, "peace", Relation.Status.PEACE))
                .then(diplomacy(bootstrap, "hostile", Relation.Status.HOSTILITY));
    }

    /** G17: {@code /aul faction ally|peace|hostile [деревня]} — решение главы-игрока или оператора. */
    private static LiteralArgumentBuilder<CommandSourceStack> diplomacy(ModBootstrap bootstrap, String name, Relation.Status wanted) {
        return Commands.literal(name)
                .executes(context -> VillageDiplomacy.declare(context.getSource().getPlayerOrException(), bootstrap, null, wanted,
                        context.getSource().permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)))
                .then(Commands.argument("village", StringArgumentType.greedyString())
                        .suggests((context, builder) -> SharedSuggestionProvider.suggest(
                                VillageDiplomacy.targets(context.getSource().getPlayerOrException(), bootstrap), builder))
                        .executes(context -> VillageDiplomacy.declare(context.getSource().getPlayerOrException(), bootstrap,
                                StringArgumentType.getString(context, "village"), wanted,
                                context.getSource().permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER))));
    }

    static LiteralArgumentBuilder<CommandSourceStack> operator(ModBootstrap bootstrap) {
        return Commands.literal("state")
                .executes(context -> show(context.getSource(), bootstrap, null))
                .then(Commands.literal("ally").then(Commands.argument("first", UuidArgument.uuid()).then(Commands.argument("second", UuidArgument.uuid())
                        .executes(context -> ally(context.getSource(), bootstrap, UuidArgument.getUuid(context, "first"),
                                UuidArgument.getUuid(context, "second"))))))
                .then(Commands.argument("village", UuidArgument.uuid())
                        .executes(context -> show(context.getSource(), bootstrap, UuidArgument.getUuid(context, "village"))));
    }

    private static int show(CommandSourceStack source, ModBootstrap bootstrap, UUID id) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена."));
            return 0;
        }
        var village = id == null ? VillagePlotCommand.locate(source, session.get()) : session.get().villages().find(new VillageId(id));
        if (village.isEmpty()) {
            source.sendFailure(Component.literal(id == null ? "AUL Colonies: в этом измерении нет зарегистрированных поселений."
                    : "AUL Colonies: неизвестное поселение."));
            return 0;
        }
        var server = source.getServer();
        var state = VillageStates.of(server, village.get().id());
        if (state.isEmpty()) {
            source.sendSuccess(() -> VillageStates.none(village.get()), false);
            return Command.SINGLE_SUCCESS;
        }
        long today = server.overworld().getGameTime() / VillageGovernance.DAY_TICKS;
        for (var line : VillageStates.describe(source.getEntity(), server, state.get(), today)) source.sendSuccess(() -> line, false);
        return Command.SINGLE_SUCCESS;
    }

    private static int ally(CommandSourceStack source, ModBootstrap bootstrap, UUID first, UUID second) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty() || !session.get().villages().writable()) {
            source.sendFailure(Component.literal("AUL Colonies: серверная сессия не запущена или реестр в защитном режиме."));
            return 0;
        }
        var a = session.get().villages().find(new VillageId(first));
        var b = session.get().villages().find(new VillageId(second));
        if (a.isEmpty() || b.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: неизвестное поселение."));
            return 0;
        }
        var text = VillageStates.allyByOperator(source.getServer(), session.get(), a.get(), b.get());
        source.sendSuccess(() -> Component.literal(text), true);
        return Command.SINGLE_SUCCESS;
    }
}
