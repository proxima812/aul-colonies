package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.aulcolonies.construction.HousingRule;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.VillageDevelopment;
import net.aulcolonies.integration.fabric.VillageSurvey;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageTier;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

/**
 * {@code /aul village plan}: последнее решение плана развития для поселения, где стоит источник (иначе ближайшего), и карта
 * разведчика (J4) с лучшими местами для нового поселения.
 */
final class VillagePlanCommand {
    /** Мест для нового поселения в ответе команды. */
    private static final int SITES = 3;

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
            survey(source, session.get(), village.get());
            return Command.SINGLE_SUCCESS;
        }
        var last = plan.get();
        var input = last.input();
        String counts = input.territoryLoaded() ? "жителей " + input.residents() + ", кроватей " + input.beds() + ", свободных " + input.freeBeds()
                + " (нужно не меньше " + input.spareBeds() + ")" : "территория загружена не полностью";
        source.sendSuccess(() -> Component.literal("AUL Colonies: план поселения " + id + " на тике " + last.gameTick() + ": жильё — "
                + label(last.decision()) + " | " + counts + (last.detail().isEmpty() ? "" : " | " + last.detail())
                + " | проверка раз в " + VillageDevelopment.INTERVAL_TICKS + " тиков"), false);
        survey(source, session.get(), village.get());
        return Command.SINGLE_SUCCESS;
    }

    /** Карта разведчика (J4): сколько чанков осмотрено и лучшие места для нового поселения. */
    private static void survey(CommandSourceStack source, ServerSession session, Village village) {
        var map = VillageSurvey.read(source.getServer(), village);
        if (map.isEmpty()) {
            source.sendSuccess(() -> Component.literal("AUL Colonies: разведка — чанк центра не загружен, карта недоступна."), false);
            return;
        }
        if (map.get().isEmpty()) {
            source.sendSuccess(() -> Component.literal("AUL Colonies: разведка — окрестности ещё не осмотрены (разведчик нужен поселению от "
                    + VillageTier.VILLAGE.residents() + " жителей)."), false);
            return;
        }
        var sites = VillageSurvey.sites(source.getServer(), village, session.villages().villages(), SITES);
        var text = new StringBuilder("AUL Colonies: разведка — осмотрено чанков: " + map.get().size() + " (до "
                + VillageSurvey.RANGE + " блоков от центра)");
        if (sites.isEmpty()) text.append(" | подходящего места для нового поселения пока нет");
        for (int index = 0; index < sites.size(); index++) {
            var site = sites.get(index);
            text.append(index == 0 ? " | лучшие места: " : "; ").append(site.x()).append(' ').append(site.y()).append(' ').append(site.z())
                    .append(" (оценка ").append(site.score()).append(", лес ").append(site.forest()).append(", камень ").append(site.stone())
                    .append(", песок ").append(site.sand()).append(", вода ").append(site.water()).append(')');
        }
        source.sendSuccess(() -> Component.literal(text.toString()), false);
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
