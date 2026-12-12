package net.aulcolonies.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.integration.fabric.CitizenController;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageElections;
import net.aulcolonies.integration.fabric.VillageMembers;
import net.aulcolonies.integration.fabric.WarehouseStock;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.npc.villager.Villager;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;

import java.util.Comparator;
import java.util.Map;
import java.util.UUID;

public final class AulCommands {
    private static final int PAGE_SIZE = 10;
    /** {@code /aul citizen role <жители> auto}: снять закрепление, роль снова выбирает планировщик. */
    private static final String AUTO_ROLE = "auto";
    private AulCommands() {}

    /** Узел только для операторов уровня 2 (ветвь {@code /aul village} открыта игрокам ради join, leave и order). */
    private static LiteralArgumentBuilder<CommandSourceStack> gamemaster(LiteralArgumentBuilder<CommandSourceStack> node) {
        return node.requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER));
    }

    private static int order(CommandSourceStack source, ModBootstrap bootstrap, VillageMembers.OrderAction action)
            throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        return VillageMembers.order(source.getPlayerOrException(), bootstrap, action);
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, ModBootstrap bootstrap) {
        dispatcher.register(Commands.literal("aul")
                .executes(context -> help(context.getSource()))
                .then(Commands.literal("help").executes(context -> help(context.getSource())))
                .then(Commands.literal("version").executes(context -> {
                    context.getSource().sendSuccess(() -> Component.literal("AUL Colonies " + bootstrap.version()
                            + " | Minecraft " + bootstrap.minecraftVersion()), false);
                    return Command.SINGLE_SUCCESS;
                }))
                .then(Commands.literal("status")
                        .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_MODERATOR))
                        .executes(context -> status(context.getSource(), bootstrap)))
                .then(Commands.literal("villages")
                        .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_MODERATOR))
                        .executes(context -> villages(context.getSource(), bootstrap, 1))
                        .then(Commands.argument("page", IntegerArgumentType.integer(1))
                                .executes(context -> villages(context.getSource(), bootstrap,
                                        IntegerArgumentType.getInteger(context, "page"))))
                        .then(Commands.literal("here")
                                .executes(context -> villageHere(context.getSource(), bootstrap))))
                .then(Commands.literal("warehouses")
                        .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_MODERATOR))
                        .executes(context -> warehouses(context.getSource(), bootstrap, 1))
                        .then(Commands.argument("page", IntegerArgumentType.integer(1))
                                .executes(context -> warehouses(context.getSource(), bootstrap, IntegerArgumentType.getInteger(context, "page"))))
                        .then(Commands.literal("detail").then(Commands.argument("id", StringArgumentType.word())
                                .executes(context -> warehouseDetail(context.getSource(), bootstrap, StringArgumentType.getString(context, "id")))))
                        .then(Commands.literal("stock").then(Commands.argument("village", UuidArgument.uuid())
                                .executes(context -> warehouseStock(context.getSource(), bootstrap, UuidArgument.getUuid(context, "village"), 1))
                                .then(Commands.argument("page", IntegerArgumentType.integer(1))
                                        .executes(context -> warehouseStock(context.getSource(), bootstrap,
                                                UuidArgument.getUuid(context, "village"), IntegerArgumentType.getInteger(context, "page"))))))
                        .then(Commands.literal("containers")
                                .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER))
                                .then(Commands.literal("add").then(Commands.argument("village", UuidArgument.uuid())
                                        .then(Commands.argument("pos", BlockPosArgument.blockPos())
                                                .executes(context -> addContainer(context.getSource(), bootstrap, UuidArgument.getUuid(context, "village"),
                                                        BlockPosArgument.getBlockPos(context, "pos"))))))
                                .then(Commands.literal("remove").then(Commands.argument("pos", BlockPosArgument.blockPos())
                                        .executes(context -> removeContainer(context.getSource(), bootstrap, BlockPosArgument.getBlockPos(context, "pos")))))
                                .then(Commands.literal("list").then(Commands.argument("village", UuidArgument.uuid())
                                        .executes(context -> listContainers(context.getSource(), bootstrap, UuidArgument.getUuid(context, "village"), 1))
                                        .then(Commands.argument("page", IntegerArgumentType.integer(1))
                                                .executes(context -> listContainers(context.getSource(), bootstrap,
                                                        UuidArgument.getUuid(context, "village"), IntegerArgumentType.getInteger(context, "page"))))))))
                .then(Commands.literal("village")
                        .then(gamemaster(Commands.literal("needs").executes(context -> villageNeeds(context.getSource(), bootstrap))))
                        .then(gamemaster(VillagePriorityCommand.node(bootstrap)))
                        .then(gamemaster(VillageStatsCommand.node(bootstrap)))
                        .then(gamemaster(VillagePlotCommand.node(bootstrap)))
                        .then(gamemaster(VillagePlanCommand.node(bootstrap)))
                        .then(gamemaster(VillageRequestsCommand.node(bootstrap)))
                        .then(gamemaster(VillageMayorCommand.node(bootstrap)))
                        .then(gamemaster(MembersCommand.node("/aul village members", true, (source, id) -> members(source, bootstrap, id))))
                        .then(gamemaster(TaxCommand.node("/aul village tax", true, (source, id) -> members(source, bootstrap, id))))
                        .then(gamemaster(VillageDistrictsCommand.node(bootstrap)))
                        .then(gamemaster(StateCommand.operator(bootstrap)))
                        // Членство и заказ игрока (G2) — без прав оператора.
                        .then(Commands.literal("join").executes(context -> VillageMembers.join(context.getSource().getPlayerOrException(), bootstrap)))
                        .then(Commands.literal("leave").executes(context -> VillageMembers.leave(context.getSource().getPlayerOrException(), bootstrap)))
                        .then(Commands.literal("order")
                                .executes(context -> order(context.getSource(), bootstrap, VillageMembers.OrderAction.STATUS))
                                .then(Commands.literal("take").executes(context -> order(context.getSource(), bootstrap, VillageMembers.OrderAction.TAKE)))
                                .then(Commands.literal("deliver").executes(context -> order(context.getSource(), bootstrap, VillageMembers.OrderAction.DELIVER)))
                                .then(Commands.literal("drop").executes(context -> order(context.getSource(), bootstrap, VillageMembers.OrderAction.DROP))))
                        // Кредит ресурсами (P13) — без прав оператора.
                        .then(net.aulcolonies.integration.fabric.VillageCredit.node(bootstrap)))
                .then(Commands.literal("vote")
                        .executes(context -> VillageElections.vote(context.getSource().getPlayerOrException(), bootstrap, null))
                        .then(Commands.argument("candidate", StringArgumentType.greedyString())
                                .suggests((context, builder) -> SharedSuggestionProvider.suggest(
                                        VillageElections.names(context.getSource().getPlayerOrException(), bootstrap), builder))
                                .executes(context -> VillageElections.vote(context.getSource().getPlayerOrException(), bootstrap,
                                        StringArgumentType.getString(context, "candidate")))))
                .then(Commands.literal("candidate")
                        .executes(context -> VillageElections.candidate(context.getSource().getPlayerOrException(), bootstrap)))
                .then(MayorCommand.node(bootstrap))
                // Государство и раис (G15) — без прав оператора.
                .then(StateCommand.node(bootstrap))
                // Фракции (G16) — без прав оператора.
                .then(StateCommand.faction(bootstrap))
                .then(BuildCommands.node(bootstrap))
                .then(BlueprintCommands.node())
                .then(net.aulcolonies.integration.fabric.PlayerHousing.node(bootstrap))
                .then(Commands.literal("debug").requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER))
                        .then(Commands.literal("perf").executes(context -> perf(context.getSource(), bootstrap))))
                .then(Commands.literal("citizen")
                        .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER))
                        .then(Commands.literal("role").then(Commands.argument("targets", EntityArgument.entities())
                                .then(Commands.argument("role", StringArgumentType.word())
                                        .suggests((context, builder) -> SharedSuggestionProvider.suggest(java.util.stream.Stream.concat(
                                                java.util.Arrays.stream(Profession.values()).map(Profession::id), java.util.stream.Stream.of(AUTO_ROLE)), builder))
                                        .executes(context -> setRole(context.getSource(), EntityArgument.getEntities(context, "targets"),
                                                StringArgumentType.getString(context, "role"))))))));
    }

    /**
     * Роль из команды закрепляется: планировщик рабочей силы её не меняет. {@code auto} снимает закрепление, не меняя
     * роль: дальше роль выбирает планировщик (оставит её, если она нужна поселению).
     */
    private static int setRole(CommandSourceStack source, java.util.Collection<? extends net.minecraft.world.entity.Entity> targets, String id) {
        boolean auto = AUTO_ROLE.equals(id);
        var role = auto ? java.util.Optional.<Profession>empty() : Profession.byId(id);
        if (!auto && role.isEmpty()) { source.sendFailure(Component.literal("AUL Colonies: неизвестная роль " + id)); return 0; }
        int changed = 0;
        for (var entity : targets) {
            if (!(entity instanceof Villager villager) || villager.isBaby()) continue;
            if (!auto) CitizenRoles.set(villager, role.get());
            CitizenRoles.setPinned(villager, !auto);
            CitizenController.updateDisplay((net.minecraft.server.level.ServerLevel) villager.level(), villager);
            changed++;
        }
        int count = changed;
        if (count == 0) { source.sendFailure(Component.literal("AUL Colonies: среди целей нет взрослых жителей.")); return 0; }
        source.sendSuccess(() -> Component.literal(auto ? "AUL Colonies: роль жителей (" + count + ") снова выбирает планировщик рабочей силы."
                : "AUL Colonies: роль " + id + " назначена и закреплена жителям: " + count), true);
        return count;
    }

    /** Деревня для {@code /aul village members} (G11): по UUID или та, где стоит источник (иначе ближайшая). */
    private static MembersCommand.Target members(CommandSourceStack source, ModBootstrap bootstrap, UUID id) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена."));
            return null;
        }
        var village = id == null ? VillagePlotCommand.locate(source, session.get()) : session.get().villages().find(new VillageId(id));
        if (village.isEmpty()) {
            source.sendFailure(Component.literal(id == null ? "AUL Colonies: в этом измерении нет зарегистрированных поселений."
                    : "AUL Colonies: неизвестное поселение."));
            return null;
        }
        var level = source.getServer().getLevel(ResourceKey.create(Registries.DIMENSION, Identifier.parse(village.get().center().dimension())));
        if (level == null) {
            source.sendFailure(Component.literal("AUL Colonies: измерение поселения недоступно."));
            return null;
        }
        var player = java.util.Optional.ofNullable(source.getPlayer()).map(value -> value.getUUID());
        return new MembersCommand.Target(session.get(), level, village.get(), player,
                "Operator " + player.map(UUID::toString).orElse(source.getTextName()));
    }

    private static int help(CommandSourceStack source) {
        source.sendSuccess(() -> Component.literal("AUL Colonies: /aul help, /aul version; "
                + "/aul status, /aul villages [страница|here], /aul warehouses [страница|detail UUID|stock UUID_поселения [страница]], "
                + "/aul village priority [категория 0..1000|reset] [UUID], /aul village stats [дней] [UUID], "
                + "/aul warehouses containers add UUID_поселения <x y z>|remove <x y z>|list UUID_поселения [страница], "
                + "/aul village needs, /aul village requests [UUID], /aul village mayor [UUID], /aul village districts [UUID], /aul village state [UUID|ally UUID UUID], /aul village members [mode open|application|accept|reject|exclude <игрок>] [UUID], /aul village tax [ставка|reset] [UUID], /aul village plot [чертёж], /aul citizen role <жители> <роль|auto>, /aul blueprint list|import <структура> [чертёж] — для операторов. Игрокам: Shift+ПКМ по колоколу — сводка, Shift+ПКМ пустой рукой по сундуку склада — прилавок, /aul village join|leave — членство в деревне, /aul village order [take|deliver|drop] — заказ работы для своей деревни со сдачей на её склад, /aul village credit [take <предмет> <число>|repay] — кредит ресурсами со склада для членов деревни, /aul vote [имя] и /aul candidate — выборы мэра (для членов деревни), /aul mayor [priority|plan|members|tax] — полномочия избранного игрока-мэра на территории своей деревни (members — режим вступления, заявки и исключение; tax — ставка налога членов), /aul house buy|info — дом и счёт. /aul state [vote|ally <деревня>] — государство деревни, голос мэра-игрока за раиса и союз от главы-игрока. /aul faction [name [имя]] — фракция деревни, её цвет и имя (переименовывает раис-игрок или мэр-игрок одиночной деревни). /aul faction relations — отношения фракций (союз, мир, напряжённость, вражда) с оценкой и объяснением; /aul faction ally|peace|hostile <деревня> — дипломатия главы-игрока. Авторы: proxima812 и const_proxima."), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int villages(CommandSourceStack source, ModBootstrap bootstrap, int page) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена."));
            return 0;
        }
        if (!session.orElseThrow().villages().writable()) {
            source.sendFailure(Component.literal("AUL Colonies: реестр недоступен — защитный режим сохранений; см. /aul status."));
            return 0;
        }
        var entries = session.orElseThrow().villages().villages().stream()
                .sorted(Comparator.comparing((Village village) -> village.center().dimension())
                        .thenComparingInt(village -> village.center().x())
                        .thenComparingInt(village -> village.center().z())
                        .thenComparing(village -> village.id().value())).toList();
        int pages = Math.max(1, (entries.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        if (page > pages) {
            source.sendFailure(Component.literal("AUL Colonies: нет страницы " + page + "; всего страниц: " + pages));
            return 0;
        }
        source.sendSuccess(() -> Component.literal("AUL Colonies: поселений: " + entries.size()
                + " | страница " + page + "/" + pages
                + " | сохранение=" + (session.orElseThrow().persistenceAvailable() ? "ready" : "protected")
                + " | обнаружение=" + (session.orElseThrow().discovery().enabled() ? "enabled" : "disabled")), false);
        int start = (page - 1) * PAGE_SIZE;
        for (var village : entries.subList(start, Math.min(start + PAGE_SIZE, entries.size()))) {
            source.sendSuccess(() -> describeVillage(village), false);
        }
        return Command.SINGLE_SUCCESS;
    }

    private static int villageHere(CommandSourceStack source, ModBootstrap bootstrap) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена."));
            return 0;
        }
        if (!session.orElseThrow().villages().writable()) {
            source.sendFailure(Component.literal("AUL Colonies: реестр недоступен — защитный режим сохранений; см. /aul status."));
            return 0;
        }
        var position = source.getPosition();
        var point = new VillageLocation(source.getLevel().dimension().identifier().toString(),
                Mth.floor(position.x), Mth.floor(position.y), Mth.floor(position.z));
        var village = session.orElseThrow().villages().findContaining(point);
        source.sendSuccess(() -> village.map(AulCommands::describeVillage)
                .orElseGet(() -> Component.literal("AUL Colonies: в этой точке нет зарегистрированного поселения; "
                        + "обнаружение=" + (session.orElseThrow().discovery().enabled() ? "enabled" : "disabled"))), false);
        return Command.SINGLE_SUCCESS;
    }

    /** {@code /aul debug perf}: время подсистем мода в тике за последнее окно и текущее. */
    private static int perf(CommandSourceStack source, ModBootstrap bootstrap) {
        var metrics = bootstrap.metrics(source.getServer());
        if (metrics.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена."));
            return 0;
        }
        var last = metrics.get().last();
        var stats = last.isEmpty() ? metrics.get().current() : last;
        double total = stats.values().stream().mapToDouble(net.aulcolonies.core.PerfMetrics.Stat::averageMillis).sum();
        source.sendSuccess(() -> Component.literal(String.format(java.util.Locale.ROOT, "AUL Colonies: %s окно (%d тиков), в среднем %.3f мс/тик",
                last.isEmpty() ? "текущее" : "последнее", net.aulcolonies.core.PerfMetrics.WINDOW, total)), false);
        stats.forEach((name, stat) -> source.sendSuccess(() -> Component.literal(String.format(java.util.Locale.ROOT,
                "  %s: %.3f мс/тик, максимум %.3f мс", name, stat.averageMillis(), stat.maxMillis())), false));
        return Command.SINGLE_SUCCESS;
    }

    private static Component describeVillage(Village village) {
        var center = village.center();
        return Component.literal(village.id().value() + " | " + center.dimension()
                + " | " + center.x() + " " + center.y() + " " + center.z()
                + " | радиус=" + village.radius() + " | " + village.state()
                + " | жителей: " + village.citizens().size()
                + " | «" + net.aulcolonies.village.VillageNames.village(village.id()) + "»");
    }

    private static int status(CommandSourceStack source, ModBootstrap bootstrap) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена."));
            return 0;
        }
        var active = session.orElseThrow();
        source.sendSuccess(() -> Component.literal("AUL Colonies " + bootstrap.version()
                + " | Foundation | enabled=" + active.config().general().enabled()
                + " | поселений: " + (active.villages().writable() ? active.villages().villages().size() : "недоступно")
                + " | сохранение=" + (active.persistenceAvailable() ? "ready" : "protected")
                + (active.persistenceAvailable() ? "" : " (" + active.diagnostic() + ")")
                + " | обнаружение=" + (active.discovery().enabled() ? "enabled" : "disabled")
                + " | очередь чанков=" + active.discovery().queuedChunks()
                + " | пропуски/рестарты=" + active.discovery().rejectedChunks() + "/" + active.discovery().scanRestarts()
                + "/" + active.discovery().rejectedCandidates()
                + " | планов складов=" + (active.warehouses().writable() ? active.warehouses().plans().size() : "недоступно")
                + " | доп. контейнеров=" + (active.warehouses().writable() ? active.warehouses().containers().containers().size() : "недоступно")
                + " | очередь журнала=" + active.warehouseMonitor().queuedChunks()
                + " | пропуски/рестарты журнала=" + active.warehouseMonitor().rejectedChunks() + "/" + active.warehouseMonitor().scanRestarts()
                + " | отказов импорта планов=" + active.warehouseMonitor().rejectedPlans()
                + " | роли/теги жителей=" + (active.citizens().enabled() ? "enabled" : "disabled")
                + " | лесорубов в работе=" + active.citizens().workers()
                + " | остатки: /aul warehouses stock UUID_поселения | строительство: /aul build status."), false);
        return Command.SINGLE_SUCCESS;
    }

    private static net.aulcolonies.core.ServerSession warehouseSession(CommandSourceStack source, ModBootstrap bootstrap) {
        var session = bootstrap.session(source.getServer());
        if (session.isEmpty()) { source.sendFailure(Component.literal("AUL Colonies: серверная сессия ещё не запущена.")); return null; }
        if (!session.orElseThrow().warehouses().writable()) {
            source.sendFailure(Component.literal("AUL Colonies: журнал складов недоступен — защитный режим сохранений; см. /aul status.")); return null;
        }
        return session.orElseThrow();
    }
    private static int warehouses(CommandSourceStack source, ModBootstrap bootstrap, int page) {
        var session = warehouseSession(source, bootstrap);
        if (session == null) return 0;
        var plans = session.warehouses().plans().stream().sorted(Comparator.comparing(net.aulcolonies.warehouse.WarehousePlan::dimension)
                .thenComparingInt(net.aulcolonies.warehouse.WarehousePlan::startChunkX)
                .thenComparingInt(net.aulcolonies.warehouse.WarehousePlan::startChunkZ)
                .thenComparing(net.aulcolonies.warehouse.WarehousePlan::id)).toList();
        int pages = Math.max(1, (plans.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        if (page > pages) { source.sendFailure(Component.literal("AUL Colonies: нет страницы " + page + "; всего страниц: " + pages)); return 0; }
        source.sendSuccess(() -> Component.literal("AUL Colonies: планов складов: " + plans.size() + " | страница " + page + "/" + pages
                + " | новая генерация=" + (session.config().general().enabled() && session.config().worldGeneration().glassWarehouses())), false);
        for (var plan : plans.subList((page - 1) * PAGE_SIZE, Math.min(page * PAGE_SIZE, plans.size()))) {
            source.sendSuccess(() -> Component.literal(plan.id() + " | " + plan.dimension() + " | chunk=" + plan.startChunkX() + "," + plan.startChunkZ()
                    + " | " + session.warehouseMonitor().status(source.getServer(), plan)), false);
        }
        return Command.SINGLE_SUCCESS;
    }
    private static int warehouseDetail(CommandSourceStack source, ModBootstrap bootstrap, String value) {
        var session = warehouseSession(source, bootstrap);
        if (session == null) return 0;
        UUID id;
        try { id = UUID.fromString(value); }
        catch (IllegalArgumentException e) { source.sendFailure(Component.literal("AUL Colonies: неверный UUID плана.")); return 0; }
        var found = session.warehouses().find(id);
        if (found.isEmpty()) { source.sendFailure(Component.literal("AUL Colonies: неизвестный план складов.")); return 0; }
        var plan = found.orElseThrow();
        source.sendSuccess(() -> Component.literal(plan.id() + " | " + plan.structure() + " | " + plan.dimension()
                + " | " + session.warehouseMonitor().status(source.getServer(), plan) + " | алгоритм=" + plan.algorithmVersion()
                + " | поселение=" + plan.villageId().map(UUID::toString).orElse("ещё не связано")
                + " | причина плана=" + plan.layout().reason() + " | candidates/heights/columns=" + plan.layout().candidates()
                + "/" + plan.layout().heightQueries() + "/" + plan.layout().columnQueries()), false);
        for (var site : plan.layout().sites()) source.sendSuccess(() -> Component.literal("Склад " + site.slot() + " | "
                + site.x() + " " + site.floorY() + " " + site.z() + " | поворот=" + site.turns()
                + " | " + session.warehouseMonitor().slotStatus(source.getServer(), plan, site.slot())
                + " | последняя сохранённая проверка=" + plan.inspections().get(site.slot())), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int warehouseStock(CommandSourceStack source, ModBootstrap bootstrap, UUID id, int page) {
        var session = warehouseSession(source, bootstrap);
        if (session == null) return 0;
        var found = session.villages().find(new VillageId(id));
        if (found.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: неизвестное поселение."));
            return 0;
        }
        var village = found.orElseThrow();
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, Identifier.parse(village.center().dimension()));
        var level = source.getServer().getLevel(key);
        if (level == null) {
            source.sendFailure(Component.literal("AUL Colonies: измерение поселения недоступно."));
            return 0;
        }
        var stock = WarehouseStock.read(level, village, session.warehouses());
        var entries = stock.items().entrySet().stream().sorted(Map.Entry.comparingByKey()).toList();
        int pages = Math.max(1, (entries.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        if (page > pages) {
            source.sendFailure(Component.literal("AUL Colonies: нет страницы " + page + ", всего " + pages + "."));
            return 0;
        }
        source.sendSuccess(() -> Component.literal("AUL Colonies: остатки " + id
                + " | контейнеров доступно=" + stock.available() + " | выгружено=" + stock.unloaded()
                + " | недоступно=" + stock.unavailable() + " | свободно ячеек в доступных="
                + stock.capacity().empty() + "/" + stock.capacity().total()
                + (stock.capacity().low() ? " (меньше 20%)" : "") + " | страница " + page + "/" + pages), false);
        for (var entry : entries.subList((page - 1) * PAGE_SIZE, Math.min(page * PAGE_SIZE, entries.size()))) {
            source.sendSuccess(() -> Component.literal(entry.getKey() + " = " + entry.getValue()), false);
        }
        return Command.SINGLE_SUCCESS;
    }

    private static final int MAX_RESERVATION_LINES = 20;

    /** Потребности и резервы поселения, содержащего источник, иначе ближайшего в его измерении. */
    private static int villageNeeds(CommandSourceStack source, ModBootstrap bootstrap) {
        var session = warehouseSession(source, bootstrap);
        if (session == null) return 0;
        var economy = bootstrap.economy(source.getServer());
        if (economy.isEmpty() || !session.villages().writable()) {
            source.sendFailure(Component.literal("AUL Colonies: учёт потребностей недоступен; см. /aul status."));
            return 0;
        }
        var dimension = source.getLevel().dimension().identifier().toString();
        var position = source.getPosition();
        var point = new VillageLocation(dimension, Mth.floor(position.x), Mth.floor(position.y), Mth.floor(position.z));
        var found = session.villages().findContaining(point).or(() -> session.villages().villages().stream()
                .filter(village -> village.center().dimension().equals(dimension))
                .min(Comparator.comparingLong((Village village) -> distanceSquared(village.center(), point))
                        .thenComparing(village -> village.id().value())));
        if (found.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: в этом измерении нет зарегистрированных поселений."));
            return 0;
        }
        var report = economy.orElseThrow().evaluate(source.getLevel(), found.orElseThrow(), session.warehouses(),
                session.priorities().table(found.orElseThrow().id()));
        String storage = economy.orElseThrow().persistent() ? "резервы задач в файле мира" : "только память сессии";
        var stock = report.stock();
        var reservations = report.ledger().reservations();
        source.sendSuccess(() -> Component.literal("AUL Colonies: потребности " + report.village().id().value()
                + " | жителей=" + report.population() + (report.residentsLoaded() ? "" : " (центр выгружен, последнее значение)")
                + " | пар доступно=" + stock.available() + " | выгружено=" + stock.unloaded() + " | недоступно=" + stock.unavailable()
                + " | резервов=" + reservations.size() + " | хранение резервов: " + storage), false);
        reportLoadCheck(source, economy.orElseThrow().loadCheck(report.village().id()), stock);
        for (var status : report.plan().needs()) {
            var need = status.need();
            source.sendSuccess(() -> Component.literal(need.kind() + " " + need.id() + " [приоритет " + need.priority() + "] ("
                    + need.filter().label() + "): нужно " + need.count() + ", на складе " + status.inStock()
                    + ", не хватает " + status.missing()), false);
        }
        source.sendSuccess(() -> Component.literal("нормы еды и брёвен — цели производства, а не резервы: запас ниже нормы даёт заказы"
                + " (/aul village requests), задачи берут его свободно"), false);
        if (report.plan().needs().stream().noneMatch(status -> status.need().kind() == net.aulcolonies.economy.NeedKind.CONSTRUCTION)) {
            source.sendSuccess(() -> Component.literal("CONSTRUCTION: нехватки материалов для строек нет"), false);
        }
        for (var trim : report.plan().trims()) {
            source.sendSuccess(() -> Component.literal("сверка: " + trim.before().owner() + " " + trim.before().itemId()
                    + " " + trim.before().count() + " -> " + trim.after()), false);
        }
        for (var reservation : reservations.subList(0, Math.min(MAX_RESERVATION_LINES, reservations.size()))) {
            source.sendSuccess(() -> Component.literal("резерв #" + reservation.id() + " " + reservation.owner() + " "
                    + reservation.itemId() + " = " + reservation.count()), false);
        }
        if (reservations.size() > MAX_RESERVATION_LINES) {
            source.sendSuccess(() -> Component.literal("... ещё резервов: " + (reservations.size() - MAX_RESERVATION_LINES)), false);
        }
        return Command.SINGLE_SUCCESS;
    }

    /** Сверка резервов, восстановленных из файла: ожидание складов или итог с изменениями. */
    private static void reportLoadCheck(CommandSourceStack source, java.util.Optional<net.aulcolonies.integration.fabric.VillageEconomy.LoadCheck> check,
                                        WarehouseStock.Snapshot stock) {
        if (check.isEmpty()) return;
        if (check.get().pending()) {
            source.sendSuccess(() -> Component.literal("сверка после загрузки: ожидает загрузки складов (выгружено=" + stock.unloaded()
                    + "), резервы не урезаются"), false);
            return;
        }
        if (check.get().trims().isEmpty()) source.sendSuccess(() -> Component.literal("сверка после загрузки: расхождений нет"), false);
        for (var trim : check.get().trims()) {
            source.sendSuccess(() -> Component.literal("сверка после загрузки: " + trim.before().owner() + " " + trim.before().itemId()
                    + " " + trim.before().count() + " -> " + trim.after()), false);
        }
    }

    private static long distanceSquared(VillageLocation center, VillageLocation point) {
        long dx = (long) center.x() - point.x();
        long dz = (long) center.z() - point.z();
        // Разности до 2^32 по модулю: квадрат до 2^64 переполнил бы long, поэтому насыщаем.
        if (Math.abs(dx) > 2_000_000_000L || Math.abs(dz) > 2_000_000_000L) return Long.MAX_VALUE;
        return dx * dx + dz * dz;
    }

    private static net.minecraft.server.level.ServerLevel villageLevel(CommandSourceStack source, Village village) {
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, Identifier.parse(village.center().dimension()));
        return source.getServer().getLevel(key);
    }

    private static int addContainer(CommandSourceStack source, ModBootstrap bootstrap, UUID id, BlockPos pos) {
        var session = warehouseSession(source, bootstrap);
        if (session == null) return 0;
        var found = session.villages().find(new VillageId(id));
        if (found.isEmpty()) { source.sendFailure(Component.literal("AUL Colonies: неизвестное поселение.")); return 0; }
        var result = SettlementContainers.register(source.getLevel(), found.orElseThrow(), session.warehouses(), pos);
        var where = pos.getX() + " " + pos.getY() + " " + pos.getZ();
        String failure = switch (result.outcome()) {
            case FOREIGN_OWNER -> "сундук уже закреплён за поселением " + result.owner().map(UUID::toString).orElse("?");
            case LIMIT -> "достигнут предел контейнеров (" + net.aulcolonies.warehouse.ContainerRegistry.MAX_PER_VILLAGE + " на поселение)";
            case PROTECTED -> "журнал складов в защитном режиме";
            case WRONG_DIMENSION -> "выполните команду в измерении поселения " + found.orElseThrow().center().dimension();
            case UNLOADED -> "чанк сундука не загружен";
            case NOT_CHEST -> "в точке нет обычного сундука";
            case LOOT_TABLE -> "сундук с неоткрытой таблицей добычи";
            case OUTSIDE_TERRITORY -> "сундук вне территории поселения (радиус " + found.orElseThrow().radius() + ")";
            case GENERATED_WAREHOUSE -> "сундук входит в стеклянный склад; такие пары учитываются автоматически";
            default -> null;
        };
        if (failure != null) { source.sendFailure(Component.literal("AUL Colonies: " + where + " — " + failure + ".")); return 0; }
        var container = result.container().orElseThrow();
        String verb = switch (result.outcome()) {
            case ADDED -> "зарегистрирован";
            case REPLACED -> "перерегистрирован";
            default -> "уже зарегистрирован";
        };
        source.sendSuccess(() -> Component.literal("AUL Colonies: " + (container.blocks().size() == 2 ? "двойной" : "одиночный")
                + " сундук " + where + " " + verb + " за поселением " + id), result.outcome() != SettlementContainers.Outcome.UNCHANGED);
        return Command.SINGLE_SUCCESS;
    }

    private static int removeContainer(CommandSourceStack source, ModBootstrap bootstrap, BlockPos pos) {
        var session = warehouseSession(source, bootstrap);
        if (session == null) return 0;
        var removed = SettlementContainers.unregister(source.getLevel(), session.warehouses(), pos);
        if (removed.isEmpty()) {
            source.sendFailure(Component.literal("AUL Colonies: в точке " + pos.getX() + " " + pos.getY() + " " + pos.getZ()
                    + " нет зарегистрированного контейнера."));
            return 0;
        }
        source.sendSuccess(() -> Component.literal("AUL Colonies: контейнер снят с учёта поселения " + removed.orElseThrow().villageId()
                + "; блоков: " + removed.orElseThrow().blocks().size()), true);
        return Command.SINGLE_SUCCESS;
    }

    private static int listContainers(CommandSourceStack source, ModBootstrap bootstrap, UUID id, int page) {
        var session = warehouseSession(source, bootstrap);
        if (session == null) return 0;
        var found = session.villages().find(new VillageId(id));
        if (found.isEmpty()) { source.sendFailure(Component.literal("AUL Colonies: неизвестное поселение.")); return 0; }
        var level = villageLevel(source, found.orElseThrow());
        if (level == null) { source.sendFailure(Component.literal("AUL Colonies: измерение поселения недоступно.")); return 0; }
        var entries = SettlementContainers.list(level, found.orElseThrow(), session.warehouses());
        int pages = Math.max(1, (entries.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        if (page > pages) { source.sendFailure(Component.literal("AUL Colonies: нет страницы " + page + ", всего " + pages + ".")); return 0; }
        source.sendSuccess(() -> Component.literal("AUL Colonies: контейнеров поселения " + id + ": " + entries.size()
                + " | страница " + page + "/" + pages), false);
        for (var entry : entries.subList((page - 1) * PAGE_SIZE, Math.min(page * PAGE_SIZE, entries.size()))) {
            var blocks = entry.container().blocks().stream().map(block -> block.x() + " " + block.y() + " " + block.z())
                    .collect(java.util.stream.Collectors.joining(" + "));
            source.sendSuccess(() -> Component.literal(blocks + " | " + entry.status()), false);
        }
        return Command.SINGLE_SUCCESS;
    }
}
