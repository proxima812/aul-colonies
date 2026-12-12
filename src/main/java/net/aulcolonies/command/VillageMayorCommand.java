package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.governance.Approval;
import net.aulcolonies.governance.Election;
import net.aulcolonies.integration.fabric.TownHall;
import net.aulcolonies.integration.fabric.VillageElections;
import net.aulcolonies.integration.fabric.VillageGovernance;
import net.aulcolonies.village.VillageId;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.network.chat.Component;

import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@code /aul village mayor [UUID]} (G1): мэр поселения (без UUID — где стоит источник, иначе ближайшего), его характер,
 * состояние поселения на утро игрового дня, поправки приоритетов и объяснения решений, срок и выборы (G3), одобрение мэра
 * и причина отзыва (G9), и. о. при отсутствии мэра-игрока и день его последнего присутствия (G10). В городе первые строки — мэр
 * участка с колоколом (его решения дня действуют на весь город), затем строка о каждом участке (G13).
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
        // Свежее состояние выборов (G10: день присутствия мэра-игрока обновляется чаще, чем решение дня); иначе — из решения.
        var term = VillageElections.current(source.getServer(), village.get()).or(value::term);
        long today = source.getServer().overworld().getGameTime() / VillageGovernance.DAY_TICKS;
        long absent = term.map(data -> VillageElections.acting(source.getServer(), data, today)).orElse(0L);
        var player = term.flatMap(VillageElections.Data::mayor);
        var bell = value.districts().stream().filter(entry -> entry.seat().bell()).findFirst();
        source.sendSuccess(() -> Component.literal("AUL Colonies: мэр " + bell.map(entry -> "участка №" + entry.seat().district()
                + " с колоколом (решения дня — на весь город, G13) города ").orElse("поселения ") + uuid + " — " + (player.isPresent()
                ? "игрок " + player.get().name() + " (" + player.get().id() + "), " + (absent > 0 ? "и. о. — NPC-заместитель " : "решает NPC-заместитель ")
                + value.mayor() : value.mayor()) + " | характер "
                + decision.character().name().toLowerCase(java.util.Locale.ROOT) + " | день " + value.day() + " (тик " + value.tick() + ")"), false);
        term.ifPresent(data -> source.sendSuccess(() -> Component.literal("выборы (G3): срок " + data.term() + " с дня " + data.startDay()
                + (data.pendingRecall().isPresent() ? ", досрочные выборы в день " : ", выборы в день ") + data.electionDay()
                + (data.votingOpen(value.day()) ? " (голосование игроков открыто)" : "")
                + ", стаж мэра " + data.streak() + " | заместитель " + data.deputy().map(UUID::toString).orElse("нет")
                + " | кандидатов-игроков " + data.candidates().size() + ", голосов игроков " + data.votes().size()), false));
        if (player.isPresent()) {
            var seen = term.flatMap(VillageElections.Data::seen);
            source.sendSuccess(() -> Component.literal(absent > 0
                    ? "и. о. мэра (G10): игрока " + player.get().name() + " нет на сервере " + absent + " дн. (последний раз в день "
                    + seen.map(String::valueOf).orElse("?") + ", порог " + Election.ABSENCE_DAYS + " дн.) → NPC-заместитель " + value.mayor()
                    + " действует за мэра с приоритетами, которые оставил игрок; полномочия /aul mayor вернутся, когда игрок зайдёт"
                    : "присутствие мэра-игрока (G10): " + (seen.isEmpty() ? "ещё не отмечалось" : "последний раз на сервере в день " + seen.get())
                    + "; без него дольше " + Election.ABSENCE_DAYS + " дн. заместитель становится и. о."), false);
        }
        term.flatMap(VillageElections.Data::approval).ifPresent(state -> source.sendSuccess(() -> Component.literal("одобрение мэра (G9): "
                + state.percent() + "% в день " + state.day() + " — " + survey(state.survey()) + " | ниже " + Approval.RECALL_PERCENT
                + "% дней подряд: " + state.lowDays() + " из " + Approval.RECALL_DAYS), false));
        term.flatMap(VillageElections.Data::pendingRecall).ifPresent(recall -> source.sendSuccess(() -> Component.literal("отзыв мэра: одобрение ниже "
                + Approval.RECALL_PERCENT + "% " + recall.state().lowDays() + " дня подряд (в день " + recall.state().day() + " — "
                + recall.state().percent() + "%: " + survey(recall.state().survey()) + ") → досрочные выборы в день " + recall.electionDay()
                + ", отозванный мэр без надбавки за стаж"), false));
        term.flatMap(VillageElections.Data::recalledBefore).ifPresent(recall -> source.sendSuccess(() -> Component.literal("срок "
                + (recall.term() + 1) + " начался досрочными выборами: мэр срока " + recall.term() + " отозван в день " + recall.state().day()
                + " при одобрении " + recall.state().percent() + "% (" + survey(recall.state().survey()) + ")"), false));
        var residence = TownHall.residence(source.getServer(), village.get());
        source.sendSuccess(() -> Component.literal("резиденция мэра (B3): " + residence.map(place -> (place.hall() ? "ратуша, место сбора "
                : "колокол ") + place.pos().getX() + " " + place.pos().getY() + " " + place.pos().getZ()).orElse("нет — ни ратуши, ни колокола у центра (или чанки не загружены)")), false);
        net.aulcolonies.integration.fabric.VillageAssembly.today(source.getServer(), village.get()).ifPresent(meeting -> source.sendSuccess(() ->
                Component.literal("сход жителей (B5): день " + meeting.day() + ", время суток " + meeting.startOfDay() + "–" + meeting.endOfDay()
                        + (residence.isPresent() ? (residence.get().hall() ? " в ратуше" : " у колокола") : " — некуда собираться")
                        + "; не начинается ночью, при рейде и в выгруженной деревне"), false));
        source.sendSuccess(() -> Component.literal("жителей " + input.residents() + ", свободных кроватей " + input.freeBeds()
                + ", еда " + input.food() + "/" + input.foodNorm() + ", брёвна " + input.logs() + "/" + input.logNorm()
                + (input.constructionOpen() ? ", стройка открыта" + (input.constructionShortOfWood() ? " (не хватает брёвен)" : "") : "")
                + (input.oldestPlayerRequestDays() > 0 ? ", запрос к игроку ждёт " + input.oldestPlayerRequestDays() + " дн." : "")), false);
        String adjustments = decision.adjustments().isEmpty() ? "нет"
                : decision.adjustments().entrySet().stream().map(entry -> entry.getKey().name().toLowerCase(java.util.Locale.ROOT) + " "
                + (entry.getValue() > 0 ? "+" : "") + entry.getValue()).collect(Collectors.joining(", "));
        source.sendSuccess(() -> Component.literal("поправки приоритетов: " + adjustments), false);
        for (var reason : decision.reasons()) source.sendSuccess(() -> Component.literal("— " + reason), false);
        districts(source, village.get(), value, today);
        return Command.SINGLE_SUCCESS;
    }

    /** Мэры и выборы участков города (G13): строка на участок; у деревни ничего. */
    private static void districts(CommandSourceStack source, net.aulcolonies.village.Village village, VillageGovernance.Report report, long today) {
        if (report.districts().isEmpty()) return;
        source.sendSuccess(() -> Component.literal("участки города (G13): у каждого свои выборы, мэр и заместитель; голосуют жители участка "
                + "(по кровати) и члены деревни, стоящие в участке; приоритеты общие"), false);
        for (var entry : report.districts()) {
            var seat = entry.seat();
            var data = VillageElections.current(source.getServer(), village, seat);
            var player = data.flatMap(VillageElections.Data::mayor);
            long absent = data.map(term -> VillageElections.acting(source.getServer(), term, today)).orElse(0L);
            var npc = entry.mayor().map(UUID::toString).orElse("нет взрослых");
            String mayor = player.map(value -> "игрок " + value.name() + " (" + value.id() + "), " + (absent > 0 ? "и. о. — " : "за него — ") + npc)
                    .orElse(npc);
            String term = data.map(value -> " | срок " + value.term() + " с дня " + value.startDay()
                    + (value.pendingRecall().isPresent() ? ", досрочные выборы в день " : ", выборы в день ") + value.electionDay()
                    + (value.votingOpen(today) ? " (голосование открыто)" : "") + ", стаж " + value.streak()
                    + " | заместитель " + value.deputy().map(UUID::toString).orElse("нет")
                    + value.approval().map(state -> " | одобрение " + state.percent() + "% (" + survey(state.survey()) + "), ниже "
                    + Approval.RECALL_PERCENT + "% дней подряд: " + state.lowDays() + " из " + Approval.RECALL_DAYS).orElse("")
                    + (absent > 0 ? " | мэра-игрока нет " + absent + " дн." : ""))
                    .orElse(" | выборов ещё не было");
            source.sendSuccess(() -> Component.literal("участок №" + seat.district() + (seat.bell() ? " (колокол)" : "") + ": мэр " + mayor + term), false);
        }
    }

    /** Показатели одобрения (G9) для вывода: кто одобряет и что не в норме. */
    private static String survey(Approval.Survey survey) {
        var broken = new java.util.ArrayList<String>();
        if (!survey.food()) broken.add("еда ниже нормы");
        if (!survey.queue()) broken.add("очередь заказов не в норме");
        if (survey.housed() < survey.adults()) broken.add("без кровати " + (survey.adults() - survey.housed()) + " из " + survey.adults());
        return "взрослых " + survey.adults() + ", одобряют те, у кого в норме " + Approval.NORM_INDICATORS + " из 3 показателей"
                + (broken.isEmpty() ? "; всё в норме" : "; не в норме: " + String.join(", ", broken));
    }
}
