package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.governance.Election;
import net.aulcolonies.integration.fabric.VillageElections;
import net.aulcolonies.village.VillageId;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.network.chat.Component;

import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@code /aul village mayor [UUID]} (G1): мэр поселения (без UUID — где стоит источник, иначе ближайшего), его характер,
 * состояние поселения на утро игрового дня, поправки приоритетов и объяснения решений.
 */
final class VillageMayorCommand {
    private VillageMayorCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> node(ModBootstrap bootstrap) {
        return Commands.literal("mayor")
                .executes(context -> run(context.getSource(), bootstrap, null))
                .then(Commands.argument("village", UuidArgument.uuid())
                        .executes(context -> run(context.getSource(), bootstrap, UuidArgument.getUuid(context, "village"))));
    }

    private static int run(CommandSourceStack source, ModBootstrap bootstrap, UUID id) {
        var session = bootstrap.session(source.getServer());
        var economy = bootstrap.economy(source.getServer());
        if (session.isEmpty() || economy.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена."));
            return 0;
        }
        var village = id == null ? VillagePlotCommand.locate(source, session.get()) : session.get().villages().find(new VillageId(id));
        if (village.isEmpty()) {
            source.sendFailure(Component.literal(id == null ? "AUL Colonies: в этом измерении нет зарегистрированных поселений."
                    : "AUL Colonies: неизвестное поселение."));
            return 0;
        }
        var uuid = village.get().id().value();
        var report = economy.get().governance().report(village.get().id());
        if (report.isEmpty()) {
            source.sendSuccess(() -> Component.literal("AUL Colonies: мэр " + uuid + " ещё не назначен — решение раз в игровой день, "
                    + "когда территория загружена и есть взрослые жители."), false);
            return Command.SINGLE_SUCCESS;
        }
        var value = report.get();
        var input = value.input();
        var decision = value.decision();
        var term = value.term();
        var player = term.flatMap(VillageElections.Data::mayor);
        source.sendSuccess(() -> Component.literal("AUL Colonies: мэр поселения " + uuid + " — " + (player.isPresent()
                ? "игрок " + player.get().name() + " (" + player.get().id() + "), решает NPC-заместитель " + value.mayor() : value.mayor()) + " | характер "
                + decision.character().name().toLowerCase(java.util.Locale.ROOT) + " | день " + value.day() + " (тик " + value.tick() + ")"), false);
        term.ifPresent(data -> source.sendSuccess(() -> Component.literal("выборы (G3): срок " + data.term() + " с дня " + data.startDay()
                + ", выборы в день " + Election.electionDay(data.startDay())
                + (Election.votingOpen(data.startDay(), value.day()) ? " (голосование игроков открыто)" : "")
                + ", стаж мэра " + data.streak() + " | заместитель " + data.deputy().map(UUID::toString).orElse("нет")
                + " | кандидатов-игроков " + data.candidates().size() + ", голосов игроков " + data.votes().size()), false));
        source.sendSuccess(() -> Component.literal("жителей " + input.residents() + ", свободных кроватей " + input.freeBeds()
                + ", еда " + input.food() + "/" + input.foodNorm() + ", брёвна " + input.logs() + "/" + input.logNorm()
                + (input.constructionOpen() ? ", стройка открыта" + (input.constructionShortOfWood() ? " (не хватает брёвен)" : "") : "")
                + (input.oldestPlayerRequestDays() > 0 ? ", запрос к игроку ждёт " + input.oldestPlayerRequestDays() + " дн." : "")), false);
        String adjustments = decision.adjustments().isEmpty() ? "нет"
                : decision.adjustments().entrySet().stream().map(entry -> entry.getKey().name().toLowerCase(java.util.Locale.ROOT) + " "
                + (entry.getValue() > 0 ? "+" : "") + entry.getValue()).collect(Collectors.joining(", "));
        source.sendSuccess(() -> Component.literal("поправки приоритетов: " + adjustments), false);
        for (var reason : decision.reasons()) source.sendSuccess(() -> Component.literal("— " + reason), false);
        return Command.SINGLE_SUCCESS;
    }

}
