package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.NeedKind;
import net.aulcolonies.economy.PriorityTable;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.network.chat.Component;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code /aul village priority [UUID]}, {@code /aul village priority <категория> <0..1000> [UUID]} и
 * {@code /aul village priority reset [UUID]} (уровень 2, задаётся узлом {@code village}): приоритеты категорий поселения.
 * Без UUID — поселение, где стоит источник, иначе ближайшее в его измерении. Категории — имена {@link NeedKind}
 * в нижнем регистре. Сохраняются только отличия от значений по умолчанию (схема 6).
 */
final class VillagePriorityCommand {
    private VillagePriorityCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> node(ModBootstrap bootstrap) {
        var node = Commands.literal("priority")
                .executes(context -> show(context.getSource(), bootstrap, null))
                .then(Commands.argument("village", UuidArgument.uuid())
                        .executes(context -> show(context.getSource(), bootstrap, UuidArgument.getUuid(context, "village"))))
                .then(Commands.literal("reset")
                        .executes(context -> reset(context.getSource(), bootstrap, null))
                        .then(Commands.argument("village", UuidArgument.uuid())
                                .executes(context -> reset(context.getSource(), bootstrap, UuidArgument.getUuid(context, "village")))));
        for (var kind : NeedKind.values()) {
            node.then(Commands.literal(id(kind)).then(Commands.argument("value", IntegerArgumentType.integer(PriorityTable.MIN, PriorityTable.MAX))
                    .executes(context -> set(context.getSource(), bootstrap, kind, IntegerArgumentType.getInteger(context, "value"), null))
                    .then(Commands.argument("village", UuidArgument.uuid())
                            .executes(context -> set(context.getSource(), bootstrap, kind, IntegerArgumentType.getInteger(context, "value"),
                                    UuidArgument.getUuid(context, "village"))))));
        }
        return node;
    }

    static String id(NeedKind kind) { return kind.name().toLowerCase(Locale.ROOT); }

    private static int show(CommandSourceStack source, ModBootstrap bootstrap, UUID id) {
        var session = session(source, bootstrap);
        if (session == null) return 0;
        var village = village(source, session, id);
        if (village.isEmpty()) return 0;
        var villageId = village.get().id();
        var table = session.priorities().table(villageId);
        source.sendSuccess(() -> Component.literal("AUL Colonies: приоритеты поселения " + villageId.value() + " (" + PriorityTable.MIN
                + ".." + PriorityTable.MAX + ", больше — раньше; хранение: " + storage(session) + ")"), false);
        for (var kind : NeedKind.values()) {
            int value = table.priority(kind);
            int fallback = PriorityTable.DEFAULTS.priority(kind);
            source.sendSuccess(() -> Component.literal(id(kind) + " = " + value
                    + (value == fallback ? " (по умолчанию)" : " (по умолчанию " + fallback + ")")), false);
        }
        return Command.SINGLE_SUCCESS;
    }

    private static int set(CommandSourceStack source, ModBootstrap bootstrap, NeedKind kind, int value, UUID id) {
        var session = session(source, bootstrap);
        if (session == null) return 0;
        var village = village(source, session, id);
        if (village.isEmpty()) return 0;
        var villageId = village.get().id();
        int before = session.priorities().table(villageId).priority(kind);
        if (!session.priorities().set(villageId, kind, value)) {
            source.sendSuccess(() -> Component.literal("AUL Colonies: приоритет " + id(kind) + " поселения " + villageId.value()
                    + " уже " + value + "; без изменений."), false);
            return Command.SINGLE_SUCCESS;
        }
        source.sendSuccess(() -> Component.literal("AUL Colonies: приоритет " + id(kind) + " поселения " + villageId.value() + ": "
                + before + " -> " + value + (value == PriorityTable.DEFAULTS.priority(kind) ? " (по умолчанию)" : "")
                + "; хранение: " + storage(session) + "."), true);
        return Command.SINGLE_SUCCESS;
    }

    private static int reset(CommandSourceStack source, ModBootstrap bootstrap, UUID id) {
        var session = session(source, bootstrap);
        if (session == null) return 0;
        var village = village(source, session, id);
        if (village.isEmpty()) return 0;
        var villageId = village.get().id();
        if (!session.priorities().reset(villageId)) {
            source.sendSuccess(() -> Component.literal("AUL Colonies: у поселения " + villageId.value()
                    + " приоритеты по умолчанию; без изменений."), false);
            return Command.SINGLE_SUCCESS;
        }
        source.sendSuccess(() -> Component.literal("AUL Colonies: приоритеты поселения " + villageId.value()
                + " сброшены к значениям по умолчанию."), true);
        return Command.SINGLE_SUCCESS;
    }

    private static String storage(ServerSession session) {
        return session.persistenceAvailable() ? "файл мира" : "только память сессии";
    }

    private static ServerSession session(CommandSourceStack source, ModBootstrap bootstrap) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty()) { source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена.")); return null; }
        if (!session.get().villages().writable()) {
            source.sendFailure(Component.literal("AUL Colonies: реестр недоступен — защитный режим сохранений; см. /aul status."));
            return null;
        }
        return session.get();
    }

    /** Явный UUID или поселение источника (иначе ближайшее в измерении); при неудаче сообщает причину. */
    static Optional<Village> village(CommandSourceStack source, ServerSession session, UUID id) {
        var found = id == null ? VillagePlotCommand.locate(source, session) : session.villages().find(new VillageId(id));
        if (found.isEmpty()) {
            source.sendFailure(Component.literal(id == null ? "AUL Colonies: в этом измерении нет зарегистрированных поселений."
                    : "AUL Colonies: неизвестное поселение " + id + "."));
        }
        return found;
    }
}
