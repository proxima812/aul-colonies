package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.economy.EconomyStatistics;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.network.chat.Component;

import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@code /aul village stats [дней] [UUID]} (уровень 2, задаётся узлом {@code village}): суточная статистика склада поселения
 * за последние N игровых дней ({@code 1..}{@link EconomyStatistics#DAYS}, по умолчанию все хранимые) — по предметам
 * «добыто» (сдано на склад жителями), «израсходовано» (взято со склада жителями) и итог. Без UUID — поселение источника,
 * иначе ближайшее в его измерении.
 */
final class VillageStatsCommand {
    private static final int MAX_LINES = 40;

    private VillageStatsCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> node(ModBootstrap bootstrap) {
        return Commands.literal("stats")
                .executes(context -> run(context.getSource(), bootstrap, EconomyStatistics.DAYS, null))
                .then(Commands.argument("days", IntegerArgumentType.integer(1, EconomyStatistics.DAYS))
                        .executes(context -> run(context.getSource(), bootstrap, IntegerArgumentType.getInteger(context, "days"), null))
                        .then(Commands.argument("village", UuidArgument.uuid())
                                .executes(context -> run(context.getSource(), bootstrap, IntegerArgumentType.getInteger(context, "days"),
                                        UuidArgument.getUuid(context, "village")))))
                .then(Commands.argument("village", UuidArgument.uuid())
                        .executes(context -> run(context.getSource(), bootstrap, EconomyStatistics.DAYS, UuidArgument.getUuid(context, "village"))));
    }

    private static int run(CommandSourceStack source, ModBootstrap bootstrap, int days, UUID id) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty()) { source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена.")); return 0; }
        var active = session.get();
        if (!active.villages().writable() || !active.warehouses().writable()) {
            source.sendFailure(Component.literal("AUL Colonies: реестр недоступен — защитный режим сохранений; см. /aul status."));
            return 0;
        }
        var village = VillagePriorityCommand.village(source, active, id);
        if (village.isEmpty()) return 0;
        var villageId = village.get().id();
        var summary = active.warehouses().statistics().summary(villageId, source.getLevel().getGameTime(), days);
        String storage = active.persistenceAvailable() ? "файл мира" : "только память сессии";
        source.sendSuccess(() -> Component.literal("AUL Colonies: статистика склада поселения " + villageId.value() + " за игровые дни "
                + summary.firstDay() + "–" + summary.lastDay() + " (последних " + days + " из " + EconomyStatistics.DAYS
                + " хранимых; день — " + EconomyStatistics.TICKS_PER_DAY + " тиков от начала мира; хранение: " + storage + ")"), false);
        if (summary.isEmpty()) {
            source.sendSuccess(() -> Component.literal("За этот период жители ничего не сдавали на склад и не брали с него."), false);
            return Command.SINGLE_SUCCESS;
        }
        source.sendSuccess(() -> Component.literal("сдали на склад: " + bySource(summary.deliveredBySource())
                + " | взяли со склада: " + bySource(summary.withdrawnBySource())), false);
        var lines = summary.items();
        for (var line : lines.subList(0, Math.min(MAX_LINES, lines.size()))) {
            long net = line.net();
            source.sendSuccess(() -> Component.literal(line.item() + ": добыто " + line.delivered() + ", израсходовано " + line.withdrawn()
                    + ", итог " + (net > 0 ? "+" : "") + net), false);
        }
        if (lines.size() > MAX_LINES) {
            source.sendSuccess(() -> Component.literal("... ещё предметов: " + (lines.size() - MAX_LINES)), false);
        }
        return Command.SINGLE_SUCCESS;
    }

    private static String bySource(Map<String, Long> totals) {
        if (totals.isEmpty()) return "нет";
        return totals.entrySet().stream().map(entry -> entry.getKey() + " " + entry.getValue()).collect(Collectors.joining(", "));
    }
}
