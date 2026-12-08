package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.aulcolonies.construction.HousingRule;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.integration.fabric.VillageDevelopment;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

/** {@code /aul village plan}: последнее решение плана развития для поселения, где стоит источник (иначе ближайшего). */
final class VillagePlanCommand {
    private VillagePlanCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> node(ModBootstrap bootstrap) {
        return Commands.literal("plan").executes(context -> run(context.getSource(), bootstrap));
    }

    private static int run(CommandSourceStack source, ModBootstrap bootstrap) {
        var session = bootstrap.session(source.getServer());
        var development = bootstrap.development(source.getServer());
        if (session.isEmpty() || development.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена."));
            return 0;
        }
        var village = VillagePlotCommand.locate(source, session.get());
        if (village.isEmpty()) { source.sendFailure(Component.literal("AUL Colonies: в этом измерении нет зарегистрированных поселений.")); return 0; }
        var id = village.get().id().value();
        var plan = development.get().plan(village.get().id());
        if (plan.isEmpty()) {
            source.sendSuccess(() -> Component.literal("AUL Colonies: план поселения " + id + " ещё не вычислялся; проверка раз в "
                    + VillageDevelopment.INTERVAL_TICKS + " тиков."), false);
            return Command.SINGLE_SUCCESS;
        }
        var last = plan.get();
        var input = last.input();
        String counts = input.territoryLoaded() ? "жителей " + input.residents() + ", кроватей " + input.beds() + ", свободных " + input.freeBeds()
                + " (нужно не меньше " + HousingRule.SPARE_BEDS + ")" : "территория загружена не полностью";
        source.sendSuccess(() -> Component.literal("AUL Colonies: план поселения " + id + " на тике " + last.gameTick() + ": жильё — "
                + label(last.decision()) + " | " + counts + (last.detail().isEmpty() ? "" : " | " + last.detail())
                + " | проверка раз в " + VillageDevelopment.INTERVAL_TICKS + " тиков"), false);
        return Command.SINGLE_SUCCESS;
    }

    private static String label(HousingRule.Decision decision) {
        return switch (decision) {
            case BUILD -> "строить дом";
            case SITE_OPEN -> "ждать: стройка уже идёт";
            case NO_BUILDER -> "ждать: нет жителя-строителя";
            case UNLOADED -> "ждать: территория не загружена";
            case ENOUGH_BEDS -> "кроватей хватает";
        };
    }
}
