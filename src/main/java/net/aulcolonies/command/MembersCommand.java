package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.governance.Admission;
import net.aulcolonies.integration.fabric.PlayerText;
import net.aulcolonies.integration.fabric.VillageMembers;
import net.aulcolonies.village.Village;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;

import java.util.Optional;
import java.util.UUID;

/**
 * Приём и исключение игроков (G11): {@code members}, {@code members mode open|application},
 * {@code members accept|reject|exclude <игрок>}. Один узел для мэра-игрока ({@code /aul mayor members}, только своя деревня
 * под ногами) и оператора ({@code /aul village members ... [UUID]}, любая деревня). Правила — {@link Admission}, хранение и
 * действия — {@link VillageMembers}. Сообщения на языке игрока, из консоли — по-русски.
 */
final class MembersCommand {
    /** Сколько членов показывать в списке. */
    private static final int MAX_LINES = 20;

    private MembersCommand() {}

    /** Деревня, которой управляет источник команды; {@code self} — UUID игрока-источника (себя исключить нельзя). */
    record Target(ServerSession session, ServerLevel level, Village village, Optional<UUID> self, String actor) {}

    /** Находит деревню по источнику и необязательному UUID; при отказе источнику уже сказано, почему, и вернётся {@code null}. */
    @FunctionalInterface
    interface Resolver {
        Target resolve(CommandSourceStack source, UUID village);
    }

    @FunctionalInterface
    private interface Action {
        int run(CommandContext<CommandSourceStack> context, Target target);
    }

