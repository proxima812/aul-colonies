package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.aulcolonies.governance.Taxation;
import net.aulcolonies.integration.fabric.PlayerText;
import net.aulcolonies.integration.fabric.VillageMembers;
import net.aulcolonies.integration.fabric.VillageTaxes;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.network.chat.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * Налог деревни (P12, P14): {@code tax} — формула с множителем статуса и ставкой, налог и долги членов, {@code tax <ставка>} —
 * задать ставку в процентах в пределах {@link Taxation#MIN_RATE}–{@link Taxation#MAX_RATE}, {@code tax reset} — вернуть
 * правило мэра-жителя. Один узел
 * для мэра-игрока ({@code /aul mayor tax}, только своя деревня под ногами) и оператора ({@code /aul village tax ... [UUID]}).
 * Хранение и проверка — {@link VillageTaxes}.
 */
final class TaxCommand {
    /** Сколько членов показывать в списке. */
    private static final int MAX_LINES = 20;

    private TaxCommand() {}

    @FunctionalInterface
    private interface Action {
        int run(CommandContext<CommandSourceStack> context, MembersCommand.Target target);
    }

    static LiteralArgumentBuilder<CommandSourceStack> node(String prefix, boolean byId, MembersCommand.Resolver resolver) {
        var root = Commands.literal("tax");
        tail(root, byId, resolver, (context, target) -> list(context.getSource(), target, prefix));
        var rate = Commands.argument("rate", IntegerArgumentType.integer(Taxation.MIN_RATE, Taxation.MAX_RATE));
        tail(rate, byId, resolver, (context, target) -> set(context.getSource(), target,
                Optional.of(IntegerArgumentType.getInteger(context, "rate"))));
        root.then(rate);
        var reset = Commands.literal("reset");
        tail(reset, byId, resolver, (context, target) -> set(context.getSource(), target, Optional.empty()));
        root.then(reset);
        return root;
    }

    private static void tail(ArgumentBuilder<CommandSourceStack, ?> node, boolean byId, MembersCommand.Resolver resolver, Action action) {
        node.executes(context -> run(context, resolver, null, action));
        if (byId) node.then(Commands.argument("village", UuidArgument.uuid())
                .executes(context -> run(context, resolver, UuidArgument.getUuid(context, "village"), action)));
    }

    private static int run(CommandContext<CommandSourceStack> context, MembersCommand.Resolver resolver, UUID village, Action action) {
        var target = resolver.resolve(context.getSource(), village);
        return target == null ? 0 : action.run(context, target);
    }

    private static void say(CommandSourceStack source, ChatFormatting color, String ru, String en) {
        source.sendSuccess(() -> Component.literal(PlayerText.t(source.getEntity(), ru, en)).withStyle(color), false);
    }

    private static String village(CommandSourceStack source, MembersCommand.Target target) {
        return PlayerText.village(source.getEntity(), target.village().id());
    }

    private static int unloaded(CommandSourceStack source, MembersCommand.Target target) {
        source.sendFailure(Component.literal(PlayerText.t(source.getEntity(), "Деревня " + village(source, target) + " не загружена: подойдите ближе к её центру.",
                village(source, target) + " is not loaded: move closer to its center.")));
        return 0;
    }

    private static int list(CommandSourceStack source, MembersCommand.Target target, String prefix) {
        var rate = VillageTaxes.rate(target.level(), target.village());
        var book = VillageTaxes.book(target.level(), target.village());
        var overview = VillageMembers.overview(target.level(), target.village());
        if (rate.isEmpty() || book.isEmpty() || overview.isEmpty()) return unloaded(source, target);
        boolean ru = PlayerText.russian(source.getEntity());
        long today = overview.get().today();
        var rank = VillageTaxes.rank(target.level(), target.village());
        var property = VillageTaxes.property(target.level(), target.village());
        say(source, ChatFormatting.GOLD, "Налог деревни " + village(source, target) + " за " + Taxation.PERIOD_DAYS + " дн.: (база "
                        + Taxation.BASE_TAX + " + " + Taxation.BED_TAX + " за кровать купленного дома) × статус " + VillageTaxes.explain(rank, true)
                        + " × ставка " + VillageTaxes.explain(rate.get(), true) + "; срок кончается через " + Taxation.daysLeft(today) + " дн.",
                "Tax of " + village(source, target) + " per " + Taxation.PERIOD_DAYS + " days: (base " + Taxation.BASE_TAX + " + "
                        + Taxation.BED_TAX + " per bed of a bought house) × status " + VillageTaxes.explain(rank, false)
                        + " × rate " + VillageTaxes.explain(rate.get(), false) + "; the term ends in " + Taxation.daysLeft(today) + " day(s).");
        var members = overview.get().roster().members();
        for (var member : members.subList(0, Math.min(MAX_LINES, members.size()))) {
            var due = book.get().due(member.id());
            int beds = property.getOrDefault(member.id(), 0);
            var bill = Taxation.bill(true, beds, rank, rate.get());
            String tax = (ru ? "налог " + bill.total() + " изум." : "tax " + bill.total() + " emerald(s)")
                    + (beds > 0 ? (ru ? " (кроватей " + beds + ")" : " (" + beds + " bed(s))") : "") + "; ";
            String state;
            if (due.isEmpty()) state = ru ? "налог ещё не начислялся" : "no tax assessed yet";
            else if (due.get().outstanding() <= 0) state = ru ? "долга нет" : "no debt";
            else state = (ru ? "долг " + due.get().outstanding() + " изум." : "debt " + due.get().outstanding() + " emerald(s)")
                    + (due.get().arrears() > 0 ? (ru ? ", просрочено " + due.get().arrears() + ", сроков с долгом " + due.get().strikes()
                    : ", " + due.get().arrears() + " overdue, terms in debt " + due.get().strikes()) : "");
            String line = "• " + member.name() + " — " + tax + state;
            source.sendSuccess(() -> Component.literal(line).withStyle(due.filter(value -> value.arrears() > 0).isPresent()
                    ? ChatFormatting.RED : ChatFormatting.WHITE), false);
        }
        if (members.size() > MAX_LINES) say(source, ChatFormatting.GRAY, "… ещё " + (members.size() - MAX_LINES), "… " + (members.size() - MAX_LINES) + " more");
        say(source, ChatFormatting.GRAY, "Задать ставку: " + prefix + " <" + Taxation.MIN_RATE + ".." + Taxation.MAX_RATE + "> (%); вернуть правило мэра-жителя: "
                        + prefix + " reset. Налог списывается со счёта члена или закрывается сдачей по заказу; неуплата — предупреждение, через "
                        + Taxation.PENALTY_DAYS + " дн. репутация " + Taxation.REPUTATION_PENALTY + " и купленные дома возвращаются деревне, второй срок с долгом — исключение. "
                        + "Владелец дома не член деревни платит за дом без базы.",
                "Set the rate: " + prefix + " <" + Taxation.MIN_RATE + ".." + Taxation.MAX_RATE + "> (%); back to the resident mayor's rule: "
                        + prefix + " reset. Tax is charged from a member's account or paid by order deliveries; unpaid — a warning, after "
                        + Taxation.PENALTY_DAYS + " day(s) reputation " + Taxation.REPUTATION_PENALTY + " and bought houses return to the village, "
                        + "a second term in debt — expulsion. A house owner who is not a member pays for the house without the base.");
        return Command.SINGLE_SUCCESS;
    }

    private static int set(CommandSourceStack source, MembersCommand.Target target, Optional<Integer> rate) {
        var changed = VillageTaxes.setRate(target.level(), target.village(), rate, target.actor());
        if (changed.isEmpty()) return unloaded(source, target);
        var now = VillageTaxes.rate(target.level(), target.village());
        String ruText = now.map(value -> VillageTaxes.explain(value, true)).orElse("");
        String enText = now.map(value -> VillageTaxes.explain(value, false)).orElse("");
        if (!changed.get()) {
            say(source, ChatFormatting.YELLOW, "Налог деревни " + village(source, target) + " уже " + ruText + "; без изменений.",
                    "The tax of " + village(source, target) + " is already " + enText + "; no change.");
            return Command.SINGLE_SUCCESS;
        }
        say(source, ChatFormatting.GREEN, "Налог деревни " + village(source, target) + ": " + ruText + ". Новая ставка начисляется с начала следующего срока.",
                "The tax of " + village(source, target) + ": " + enText + ". The new rate applies from the start of the next term.");
        return Command.SINGLE_SUCCESS;
    }
}
