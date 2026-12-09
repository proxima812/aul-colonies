package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.economy.RequestAging;
import net.aulcolonies.economy.RequestPlanner;
import net.aulcolonies.economy.WorkOrder;
import net.aulcolonies.integration.fabric.VillageRequests;
import net.aulcolonies.village.VillageId;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * {@code /aul village requests [UUID]}: последний план запросов поселения (без UUID — где стоит источник, иначе ближайшего):
 * запросы с приоритетом (и надбавкой за ожидание, если запрос ждёт дольше периода старения) и разбивкой склад /
 * изготовление / добыча / игрок, заказы по профессиям (с итоговым приоритетом) и сводка «нужно от игрока».
 */
final class VillageRequestsCommand {
    /** Строк разбивки запросов не больше этого числа, остальное — счётчиком. */
    static final int MAX_LINES = 60;

    private VillageRequestsCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> node(ModBootstrap bootstrap) {
        return Commands.literal("requests")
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
        var requests = economy.get().requests();
        var villageId = village.get().id();
        var uuid = villageId.value();
        var stale = requests.stale(villageId);
        var snapshot = requests.plan(villageId);
        if (snapshot.isEmpty()) {
            source.sendSuccess(() -> Component.literal("AUL Colonies: план запросов поселения " + uuid + " ещё не вычислялся; пересчёт раз в "
                    + VillageRequests.INTERVAL_TICKS + " тиков" + stale.map(last -> " | на тике " + last.tick() + ": " + last.reason()).orElse("")), false);
            return Command.SINGLE_SUCCESS;
        }
        var plan = snapshot.get().plan();
        source.sendSuccess(() -> Component.literal("AUL Colonies: запросы " + uuid + " | план на тике " + snapshot.get().tick()
                + " | жителей " + snapshot.get().population() + " | запросов " + plan.requests().size() + " | заказов " + plan.orders().size()
                + stale.map(last -> " | УСТАРЕЛ: на тике " + last.tick() + " " + last.reason()).orElse(" | актуален")
                + " | пересчёт раз в " + VillageRequests.INTERVAL_TICKS + " тиков"), false);
        if (!snapshot.get().aging().isEmpty()) {
            source.sendSuccess(() -> Component.literal("надбавка за ожидание: +" + RequestAging.STEP + " за каждые " + requests.agingPeriod()
                    + " тиков без полного покрытия складом, не больше +" + RequestAging.MAX_BONUS + "; запросов с надбавкой: "
                    + snapshot.get().aging().size()), false);
        }
        if (!snapshot.get().unavailable().isEmpty()) {
            source.sendSuccess(() -> Component.literal("добыча сейчас невозможна (запрос к игроку): " + snapshot.get().unavailable().entrySet().stream()
                    .map(entry -> entry.getKey() + " — " + entry.getValue()).collect(Collectors.joining(", "))), false);
        }
        if (!snapshot.get().transit().isEmpty()) {
            source.sendSuccess(() -> Component.literal("груз ремесленников (считается складом): " + snapshot.get().transit().entrySet().stream()
                    .map(entry -> entry.getKey() + " ×" + entry.getValue()).collect(Collectors.joining(", "))), false);
        }
        var lines = new ArrayList<String>();
        for (var resolution : plan.requests()) describe(lines, resolution, 0, snapshot.get().aging());
        for (var line : lines.subList(0, Math.min(MAX_LINES, lines.size()))) source.sendSuccess(() -> Component.literal(line), false);
        if (lines.size() > MAX_LINES) source.sendSuccess(() -> Component.literal("... ещё строк: " + (lines.size() - MAX_LINES)), false);
        var byProfession = new EnumMap<Profession, List<WorkOrder>>(Profession.class);
        for (var order : plan.orders()) byProfession.computeIfAbsent(order.profession(), ignored -> new ArrayList<>()).add(order);
        if (byProfession.isEmpty()) source.sendSuccess(() -> Component.literal("заказы: нет"), false);
        byProfession.forEach((profession, orders) -> source.sendSuccess(() -> Component.literal("заказы " + profession.id() + ": "
                + orders.stream().map(VillageRequestsCommand::order).collect(Collectors.joining(", "))), false));
        String player = plan.player().isEmpty() ? "ничего" : plan.player().entrySet().stream()
                .map(entry -> entry.getKey() + " ×" + entry.getValue()).collect(Collectors.joining(", "));
        source.sendSuccess(() -> Component.literal("нужно от игрока: " + player), false);
        return Command.SINGLE_SUCCESS;
    }

    /**
     * Строка запроса и строки его входов с отступом: склад, изготовление, добыча, игрок — только ненулевые части.
     * Приоритет запроса с надбавкой за ожидание показывается как {@code [100 +50 за ожидание]}; входы наследуют итог.
     */
    private static void describe(List<String> lines, RequestPlanner.Resolution resolution, int depth, Map<String, Integer> aging) {
        var request = resolution.request();
        var parts = new ArrayList<String>();
        if (resolution.fromStock() > 0) parts.add("склад " + resolution.fromStock() + stockDetail(resolution.stock(), request.item().key()));
        resolution.craft().ifPresent(craft -> parts.add("изготовление " + resolution.crafted() + " (рецепт " + craft.recipe().id()
                + ", изготовлений " + craft.crafts() + ", можно начать " + craft.ready() + ")"));
        resolution.producer().ifPresent(profession -> parts.add("добыча " + resolution.mined() + " — " + profession.id()));
        if (resolution.player() > 0) parts.add("игроку " + resolution.player());
        String head = depth == 0
                ? "[" + priority(request.priority(), aging.getOrDefault(request.id(), 0)) + "] " + request.kind() + " " + request.requester()
                        + (request.norm() ? " (норма запаса)" : "") + ": "
                : "  ".repeat(depth) + "└ вход: ";
        lines.add(head + request.item().key() + " ×" + request.count() + " — " + String.join(", ", parts));
        resolution.craft().ifPresent(craft -> craft.inputs().forEach(input -> describe(lines, input, depth + 1, aging)));
    }

    /** Приоритет категории и надбавка за ожидание: {@code 100} или {@code 100 +50 за ожидание} (итог в плане — 150). */
    static String priority(int effective, int bonus) {
        return bonus > 0 ? (effective - bonus) + " +" + bonus + " за ожидание" : String.valueOf(effective);
    }

    /** Состав со склада, если он не сводится к самому запрошенному предмету (тег, категория, варианты входа). */
    private static String stockDetail(Map<String, Long> stock, String item) {
        if (stock.size() == 1 && stock.containsKey(item)) return "";
        return " (" + stock.entrySet().stream().map(entry -> entry.getKey() + " " + entry.getValue()).collect(Collectors.joining(", ")) + ")";
    }

    private static String order(WorkOrder order) {
        return order.item().key() + " ×" + order.count() + " [" + order.priority() + "]" + (order.recipe().isEmpty() ? "" : " по " + order.recipe());
    }
}