    /**
     * Узел {@code members}. {@code prefix} — как набирать команду в подсказках; {@code byId} — добавлять ли необязательный
     * UUID деревни в конец каждой ветви (оператор).
     */
    static LiteralArgumentBuilder<CommandSourceStack> node(String prefix, boolean byId, Resolver resolver) {
        var root = Commands.literal("members");
        tail(root, byId, resolver, (context, target) -> list(context.getSource(), target, prefix));
        var mode = Commands.literal("mode");
        for (var value : Admission.Mode.values()) {
            var literal = Commands.literal(id(value));
            tail(literal, byId, resolver, (context, target) -> mode(context.getSource(), target, value));
            mode.then(literal);
        }
        root.then(mode);
        root.then(player("accept", byId, resolver, (context, target) -> accept(context.getSource(), target, name(context))));
        root.then(player("reject", byId, resolver, (context, target) -> reject(context.getSource(), target, name(context))));
        root.then(player("exclude", byId, resolver, (context, target) -> exclude(context.getSource(), target, name(context))));
        return root;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> player(String literal, boolean byId, Resolver resolver, Action action) {
        var argument = Commands.argument("player", StringArgumentType.word())
                .suggests((context, builder) -> SharedSuggestionProvider.suggest(context.getSource().getOnlinePlayerNames(), builder));
        tail(argument, byId, resolver, action);
        return Commands.literal(literal).then(argument);
    }

    private static void tail(ArgumentBuilder<CommandSourceStack, ?> node, boolean byId, Resolver resolver, Action action) {
        node.executes(context -> run(context, resolver, null, action));
        if (byId) node.then(Commands.argument("village", UuidArgument.uuid())
                .executes(context -> run(context, resolver, UuidArgument.getUuid(context, "village"), action)));
    }

    private static int run(CommandContext<CommandSourceStack> context, Resolver resolver, UUID village, Action action) {
        var target = resolver.resolve(context.getSource(), village);
        return target == null ? 0 : action.run(context, target);
    }

    private static String name(CommandContext<CommandSourceStack> context) { return StringArgumentType.getString(context, "player"); }

    private static String id(Admission.Mode mode) {
        return switch (mode) {
            case OPEN -> "open";
            case APPLICATION -> "application";
        };
    }

    private static void say(CommandSourceStack source, ChatFormatting color, String ru, String en) {
        source.sendSuccess(() -> Component.literal(PlayerText.t(source.getEntity(), ru, en)).withStyle(color), false);
    }

    private static void fail(CommandSourceStack source, String ru, String en) {
        source.sendFailure(Component.literal(PlayerText.t(source.getEntity(), ru, en)));
    }

    private static String village(CommandSourceStack source, Target target) { return PlayerText.village(source.getEntity(), target.village().id()); }

    private static int unloaded(CommandSourceStack source, Target target) {
        fail(source, "Деревня " + village(source, target) + " не загружена: подойдите ближе к её центру.",
                village(source, target) + " is not loaded: move closer to its center.");
        return 0;
    }

    private static int list(CommandSourceStack source, Target target, String prefix) {
        var overview = VillageMembers.overview(target.level(), target.village());
        if (overview.isEmpty()) return unloaded(source, target);
        var roster = overview.get().roster();
        var admission = overview.get().admission();
        long today = overview.get().today();
        boolean open = admission.mode() == Admission.Mode.OPEN;
        say(source, ChatFormatting.GOLD, "Деревня " + village(source, target) + ": вступление " + (open ? "открыто" : "по заявке")
                        + ", членов-игроков " + roster.members().size() + "/" + net.aulcolonies.governance.Membership.MAX_MEMBERS + ".",
                village(source, target) + ": admission is " + (open ? "open" : "by application") + ", player members "
                        + roster.members().size() + "/" + net.aulcolonies.governance.Membership.MAX_MEMBERS + ".");
        var members = roster.members();
        for (var member : members.subList(0, Math.min(MAX_LINES, members.size()))) {
            say(source, ChatFormatting.WHITE, "• " + member.name() + " — " + member.days(today) + " дн., сдано " + member.delivered() + ", заказов "
                            + member.completed() + (member.claim().isPresent() ? ", есть заказ" : ""),
                    "• " + member.name() + " — " + member.days(today) + " day(s), delivered " + member.delivered() + ", orders "
                            + member.completed() + (member.claim().isPresent() ? ", has an order" : ""));
        }
        if (members.size() > MAX_LINES) say(source, ChatFormatting.GRAY, "… ещё " + (members.size() - MAX_LINES), "… " + (members.size() - MAX_LINES) + " more");
        for (var applicant : admission.applicants()) {
            long left = Math.max(0, Admission.APPLICATION_DAYS - (today - applicant.day()));
            say(source, ChatFormatting.YELLOW, applicant.approved()
                            ? "Заявка " + applicant.name() + " принята — ждём вступления (ещё " + left + " дн.)"
                            : "Заявка " + applicant.name() + " ждёт решения (ещё " + left + " дн.): " + prefix + " accept|reject " + applicant.name(),
                    applicant.approved()
                            ? "Application of " + applicant.name() + " accepted — waiting for them to join (" + left + " day(s) left)"
                            : "Application of " + applicant.name() + " awaits a decision (" + left + " day(s) left): " + prefix + " accept|reject " + applicant.name());
        }
        for (var excluded : admission.excluded()) {
            long left = Math.max(0, Admission.EXCLUSION_DAYS - (today - excluded.day()));
            say(source, ChatFormatting.GRAY, "Исключённый игрок " + excluded.name() + ": ещё " + left + " дн. вступает только по заявке",
                    "Expelled " + excluded.name() + ": may rejoin only by application for " + left + " more day(s)");
        }
        say(source, ChatFormatting.GRAY, "Режим: " + prefix + " mode open|application; исключить: " + prefix + " exclude <игрок>.",
                "Mode: " + prefix + " mode open|application; expel: " + prefix + " exclude <player>.");
        return Command.SINGLE_SUCCESS;
    }

    private static int mode(CommandSourceStack source, Target target, Admission.Mode mode) {
        var changed = VillageMembers.setMode(target.level(), target.village(), mode, target.actor());
        if (changed.isEmpty()) return unloaded(source, target);
        boolean open = mode == Admission.Mode.OPEN;
        if (!changed.get()) {
            say(source, ChatFormatting.YELLOW, "Вступление в деревню " + village(source, target) + " уже " + (open ? "открыто" : "по заявке") + "; без изменений.",
                    "Admission to " + village(source, target) + " is already " + (open ? "open" : "by application") + "; no change.");
            return Command.SINGLE_SUCCESS;
        }
        say(source, ChatFormatting.GREEN, "Вступление в деревню " + village(source, target) + (open
                        ? " открыто: игроки вступают сами (кроме недавно исключённых). Поданные заявки остаются до решения."
                        : " по заявке: /aul village join подаёт заявку, вы принимаете или отклоняете её."),
                "Admission to " + village(source, target) + (open
                        ? " is open: players join on their own (except recently expelled ones). Filed applications stay until decided."
                        : " is by application: /aul village join files an application that you accept or reject."));
        return Command.SINGLE_SUCCESS;
    }

    private static int accept(CommandSourceStack source, Target target, String query) {
        var change = VillageMembers.accept(target.session(), target.level(), target.village(), query, target.actor());
        return switch (change.outcome()) {
            case UNLOADED -> unloaded(source, target);
            case UNKNOWN, SELF -> noApplication(source, target, query);
            case ADMITTED -> {
                say(source, ChatFormatting.GREEN, "Игрок " + change.name() + " принят и вступил в деревню " + village(source, target) + ".",
                        change.name() + " was accepted and joined " + village(source, target) + ".");
                yield Command.SINGLE_SUCCESS;
            }
            case DONE -> {
                say(source, ChatFormatting.GREEN, "Заявка " + change.name() + " принята: вступить можно командой /aul village join (в течение "
                                + Admission.APPLICATION_DAYS + " дн.).",
                        "The application of " + change.name() + " is accepted: they join with /aul village join (within "
                                + Admission.APPLICATION_DAYS + " day(s)).");
                yield Command.SINGLE_SUCCESS;
            }
        };
    }

    private static int reject(CommandSourceStack source, Target target, String query) {
        var change = VillageMembers.reject(target.level(), target.village(), query, target.actor());
        return switch (change.outcome()) {
            case UNLOADED -> unloaded(source, target);
            case UNKNOWN, SELF -> noApplication(source, target, query);
            case DONE, ADMITTED -> {
                say(source, ChatFormatting.YELLOW, "Заявка " + change.name() + " отклонена.", "The application of " + change.name() + " is rejected.");
                yield Command.SINGLE_SUCCESS;
            }
        };
    }

    private static int noApplication(CommandSourceStack source, Target target, String query) {
        fail(source, "Нет заявки игрока «" + query + "» в деревню " + village(source, target) + " (или имя неоднозначно).",
                "No application from \"" + query + "\" to " + village(source, target) + " (or the name is ambiguous).");
        return 0;
    }

    private static int exclude(CommandSourceStack source, Target target, String query) {
        var change = VillageMembers.exclude(target.level(), target.village(), query, target.self(), target.actor());
        return switch (change.outcome()) {
            case UNLOADED -> unloaded(source, target);
            case UNKNOWN -> {
                fail(source, "В деревне " + village(source, target) + " нет члена «" + query + "» (или имя неоднозначно).",
                        village(source, target) + " has no member \"" + query + "\" (or the name is ambiguous).");
                yield 0;
            }
            case SELF -> {
                fail(source, "Себя исключить нельзя: чтобы выйти из деревни, /aul village leave.", "You cannot expel yourself: to leave the village, /aul village leave.");
                yield 0;
            }
            case DONE, ADMITTED -> {
                say(source, ChatFormatting.YELLOW, "Игрок " + change.name() + " исключён из деревни " + village(source, target) + (change.released() ? "; заказ игрока освобождён" : "")
                                + "; голос и кандидатура сняты" + (change.mayor() ? "; должность мэра перешла к заместителю" : "")
                                + ". Ближайшие " + Admission.EXCLUSION_DAYS + " дн. вступить можно только по заявке.",
                        change.name() + " was expelled from " + village(source, target) + (change.released() ? "; their order is released" : "")
                                + "; their vote and candidacy are withdrawn" + (change.mayor() ? "; the mayor's office passed to the deputy" : "")
                                + ". For " + Admission.EXCLUSION_DAYS + " day(s) they may rejoin only by application.");
                yield Command.SINGLE_SUCCESS;
            }
        };
    }
}
