package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.aulcolonies.construction.HousingRule;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.NeedKind;
import net.aulcolonies.economy.PriorityTable;
import net.aulcolonies.governance.Election;
import net.aulcolonies.governance.OfficePowers;
import net.aulcolonies.integration.fabric.PlayerText;
import net.aulcolonies.integration.fabric.VillageDevelopment;
import net.aulcolonies.integration.fabric.VillageElections;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.Locale;
import java.util.stream.Collectors;

/**
 * Полномочия игрока-мэра (G4): {@code /aul mayor}, {@code /aul mayor priority [категория значение|reset]},
 * {@code /aul mayor plan}, приём и исключение игроков {@code /aul mayor members ...} (G11, {@link MembersCommand}) и налог членов
 * {@code /aul mayor tax [ставка|reset]} (P12, {@link TaxCommand}). Команда доступна всем без прав оператора, но работает только для игрока, избранного мэром деревни
 * ({@link OfficePowers}), и только на территории этой деревни: чужой деревней управлять нельзя. Приоритеты хранятся в тех же
 * {@code VillagePriorities}, что и у {@code /aul village priority}: переопределения мэра-игрока имеют силу переопределений
 * игрока, а поправки NPC-заместителя ({@code MayorPolicy}) по-прежнему добавляются сверху. Сообщения на языке игрока.
 */
final class MayorCommand {
    private MayorCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> node(ModBootstrap bootstrap) {
        var priority = Commands.literal("priority")
                .executes(context -> priorities(context.getSource(), bootstrap))
                .then(Commands.literal("reset").executes(context -> reset(context.getSource(), bootstrap)));
        for (var kind : NeedKind.values()) {
            priority.then(Commands.literal(VillagePriorityCommand.id(kind)).then(Commands.argument("value",
                            IntegerArgumentType.integer(PriorityTable.MIN, PriorityTable.MAX))
                    .executes(context -> set(context.getSource(), bootstrap, kind, IntegerArgumentType.getInteger(context, "value")))));
        }
        return Commands.literal("mayor")
                .executes(context -> status(context.getSource(), bootstrap))
                .then(priority)
                .then(Commands.literal("plan").executes(context -> plan(context.getSource(), bootstrap)))
                .then(MembersCommand.node("/aul mayor members", false, (source, village) -> {
                    var office = office(source, bootstrap, OfficePowers.Power.MEMBERS);
                    return office == null ? null : new MembersCommand.Target(office.session(), office.level(), office.village(),
                            java.util.Optional.of(office.player().getUUID()), "Mayor " + office.player().getUUID());
                }))
                .then(TaxCommand.node("/aul mayor tax", false, (source, village) -> {
                    var office = office(source, bootstrap, OfficePowers.Power.TAXES);
                    return office == null ? null : new MembersCommand.Target(office.session(), office.level(), office.village(),
                            java.util.Optional.of(office.player().getUUID()), "Mayor " + office.player().getUUID());
                }));
    }

    /** Деревня под ногами игрока, в которой он мэр; при отказе игроку уже сказано, почему. */
    private record Office(ServerPlayer player, ServerSession session, ServerLevel level, Village village) {}

