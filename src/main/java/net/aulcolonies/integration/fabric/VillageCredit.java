package net.aulcolonies.integration.fabric;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.EconomyStatistics;
import net.aulcolonies.economy.MarketPlan;
import net.aulcolonies.economy.PlayerCredit;
import net.aulcolonies.governance.Membership;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Кредит члену деревни ресурсами (P13): {@code /aul village credit [take <предмет> <число>|repay]}. Правила — чистый
 * {@link PlayerCredit}.
 *
 * <p><b>Предметы физически.</b> {@code take} переносит простые стопки (без имени, чар и износа) из сундуков склада деревни не
 * дальше {@link VillageMembers#DELIVERY_RANGE} блоков от игрока в его инвентарь; брать можно только свободные излишки сверх
 * резервов и плана запросов (тот же расчёт, что у прилавка, {@link VillageMarket#surplus}), поэтому деревня не отдаёт
 * зарезервированное и нужное по нормам. {@code repay} кладёт в соседние сундуки склада долговые предметы из инвентаря, затем
 * закрывает остаток изумрудами — сначала со счёта (P8: резерв {@code account:<UUID>} снимается, изумруды остаются в
 * сундуке), потом из инвентаря. Перенос командой не проходит через окно сундука, поэтому не считается ни кражей, ни
 * подарком ({@link VillageReputation#transferred}).
 *
 * <p><b>Хранение без новой схемы сохранений.</b> Долги деревни ({@link PlayerCredit.Book}) — вложение {@link #TYPE} на чанке
 * центра рядом со списком членов; миры без вложения читаются как «долгов нет», повреждённый долг при чтении отбрасывается.
 * Проценты начисляются лениво при чтении.
 *
 * <p><b>Просрочка.</b> Раз в {@link #CHECK_TICKS} тиков (и при каждой команде) для деревень с загруженным центром: после срока
 * — {@link PlayerCredit#OVERDUE_REPUTATION} репутации, когда должник на сервере (один раз), и запрет нового кредита; после
 * второго срока — изъятие купленного дома (P8) в счёт долга, а без дома — исключение из деревни (как в G11).
 */
public final class VillageCredit {
    /** Источник суточной статистики склада для выдачи и возврата кредита. */
    public static final String STATISTICS_SOURCE = "credit";
    private static final int CHECK_TICKS = 1200;
    /** Сколько доступных излишков показать в {@code /aul village credit}. */
    private static final int SHOWN_OFFERS = 8;
    private static int ticks;

    private record RawLoan(UUID id, String name, java.util.Map<String, Long> items, long day, long periods, boolean warned, boolean collected) {}

    static final Codec<PlayerCredit.Loan> LOAN = RecordCodecBuilder.<RawLoan>create(instance -> instance.group(
                    UUIDUtil.CODEC.fieldOf("id").forGetter(RawLoan::id),
                    Codec.STRING.fieldOf("name").forGetter(RawLoan::name),
                    Codec.unboundedMap(Codec.STRING, Codec.LONG).fieldOf("items").forGetter(RawLoan::items),
                    Codec.LONG.fieldOf("day").forGetter(RawLoan::day),
                    Codec.LONG.optionalFieldOf("periods", 0L).forGetter(RawLoan::periods),
                    Codec.BOOL.optionalFieldOf("warned", false).forGetter(RawLoan::warned),
                    Codec.BOOL.optionalFieldOf("collected", false).forGetter(RawLoan::collected)).apply(instance, RawLoan::new))
            .comapFlatMap(raw -> safe(() -> new PlayerCredit.Loan(raw.id(), raw.name(), new TreeMap<>(raw.items()), raw.day(), raw.periods(),
                            raw.warned(), raw.collected())),
                    loan -> new RawLoan(loan.id(), loan.name(), loan.items(), loan.day(), loan.periods(), loan.warned(), loan.collected()));
    /** Повреждённый долг отбрасывается, остальные читаются; лишние сверх предела и повторы игрока отбрасываются. */
    static final Codec<PlayerCredit.Book> BOOK = Codec.list(Codec.either(LOAN, Codec.PASSTHROUGH)).xmap(list -> {
        var loans = new ArrayList<PlayerCredit.Loan>();
        var seen = new HashSet<UUID>();
        for (var entry : list) {
            entry.left().filter(loan -> seen.add(loan.id())).ifPresent(loans::add);
            if (loans.size() >= PlayerCredit.MAX_LOANS) break;
        }
        return new PlayerCredit.Book(loans);
    }, book -> book.loans().stream().map(com.mojang.datafixers.util.Either::<PlayerCredit.Loan, com.mojang.serialization.Dynamic<?>>left).toList());

    /** Долги деревни на чанке её центра. */
    public static final AttachmentType<PlayerCredit.Book> TYPE = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "credits"), builder -> builder.persistent(BOOK));

    private VillageCredit() {}

    /** Регистрирует тип вложения до загрузки миров. */
    public static void initialize() {}

    private static <T> DataResult<T> safe(Supplier<T> value) {
        try {
            return DataResult.success(value.get());
        } catch (RuntimeException exception) {
            return DataResult.error(exception::getMessage);
        }
    }

    public static void register(ModBootstrap bootstrap) {
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ticks % CHECK_TICKS == 0) check(bootstrap, server);
        });
    }

    /** Узел {@code credit} ветки {@code /aul village} — без прав оператора. */
    public static LiteralArgumentBuilder<CommandSourceStack> node(ModBootstrap bootstrap) {
        return Commands.literal("credit")
                .executes(context -> status(context.getSource().getPlayerOrException(), bootstrap))
                .then(Commands.literal("take").then(Commands.argument("item", IdentifierArgument.id())
                        .then(Commands.argument("count", IntegerArgumentType.integer(1, PlayerCredit.MAX_TAKE))
                                .executes(context -> take(context.getSource().getPlayerOrException(), bootstrap,
                                        IdentifierArgument.getId(context, "item").toString(), IntegerArgumentType.getInteger(context, "count"))))))
                .then(Commands.literal("repay").executes(context -> repay(context.getSource().getPlayerOrException(), bootstrap)));
    }

    // ---- Чтение и запись ----

    private static LevelChunk chunk(ServerLevel level, Village village) {
        return level.getChunkSource().getChunkNow(village.center().x() >> 4, village.center().z() >> 4);
    }

    private static void write(LevelChunk chunk, PlayerCredit.Book book) {
        if (book.loans().isEmpty()) {
            if (chunk.hasAttached(TYPE)) chunk.removeAttached(TYPE);
        } else if (!book.equals(chunk.getAttached(TYPE))) chunk.setAttached(TYPE, book);
    }

    private static long today(ServerLevel level) { return level.getGameTime() / VillageGovernance.DAY_TICKS; }

    /** Долг игрока в деревне на сегодня (с процентами); пусто — долга нет или центр не загружен. */
    public static Optional<PlayerCredit.Loan> loan(ServerLevel level, Village village, UUID player) {
        var chunk = chunk(level, village);
        if (chunk == null) return Optional.empty();
        return chunk.getAttachedOrElse(TYPE, PlayerCredit.Book.EMPTY).loan(player).map(loan -> loan.accrue(today(level)));
    }

    private record Here(ServerSession session, ServerLevel level, Village village, LevelChunk chunk, long today) {}

    private static Here here(ServerPlayer player, ModBootstrap bootstrap) {
        var session = bootstrap.session(player.level().getServer());
        if (session.isEmpty() || !bootstrap.config().general().enabled() || !(player.level() instanceof ServerLevel level)) {
            PlayerText.tell(player, ChatFormatting.RED, "AUL Colonies: серверная сессия ещё не запущена.", "AUL Colonies: the server session has not started yet.");
            return null;
        }
        var village = session.get().villages().findContaining(new VillageLocation(level.dimension().identifier().toString(),
                player.getBlockX(), player.getBlockY(), player.getBlockZ()));
        if (village.isEmpty() || village.get().state() != VillageState.ACTIVE) {
            PlayerText.tell(player, ChatFormatting.RED, "Подойдите к деревне: кредит берут и возвращают на её территории.",
                    "Go to a village: credit is taken and repaid on its territory.");
            return null;
        }
        var chunk = chunk(level, village.get());
        if (chunk == null) {
            PlayerText.tell(player, ChatFormatting.RED, "Деревня ещё не загружена: подойдите ближе к её центру.", "The village is not loaded yet: move closer to its center.");
            return null;
        }
        var here = new Here(session.get(), level, village.get(), chunk, today(level));
        if (session.get().villages().writable()) settle(here.level(), here.village(), chunk);
        return here;
    }

    // ---- Команды ----

    private static int status(ServerPlayer player, ModBootstrap bootstrap) {
        var here = here(player, bootstrap);
        if (here == null) return 0;
        var name = PlayerText.village(player, here.village().id());
        var book = here.chunk().getAttachedOrElse(TYPE, PlayerCredit.Book.EMPTY);
        var loan = book.loan(player.getUUID());
        loan.ifPresent(value -> showLoan(player, value, here.today()));
        var member = VillageMembers.read(here.level(), here.village()).flatMap(roster -> roster.member(player.getUUID()));
        if (member.isEmpty()) {
            PlayerText.tell(player, loan.isPresent() ? ChatFormatting.GRAY : ChatFormatting.RED, "Кредит деревни " + name
                            + " дают её членам: вступите командой /aul village join." + (loan.isPresent() ? " Вернуть долг можно и без членства." : ""),
                    "Credit from " + name + " is for its members: join with /aul village join." + (loan.isPresent() ? " You can repay without membership." : ""));
            return loan.isPresent() ? 1 : 0;
        }
        int limit = limit(player, here, member.get());
        double used = loan.map(value -> value.value(VillageMarket::maxStack)).orElse(0.0);
        PlayerText.tell(player, ChatFormatting.GOLD, name + ": лимит кредита " + limit + " изумрудов (репутация " + VillageReputation.describe(player, here.village().id())
                        + ", членство " + member.get().days(here.today()) + " дн.), занято " + ceil(used) + ". Срок " + PlayerCredit.TERM_DAYS + " дн., "
                        + PlayerCredit.INTEREST_PERCENT + "% за каждые " + PlayerCredit.INTEREST_DAYS + " дн.",
                name + ": credit limit " + limit + " emeralds (reputation " + VillageReputation.describe(player, here.village().id())
                        + ", member for " + member.get().days(here.today()) + " day(s)), used " + ceil(used) + ". Term " + PlayerCredit.TERM_DAYS + " days, "
                        + PlayerCredit.INTEREST_PERCENT + "% every " + PlayerCredit.INTEREST_DAYS + " days.");
        if (loan.isPresent() && loan.get().stage(here.today()) != PlayerCredit.Stage.CURRENT) {
            PlayerText.tell(player, ChatFormatting.RED, "Новый кредит закрыт, пока не погашен просроченный долг.", "No new credit until the overdue debt is repaid.");
            return 1;
        }
        if (limit <= 0) {
            PlayerText.tell(player, ChatFormatting.RED, "Деревня не даёт в долг подозрительным и изгоям: поднимите репутацию.",
                    "The village does not lend to suspects and outcasts: raise your reputation.");
            return 1;
        }
        var offers = available(here).entrySet().stream()
                .sorted(java.util.Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(java.util.Map.Entry.comparingByKey()))
                .limit(SHOWN_OFFERS).toList();
        if (offers.isEmpty()) {
            PlayerText.tell(player, ChatFormatting.GRAY, "Свободных излишков сейчас нет: деревне всё нужно самой.", "No free surplus right now: the village needs everything itself.");
            return 1;
        }
        var line = Component.literal(PlayerText.t(player, "Можно взять: ", "Available: "));
        boolean first = true;
        for (var offer : offers) {
            if (!first) line.append(", ");
            first = false;
            long room = PlayerCredit.room(loan, offer.getKey(), limit, VillageMarket::maxStack);
            line.append(item(player, offer.getKey())).append(" ×" + Math.min(offer.getValue(), room) + " (" + MarketPlan.sellBatch(VillageMarket.maxStack(offer.getKey()))
                    + PlayerText.t(player, " за изумруд)", " per emerald)"));
        }
        line.append(PlayerText.t(player, ". Взять: /aul village credit take <предмет> <число> у сундука склада.",
                ". Take: /aul village credit take <item> <count> next to a warehouse chest."));
        player.sendSystemMessage(line.withStyle(ChatFormatting.YELLOW));
        return 1;
    }

    private static int take(ServerPlayer player, ModBootstrap bootstrap, String itemId, int count) {
        var here = here(player, bootstrap);
        if (here == null) return 0;
        var name = PlayerText.village(player, here.village().id());
        var member = VillageMembers.read(here.level(), here.village()).flatMap(roster -> roster.member(player.getUUID()));
        if (member.isEmpty()) {
            PlayerText.tell(player, ChatFormatting.RED, "Кредит деревни " + name + " дают её членам: вступите командой /aul village join.",
                    "Credit from " + name + " is for its members: join with /aul village join.");
            return 0;
        }
        if (!here.session().warehouses().writable()) {
            PlayerText.tell(player, ChatFormatting.RED, "Склады деревни недоступны (защитный режим сохранений).", "Village storage is unavailable (protected save mode).");
            return 0;
        }
        var item = item(itemId);
        if (item == null || itemId.equals(MarketPlan.EMERALD) || new ItemStack(item).isDamageableItem()) {
            PlayerText.tell(player, ChatFormatting.RED, "В долг дают только предметы без износа и не изумруды.", "Only items without durability, and not emeralds, can be borrowed.");
            return 0;
        }
        var book = here.chunk().getAttachedOrElse(TYPE, PlayerCredit.Book.EMPTY);
        var loan = book.loan(player.getUUID());
        int limit = limit(player, here, member.get());
        long available = available(here).getOrDefault(itemId, 0L);
        var refusal = PlayerCredit.check(loan, book, itemId, count, available, limit, here.today(), VillageMarket::maxStack);
        if (refusal.isPresent()) {
            long room = PlayerCredit.room(loan, itemId, limit, VillageMarket::maxStack);
            var reason = switch (refusal.get()) {
                case OVERDUE -> PlayerText.t(player, "долг просрочен — сначала верните его: /aul village credit repay.",
                        "your debt is overdue — repay it first: /aul village credit repay.");
                case NO_LIMIT -> PlayerText.t(player, "деревня не даёт в долг подозрительным и изгоям.", "the village does not lend to suspects and outcasts.");
                case OVER_LIMIT -> PlayerText.t(player, "это сверх лимита " + limit + " изумрудов; этого предмета можно взять ещё " + room + ".",
                        "that exceeds the limit of " + limit + " emeralds; you can take " + room + " more of this item.");
                case NOT_AVAILABLE -> PlayerText.t(player, "свободных излишков этого предмета " + available + ".", "free surplus of this item: " + available + ".");
                case TOO_MANY_ITEMS -> PlayerText.t(player, "в долге уже " + PlayerCredit.MAX_ITEMS + " видов предметов.",
                        "your debt already has " + PlayerCredit.MAX_ITEMS + " kinds of items.");
                case BOOK_FULL -> PlayerText.t(player, "у деревни уже " + PlayerCredit.MAX_LOANS + " должников.", "the village already has " + PlayerCredit.MAX_LOANS + " debtors.");
                case INVALID -> PlayerText.t(player, "так взять нельзя.", "this cannot be borrowed.");
            };
            PlayerText.tell(player, ChatFormatting.RED, name + ": " + reason, name + ": " + reason);
            return 0;
        }
        long moved = 0;
        for (var container : chests(here, player.blockPosition(), false)) {
            for (int slot = 0; slot < container.getContainerSize() && moved < count; slot++) {
                var stack = container.getItem(slot);
                if (!stack.is(item) || !stack.getComponentsPatch().isEmpty()) continue;
                var part = stack.split((int) Math.min(stack.getCount(), count - moved));
                moved += part.getCount();
                player.getInventory().placeItemBackInInventory(part);
            }
            container.setChanged();
            if (moved >= count) break;
        }
        if (moved <= 0) {
            player.sendSystemMessage(Component.literal(PlayerText.t(player, "Подойдите к сундуку склада, где лежит ", "Stand next to a warehouse chest holding "))
                    .append(item(player, itemId)).append(PlayerText.t(player, " (не дальше " + VillageMembers.DELIVERY_RANGE + " блоков).",
                            " (within " + VillageMembers.DELIVERY_RANGE + " blocks).")).withStyle(ChatFormatting.RED));
            return 0;
        }
        player.getInventory().setChanged();
        VillageReputation.transferred(player.getUUID(), itemId, moved);
        here.session().warehouses().statistics().record(EconomyStatistics.Flow.WITHDRAWN, here.village().id(), here.level().getGameTime(),
                STATISTICS_SOURCE, itemId, moved);
        var next = PlayerCredit.borrow(loan, player.getUUID(), player.getName().getString(), itemId, moved, here.today());
        write(here.chunk(), book.with(next));
        ModConstants.LOGGER.info("[AUL Colonies] Player {} borrowed {} x{} from village {}", player.getUUID(), itemId, moved, here.village().id().value());
        player.sendSystemMessage(Component.literal(PlayerText.t(player, "Взято в долг: ", "Borrowed: ")).append(item(player, itemId)).append(" ×" + moved)
                .append(PlayerText.t(player, ". Долг " + ceil(next.value(VillageMarket::maxStack)) + " изумрудов, вернуть до дня " + next.due()
                                + " (через " + (next.due() - here.today()) + " дн.): /aul village credit repay.",
                        ". Debt " + ceil(next.value(VillageMarket::maxStack)) + " emeralds, repay by day " + next.due() + " (in "
                                + (next.due() - here.today()) + " day(s)): /aul village credit repay.")).withStyle(ChatFormatting.GREEN));
        return 1;
    }

    private static int repay(ServerPlayer player, ModBootstrap bootstrap) {
        var here = here(player, bootstrap);
        if (here == null) return 0;
        var book = here.chunk().getAttachedOrElse(TYPE, PlayerCredit.Book.EMPTY);
        var found = book.loan(player.getUUID());
        if (found.isEmpty()) {
            PlayerText.tell(player, ChatFormatting.GRAY, "У вас нет долга перед этой деревней.", "You owe nothing to this village.");
            return 0;
        }
        var loan = found.get();
        var village = here.village().id();
        var chests = here.session().warehouses().writable() ? chests(here, player.blockPosition(), true) : List.<Container>of();
        long gameTime = here.level().getGameTime();
        long items = 0;
        // 1. Тем же ресурсом: долговые предметы из инвентаря — в сундуки склада.
        for (var owed : List.copyOf(loan.items().keySet())) {
            var item = item(owed);
            if (item == null) continue;
            long put = deposit(player, chests, item, loan.items().getOrDefault(owed, 0L));
            if (put <= 0) continue;
            loan = PlayerCredit.repayItem(loan, owed, put).loan();
            items += put;
            VillageReputation.transferred(player.getUUID(), owed, -put);
            here.session().warehouses().statistics().record(EconomyStatistics.Flow.DELIVERED, village, gameTime, STATISTICS_SOURCE, owed, put);
        }
        // 2. Изумрудами со счёта (P8): резерв счёта снимается, изумруды остаются в сундуке и становятся деньгами деревни.
        long fromAccount = 0;
        long due = PlayerCredit.emeraldsDue(loan, VillageMarket::maxStack);
        int balance = PlayerHousing.balance(player, village);
        if (due > 0 && balance > 0) {
            var paid = PlayerCredit.repayEmeralds(loan, Math.min(due, balance), VillageMarket::maxStack);
            fromAccount = paid.accepted();
            if (fromAccount > 0) PlayerHousing.adjust(player, village, (int) -fromAccount);
            loan = paid.loan();
        }
        // 3. Изумрудами из инвентаря.
        long fromInventory = 0;
        due = PlayerCredit.emeraldsDue(loan, VillageMarket::maxStack);
        if (due > 0) {
            long put = deposit(player, chests, net.minecraft.world.item.Items.EMERALD, due);
            if (put > 0) {
                var paid = PlayerCredit.repayEmeralds(loan, put, VillageMarket::maxStack);
                fromInventory = paid.accepted();
                loan = paid.loan();
                VillageReputation.transferred(player.getUUID(), MarketPlan.EMERALD, -put);
            }
        }
        if (items == 0 && fromAccount == 0 && fromInventory == 0) {
            showLoan(player, loan, here.today());
            PlayerText.tell(player, ChatFormatting.RED, "Нечем вернуть: принесите долговые предметы или изумруды и встаньте у сундука склада со свободным местом (не дальше "
                            + VillageMembers.DELIVERY_RANGE + " блоков); изумруды со счёта списываются в любом месте деревни.",
                    "Nothing to repay with: bring the borrowed items or emeralds and stand next to a warehouse chest with free space (within "
                            + VillageMembers.DELIVERY_RANGE + " blocks); emeralds from your account are charged anywhere in the village.");
            return 0;
        }
        player.getInventory().setChanged();
        write(here.chunk(), book.with(loan));
        ModConstants.LOGGER.info("[AUL Colonies] Player {} repaid village {}: items {}, emeralds from account {}, from inventory {}{}", player.getUUID(),
                village.value(), items, fromAccount, fromInventory, loan.cleared() ? " (cleared)" : "");
        var summary = PlayerText.t(player, "Возвращено: предметов " + items + ", изумрудов со счёта " + fromAccount + ", из инвентаря " + fromInventory + ".",
                "Repaid: items " + items + ", emeralds from account " + fromAccount + ", from inventory " + fromInventory + ".");
        if (loan.cleared()) {
            PlayerText.tell(player, ChatFormatting.GOLD, summary + " Долг погашен — спасибо!", summary + " Debt cleared — thank you!");
        } else {
            PlayerText.tell(player, ChatFormatting.GREEN, summary, summary);
            showLoan(player, loan, here.today());
        }
        return 1;
    }

    // ---- Просрочка ----

    private static void check(ModBootstrap bootstrap, MinecraftServer server) {
        var session = bootstrap.session(server);
        // Защитный режим сохранений (DECISIONS 010): данные деревень не меняются.
        if (session.isEmpty() || !bootstrap.config().general().enabled() || !session.get().villages().writable()) return;
        for (var village : session.get().villages().villages()) {
            var level = CitizenController.level(server, village);
            if (level == null) continue;
            var chunk = chunk(level, village);
            if (chunk == null || !chunk.hasAttached(TYPE)) continue;
            try {
                settle(level, village, chunk);
            } catch (RuntimeException e) {
                ModConstants.LOGGER.error("[AUL Colonies] Credit check failed for village {}", village.id().value(), e);
            }
        }
    }

    /**
     * Проценты на сегодня и последствия просрочки: штраф репутации должнику на сервере (один раз), после второго срока —
     * изъятие купленного дома в счёт долга, а без дома — исключение члена деревни. Должник вне сервера получает штраф при
     * первой проверке после входа, в том числе когда дом уже изъят ({@link PlayerCredit.Loan#penaltyPending}).
     */
    private static void settle(ServerLevel level, Village village, LevelChunk chunk) {
        long today = today(level);
        var book = chunk.getAttachedOrElse(TYPE, PlayerCredit.Book.EMPTY).accrue(today);
        for (var loan : book.loans()) {
            var stage = loan.stage(today);
            if (stage == PlayerCredit.Stage.CURRENT) continue;
            var player = level.getServer().getPlayerList().getPlayer(loan.id());
            var next = loan;
            if (next.penaltyPending()) {
                // Дом изъят, пока должника не было на сервере: штраф просрочки — при первой проверке после его входа.
                if (player == null) continue;
                VillageReputation.add(player, level, village, PlayerCredit.OVERDUE_REPUTATION, PlayerText.t(player, "просрочка кредита", "overdue credit"));
                PlayerText.tell(player, ChatFormatting.RED, PlayerText.village(player, village.id()) + ": кредит не был возвращён в срок — репутация снижена, "
                                + "дом забран в счёт долга, долг закрыт.",
                        PlayerText.village(player, village.id()) + ": your credit was not repaid in time — reputation reduced, your house was taken "
                                + "for the debt, the debt is closed.");
                book = book.with(next.warn());
                continue;
            }
            if (!next.warned() && player != null) {
                VillageReputation.add(player, level, village, PlayerCredit.OVERDUE_REPUTATION, PlayerText.t(player, "просрочка кредита", "overdue credit"));
                PlayerText.tell(player, ChatFormatting.RED, PlayerText.village(player, village.id()) + ": долг просрочен. Новый кредит закрыт; если не вернуть до дня "
                                + next.finalDue() + ", деревня заберёт купленный дом, а без дома исключит вас.",
                        PlayerText.village(player, village.id()) + ": your debt is overdue. No new credit; repay by day " + next.finalDue()
                                + " or the village takes your house, or expels you if you have none.");
                next = next.warn();
            }
            if (stage == PlayerCredit.Stage.DEFAULTED && !next.collected()) next = collect(level, village, chunk, next, player);
            // Погашенный изъятием дома долг book.with удаляет; без применённого штрафа — оставляет до входа должника.
            if (next != loan) book = book.with(next);
        }
        write(chunk, book);
    }

    /** Дефолт: купленный дом должника возвращается деревне и закрывает долг; без дома член деревни исключается. */
    private static PlayerCredit.Loan collect(ServerLevel level, Village village, LevelChunk chunk, PlayerCredit.Loan loan, ServerPlayer player) {
        var owner = loan.id().toString();
        for (var building : BuildingMarkers.of(level, village)) {
            if (PlayerHousing.owner(building).filter(owner::equals).isEmpty()) continue;
            building.marker().getTags().removeIf(tag -> tag.startsWith(PlayerHousing.OWNER) || tag.startsWith(PlayerHousing.PAID)
                    || tag.startsWith(PlayerHousing.OVERDUE));
            ModConstants.LOGGER.info("[AUL Colonies] Village {} took the house of player {} for unpaid credit", village.id().value(), loan.id());
            if (player != null) PlayerText.tell(player, ChatFormatting.RED, PlayerText.village(player, village.id()) + ": кредит не возвращён — дом забран в счёт долга, долг закрыт.",
                    PlayerText.village(player, village.id()) + ": credit not repaid — your house was taken for the debt; the debt is closed.");
            return loan.withItems(new TreeMap<>()).collect();
        }
        var member = Optional.ofNullable(chunk.getAttached(VillageMembers.TYPE)).flatMap(roster -> roster.member(loan.id()));
        if (member.isPresent()) {
            VillageMembers.exclude(level, village, member.get().name(), Optional.empty(), "credit default");
            if (player != null) PlayerText.tell(player, ChatFormatting.RED, PlayerText.village(player, village.id()) + ": кредит не возвращён — вы исключены. Долг остаётся: /aul village credit repay.",
                    PlayerText.village(player, village.id()) + ": credit not repaid — you were expelled. The debt remains: /aul village credit repay.");
        }
        return loan.collect();
    }

    // ---- Вспомогательное ----

    private static int limit(ServerPlayer player, Here here, Membership.Member member) {
        return PlayerCredit.limit(VillageReputation.get(player, here.village().id()), member.days(here.today()));
    }

    /** Свободные излишки деревни, которые можно взять в долг: точные предметы без износа, не изумруды. */
    private static java.util.SortedMap<String, Long> available(Here here) {
        var economy = net.aulcolonies.AulColoniesMod.bootstrap().economy(here.level().getServer());
        if (economy.isEmpty()) return new TreeMap<>();
        var result = new TreeMap<String, Long>();
        VillageMarket.surplus(here.level(), economy.get(), here.session().warehouses(), here.village()).forEach((id, count) -> {
            var item = item(id);
            if (item != null && !id.equals(MarketPlan.EMERALD) && !new ItemStack(item).isDamageableItem() && count > 0) result.put(id, count);
        });
        return result;
    }

    /**
     * Сундуки склада деревни не дальше {@link VillageMembers#DELIVERY_RANGE} блоков от игрока, ближние первыми; двойной сундук
     * — один раз. {@code withSpace} — только сундуки со свободным местом.
     */
    private static List<Container> chests(Here here, BlockPos from, boolean withSpace) {
        int range = VillageMembers.DELIVERY_RANGE;
        var found = new ArrayList<BlockPos>();
        for (var pos : BlockPos.betweenClosed(from.offset(-range, -range, -range), from.offset(range, range, range))) {
            if (pos.distSqr(from) <= (double) range * range && here.level().getBlockState(pos).getBlock() instanceof ChestBlock) found.add(pos.immutable());
        }
        found.sort(Comparator.comparingDouble(pos -> pos.distSqr(from)));
        var seen = new HashSet<BlockPos>();
        var result = new ArrayList<Container>();
        for (var pos : found) {
            if (!seen.add(pos)) continue;
            var state = here.level().getBlockState(pos);
            if (state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) seen.add(pos.relative(ChestBlock.getConnectedDirection(state)));
            var container = WarehouseDelivery.container(here.level(), pos, here.village(), here.session().warehouses());
            if (container != null && (!withSpace || hasSpace(container))) result.add(container);
        }
        return result;
    }

    private static boolean hasSpace(Container container) {
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (stack.isEmpty() || stack.getCount() < stack.getMaxStackSize()) return true;
        }
        return false;
    }

    /** Кладёт до {@code max} простых предметов {@code item} из основного инвентаря в сундуки; возвращает, сколько положено. */
    private static long deposit(ServerPlayer player, List<Container> chests, Item item, long max) {
        var inventory = player.getInventory();
        long total = 0;
        for (var container : chests) {
            long before = total;
            for (int slot = 0; slot < Inventory.INVENTORY_SIZE && total < max; slot++) {
                var stack = inventory.getItem(slot);
                if (stack.isEmpty() || !stack.is(item) || !stack.getComponentsPatch().isEmpty()) continue;
                var part = stack.split((int) Math.min(stack.getCount(), max - total));
                int offered = part.getCount();
                var rest = HopperBlockEntity.addItem(null, container, part, null);
                if (!rest.isEmpty()) {
                    if (stack.isEmpty()) inventory.setItem(slot, rest);
                    else stack.grow(rest.getCount());
                }
                total += offered - rest.getCount();
            }
            if (total > before) container.setChanged();
            if (total >= max) break;
        }
        return total;
    }

    private static void showLoan(ServerPlayer player, PlayerCredit.Loan loan, long today) {
        var line = Component.literal(PlayerText.t(player, "Ваш долг: ", "Your debt: "));
        boolean first = true;
        for (var entry : loan.items().entrySet()) {
            if (!first) line.append(", ");
            first = false;
            line.append(item(player, entry.getKey())).append(" ×" + entry.getValue());
        }
        long emeralds = PlayerCredit.emeraldsDue(loan, VillageMarket::maxStack);
        var stage = loan.stage(today);
        String ru = " — или " + emeralds + " изумрудов. " + switch (stage) {
            case CURRENT -> "Вернуть до дня " + loan.due() + " (через " + (loan.due() - today) + " дн.).";
            case OVERDUE -> "Просрочен с дня " + loan.due() + ": до дня " + loan.finalDue() + " вернуть, иначе дом заберут или вас исключат.";
            case DEFAULTED -> "Не возвращён ко второму сроку (день " + loan.finalDue() + ").";
        } + " Проценты: " + PlayerCredit.INTEREST_PERCENT + "% за каждые " + PlayerCredit.INTEREST_DAYS + " дн., начислено периодов " + loan.periods() + ".";
        String en = " — or " + emeralds + " emeralds. " + switch (stage) {
            case CURRENT -> "Repay by day " + loan.due() + " (in " + (loan.due() - today) + " day(s)).";
            case OVERDUE -> "Overdue since day " + loan.due() + ": repay by day " + loan.finalDue() + " or lose your house or membership.";
            case DEFAULTED -> "Not repaid by the final deadline (day " + loan.finalDue() + ").";
        } + " Interest: " + PlayerCredit.INTEREST_PERCENT + "% every " + PlayerCredit.INTEREST_DAYS + " days, periods charged " + loan.periods() + ".";
        player.sendSystemMessage(line.append(PlayerText.t(player, ru, en)).withStyle(stage == PlayerCredit.Stage.CURRENT ? ChatFormatting.YELLOW : ChatFormatting.RED));
    }

    private static long ceil(double value) { return (long) Math.ceil(value - 1e-9); }

    private static Item item(String id) {
        var parsed = Identifier.tryParse(id);
        return parsed == null ? null : BuiltInRegistries.ITEM.getOptional(parsed).orElse(null);
    }

    private static MutableComponent item(ServerPlayer player, String id) {
        return VillageBoard.item(id, PlayerText.russian(player)).copy();
    }
}