    private static Office office(CommandSourceStack source, ModBootstrap bootstrap, OfficePowers.Power power) {
        var player = source.getPlayer();
        if (player == null) {
            source.sendFailure(Component.literal("AUL Colonies: команду выполняет игрок; операторам — /aul village priority|plan."));
            return null;
        }
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty() || !bootstrap.config().general().enabled() || !(player.level() instanceof ServerLevel level)) {
            tell(player, ChatFormatting.RED, "AUL Colonies: серверная сессия ещё не запущена.", "AUL Colonies: the server session has not started yet.");
            return null;
        }
        if (!session.get().villages().writable()) {
            tell(player, ChatFormatting.RED, "AUL Colonies: реестр недоступен — защитный режим сохранений.", "AUL Colonies: the registry is unavailable (protected save mode).");
            return null;
        }
        var village = session.get().villages().findContaining(new VillageLocation(level.dimension().identifier().toString(),
                player.getBlockX(), player.getBlockY(), player.getBlockZ()));
        if (village.isEmpty() || village.get().state() != VillageState.ACTIVE) {
            tell(player, ChatFormatting.RED, "Полномочия мэра действуют на территории вашей деревни: подойдите к ней.",
                    "Mayor powers work on your village's territory: go to your village.");
            return null;
        }
        if (!OfficePowers.allows(VillageElections.playerMayor(level, village.get()), player.getUUID(), power)) {
            // G13: мэр участка города без колокола — должность есть, но полномочия на весь город у мэра участка с колоколом.
            var district = VillageElections.districtMayor(level, village.get(), player.getUUID());
            if (district.isPresent()) {
                tell(player, ChatFormatting.YELLOW, "Вы мэр участка №" + district.getAsInt() + " города " + PlayerText.village(player, village.get().id())
                                + ". Приоритеты и члены общие для города: ими распоряжается мэр участка с колоколом. Склад, мастерскую и лесопилку "
                                + "выбирает совет мэров участков (за вас голосует ваш заместитель): /aul village plan.",
                        "You are the mayor of district #" + district.getAsInt() + " of " + PlayerText.village(player, village.get().id())
                                + ". Priorities and members are shared by the city: the mayor of the bell district manages them. The warehouse, workshop "
                                + "and sawmill are chosen by the council of district mayors (your deputy votes for you): /aul village plan.");
                VillageElections.presence(level, village.get());
                return null;
            }
            tell(player, ChatFormatting.RED, "Вы не мэр деревни " + PlayerText.village(player, village.get().id()) + ": управлять ею нельзя. Мэра выбирают игроки и жители: /aul vote.",
                    "You are not the mayor of " + PlayerText.village(player, village.get().id()) + ": you cannot govern it. Players and residents elect the mayor: /aul vote.");
            return null;
        }
        // G10: мэр на сервере — отмечаем присутствие; после отсутствия полномочия возвращаются, и. о. больше не действует.
        VillageElections.presence(level, village.get());
        return new Office(player, session.get(), level, village.get());
    }

    private static void tell(ServerPlayer player, ChatFormatting color, String ru, String en) {
        player.sendSystemMessage(Component.literal(PlayerText.t(player, ru, en)).withStyle(color));
    }

    private static String name(Office office) { return PlayerText.village(office.player(), office.village().id()); }

    private static int status(CommandSourceStack source, ModBootstrap bootstrap) {
        var office = office(source, bootstrap, OfficePowers.Power.PRIORITIES);
        if (office == null) return 0;
        var player = office.player();
        tell(player, ChatFormatting.GOLD, "Вы мэр деревни " + name(office) + ". Полномочия на её территории:",
                "You are the mayor of " + name(office) + ". Your powers on its territory:");
        tell(player, ChatFormatting.WHITE, "• /aul mayor priority — приоритеты категорий; /aul mayor priority <категория> <" + PriorityTable.MIN + ".." + PriorityTable.MAX
                        + "> — задать; /aul mayor priority reset — сбросить",
                "• /aul mayor priority — category priorities; /aul mayor priority <category> <" + PriorityTable.MIN + ".." + PriorityTable.MAX
                        + "> — set; /aul mayor priority reset — reset");
        tell(player, ChatFormatting.WHITE, "• /aul mayor plan — последнее решение плана развития",
                "• /aul mayor plan — the latest development plan decision");
        tell(player, ChatFormatting.WHITE, "• /aul mayor members — члены и заявки; mode open|application — режим вступления; accept|reject <игрок> — заявка; exclude <игрок> — исключить",
                "• /aul mayor members — members and applications; mode open|application — admission mode; accept|reject <player> — an application; exclude <player> — expel");
        tell(player, ChatFormatting.WHITE, "• /aul mayor tax — формула налога, налог и долги членов; /aul mayor tax <" + net.aulcolonies.governance.Taxation.MIN_RATE + ".."
                        + net.aulcolonies.governance.Taxation.MAX_RATE + "> — ставка в % (множитель налога за "
                        + net.aulcolonies.governance.Taxation.PERIOD_DAYS + " дн.); /aul mayor tax reset — правило заместителя-жителя",
                "• /aul mayor tax — the tax formula, members' tax and debts; /aul mayor tax <" + net.aulcolonies.governance.Taxation.MIN_RATE + ".."
                        + net.aulcolonies.governance.Taxation.MAX_RATE + "> — the rate in % (multiplies the tax per "
                        + net.aulcolonies.governance.Taxation.PERIOD_DAYS + " days); /aul mayor tax reset — the resident deputy's rule");
        tell(player, ChatFormatting.GRAY, "Ваши приоритеты — как у оператора; поправки заместителя-жителя добавляются сверху.",
                "Your priorities work like an operator's; the resident deputy's adjustments are added on top.");
        tell(player, ChatFormatting.GRAY, "Если вас нет на сервере больше " + Election.ABSENCE_DAYS + " игровых дней, заместитель — и. о. мэра с вашими приоритетами; вернётесь — управляете снова.",
                "If you are away from the server for more than " + Election.ABSENCE_DAYS + " in-game days, the deputy is acting mayor with your priorities; come back to govern again.");
        return Command.SINGLE_SUCCESS;
    }

    private static int priorities(CommandSourceStack source, ModBootstrap bootstrap) {
        var office = office(source, bootstrap, OfficePowers.Power.PRIORITIES);
        if (office == null) return 0;
        var player = office.player();
        var table = office.session().priorities().table(office.village().id());
        tell(player, ChatFormatting.GOLD, "Приоритеты деревни " + name(office) + " (" + PriorityTable.MIN + ".." + PriorityTable.MAX + ", больше — раньше):",
                "Priorities of " + name(office) + " (" + PriorityTable.MIN + ".." + PriorityTable.MAX + ", higher goes first):");
        for (var kind : NeedKind.values()) {
            int value = table.priority(kind);
            int fallback = PriorityTable.DEFAULTS.priority(kind);
            tell(player, ChatFormatting.WHITE, VillagePriorityCommand.id(kind) + " = " + value + (value == fallback ? " (по умолчанию)" : " (по умолчанию " + fallback + ")"),
                    VillagePriorityCommand.id(kind) + " = " + value + (value == fallback ? " (default)" : " (default " + fallback + ")"));
        }
        bootstrap.economy(source.getServer()).flatMap(economy -> economy.governance().report(office.village().id())).ifPresent(report -> {
            var adjustments = report.decision().adjustments();
            if (adjustments.isEmpty()) return;
            var text = adjustments.entrySet().stream().map(entry -> entry.getKey().name().toLowerCase(Locale.ROOT) + " "
                    + (entry.getValue() > 0 ? "+" : "") + entry.getValue()).collect(Collectors.joining(", "));
            tell(player, ChatFormatting.GRAY, "Поправки заместителя на сегодня (сверху ваших значений): " + text,
                    "The deputy's adjustments for today (on top of your values): " + text);
        });
        return Command.SINGLE_SUCCESS;
    }

    private static int set(CommandSourceStack source, ModBootstrap bootstrap, NeedKind kind, int value) {
        var office = office(source, bootstrap, OfficePowers.Power.PRIORITIES);
        if (office == null) return 0;
        var player = office.player();
        var id = office.village().id();
        int before = office.session().priorities().table(id).priority(kind);
        if (!office.session().priorities().set(id, kind, value)) {
            tell(player, ChatFormatting.YELLOW, "Приоритет " + VillagePriorityCommand.id(kind) + " деревни " + name(office) + " уже " + value + "; без изменений.",
                    "The " + VillagePriorityCommand.id(kind) + " priority of " + name(office) + " is already " + value + "; no change.");
            return Command.SINGLE_SUCCESS;
        }
        ModConstants.LOGGER.info("[AUL Colonies] Mayor {} set priority {} of village {}: {} -> {}", player.getUUID(), kind, id.value(), before, value);
        tell(player, ChatFormatting.GREEN, "Приоритет " + VillagePriorityCommand.id(kind) + " деревни " + name(office) + ": " + before + " -> " + value + ".",
                "The " + VillagePriorityCommand.id(kind) + " priority of " + name(office) + ": " + before + " -> " + value + ".");
        return Command.SINGLE_SUCCESS;
    }

    private static int reset(CommandSourceStack source, ModBootstrap bootstrap) {
        var office = office(source, bootstrap, OfficePowers.Power.PRIORITIES);
        if (office == null) return 0;
        var player = office.player();
        var id = office.village().id();
        if (!office.session().priorities().reset(id)) {
            tell(player, ChatFormatting.YELLOW, "У деревни " + name(office) + " приоритеты по умолчанию; без изменений.",
                    name(office) + " already uses the default priorities; no change.");
            return Command.SINGLE_SUCCESS;
        }
        ModConstants.LOGGER.info("[AUL Colonies] Mayor {} reset priorities of village {}", player.getUUID(), id.value());
        tell(player, ChatFormatting.GREEN, "Приоритеты деревни " + name(office) + " сброшены к значениям по умолчанию.",
                "The priorities of " + name(office) + " were reset to the defaults.");
        return Command.SINGLE_SUCCESS;
    }

    private static int plan(CommandSourceStack source, ModBootstrap bootstrap) {
        var office = office(source, bootstrap, OfficePowers.Power.PLAN);
        if (office == null) return 0;
        var player = office.player();
        var development = bootstrap.development(source.getServer());
        if (development.isEmpty()) {
            tell(player, ChatFormatting.RED, "AUL Colonies: серверная сессия ещё не запущена.", "AUL Colonies: the server session has not started yet.");
            return 0;
        }
        var plan = development.get().plan(office.village().id());
        if (plan.isEmpty()) {
            tell(player, ChatFormatting.YELLOW, "План деревни " + name(office) + " ещё не вычислялся; проверка раз в " + VillageDevelopment.INTERVAL_TICKS + " тиков.",
                    "The plan of " + name(office) + " has not been computed yet; it is checked every " + VillageDevelopment.INTERVAL_TICKS + " ticks.");
            return Command.SINGLE_SUCCESS;
        }
        var input = plan.get().input();
        boolean ru = PlayerText.russian(player);
        String counts = input.territoryLoaded()
                ? (ru ? "жителей " + input.residents() + ", кроватей " + input.beds() + ", свободных " + input.freeBeds() + " (нужно не меньше " + input.spareBeds() + ")"
                : "residents " + input.residents() + ", beds " + input.beds() + ", free " + input.freeBeds() + " (at least " + input.spareBeds() + " wanted)")
                : (ru ? "территория загружена не полностью" : "the territory is not fully loaded");
        String detail = ru && !plan.get().detail().isEmpty() ? " | " + plan.get().detail() : "";
        tell(player, ChatFormatting.GOLD, "План деревни " + name(office) + ": жильё — " + label(plan.get().decision(), true) + " | " + counts + detail,
                "Plan of " + name(office) + ": housing — " + label(plan.get().decision(), false) + " | " + counts);
        return Command.SINGLE_SUCCESS;
    }

    private static String label(HousingRule.Decision decision, boolean ru) {
        return switch (decision) {
            case BUILD -> ru ? "строить дом" : "build a house";
            case SITE_OPEN -> ru ? "ждать: стройка уже идёт" : "wait: a build is already under way";
            case NO_BUILDER -> ru ? "ждать: нет жителя-строителя" : "wait: no resident builder";
            case UNLOADED -> ru ? "ждать: территория не загружена" : "wait: the territory is not loaded";
            case ENOUGH_BEDS -> ru ? "кроватей хватает" : "enough beds";
        };
    }
}
