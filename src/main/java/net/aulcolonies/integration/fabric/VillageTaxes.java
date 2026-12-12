package net.aulcolonies.integration.fabric;

import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.governance.Membership;
import net.aulcolonies.governance.Taxation;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageState;
import net.aulcolonies.village.VillageTier;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Налог членов деревни (P12), объединённый с налогом за дом (P14). Правила — чистый {@link Taxation}; здесь хранение,
 * проверка раз в {@link #CHECK_TICKS} тиков, оплата со счёта (P8) и зачёт сдачи ресурсов по заказу (G2). Член платит один
 * налог за срок: (база + кровати его купленных домов) × статус поселения ({@link #rank}) × ставка мэра; при неуплате его дома
 * возвращаются деревне через день после предупреждения, как в P8. Владелец дома не член деревни платит за дом в
 * {@link PlayerHousing} по той же формуле без базы.
 *
 * <p><b>Хранение без новой схемы сохранений.</b> Налоговая книга ({@link Taxation.Book}: ставка, заданная мэром-игроком или
 * оператором, и записи членов) — вложение {@code aul_colonies:taxes} на чанке центра деревни рядом со списком членов
 * ({@link VillageMembers}); пустая книга не хранится, миры без вложения читаются как «ставка по правилу, долгов нет». Долг
 * вышедшего или исключённого члена хранится в книге ограниченное время и возвращается при повторном вступлении
 * ({@link Taxation.Book#retain}, {@link #sync}).
 *
 * <p><b>Оплата.</b> Счёт игрока — резерв изумрудов {@code account:<UUID>} в журнале поселения; налог уменьшает резерв, и
 * изумруды в сундуке становятся свободными изумрудами деревни — казной, из которой прилавок (P5) и стройка (P7) платят
 * игрокам. Сдача по {@code /aul village order deliver} закрывает долг по цене покупки прилавка (четверть стопки — изумруд).
 *
 * <p>Проверяются только члены на сервере, когда чанк центра деревни загружен (как налог за дом, P8): сообщения, штраф
 * репутации и исключение доходят до игрока. Серверный поток.
 */
public final class VillageTaxes {
    static final int CHECK_TICKS = 1200;
    private static int ticks;

    static final Codec<Taxation.Due> DUE = RecordCodecBuilder.<Raw>create(instance -> instance.group(
                    UUIDUtil.CODEC.fieldOf("id").forGetter(Raw::id),
                    Codec.LONG.fieldOf("period").forGetter(Raw::period),
                    Codec.INT.optionalFieldOf("owed", 0).forGetter(Raw::owed),
                    Codec.INT.optionalFieldOf("arrears", 0).forGetter(Raw::arrears),
                    Codec.INT.optionalFieldOf("strikes", 0).forGetter(Raw::strikes),
                    Codec.LONG.optionalFieldOf("overdue", -1L).forGetter(Raw::overdue),
                    Codec.BOOL.optionalFieldOf("penalized", false).forGetter(Raw::penalized),
                    Codec.LONG.optionalFieldOf("change", 0L).forGetter(Raw::change)).apply(instance, Raw::new))
            .comapFlatMap(raw -> {
                try {
                    return DataResult.success(new Taxation.Due(raw.id(), raw.period(), raw.owed(), raw.arrears(), raw.strikes(), raw.overdue(),
                            raw.penalized(), raw.change()));
                } catch (RuntimeException exception) {
                    return DataResult.error(exception::getMessage);
                }
            }, due -> new Raw(due.id(), due.period(), due.owed(), due.arrears(), due.strikes(), due.overdue(), due.penalized(), due.change()));
    static final Codec<Taxation.Former> FORMER = RecordCodecBuilder.create(instance -> instance.group(
            DUE.fieldOf("due").forGetter(Taxation.Former::due),
            Codec.LONG.fieldOf("left").forGetter(Taxation.Former::left)).apply(instance, Taxation.Former::new));
    /**
     * Книга: ставка в процентах — поле {@code percent} (P14); книги до P14 хранили ставку в изумрудах в поле {@code rate}, она
     * читается через {@link Taxation#legacy} и больше не пишется.
     */
    static final Codec<Taxation.Book> BOOK = RecordCodecBuilder.<RawBook>create(instance -> instance.group(
                    Codec.INT.optionalFieldOf("percent").forGetter(RawBook::percent),
                    Codec.INT.optionalFieldOf("rate").forGetter(RawBook::legacy),
                    DUE.listOf().lenientOptionalFieldOf("dues", List.of()).forGetter(RawBook::dues),
                    FORMER.listOf().lenientOptionalFieldOf("former", List.of()).forGetter(RawBook::former)).apply(instance, RawBook::new))
            .xmap(raw -> new Taxation.Book(raw.percent().or(() -> raw.legacy().map(Taxation::legacy)), raw.dues(), raw.former()),
                    book -> new RawBook(book.rate(), Optional.empty(), book.dues(), book.former()));

    /** Налоговая книга деревни на чанке её центра. */
    public static final AttachmentType<Taxation.Book> TYPE = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "taxes"), builder -> builder.persistent(BOOK));

    /** Сырая запись для Codec: инварианты проверяет конструктор {@link Taxation.Due}, ошибка чтения не роняет загрузку. */
    private record Raw(UUID id, long period, int owed, int arrears, int strikes, long overdue, boolean penalized, long change) {}

    /** Сырая книга для Codec: ставка в процентах или старая ставка в изумрудах. */
    private record RawBook(Optional<Integer> percent, Optional<Integer> legacy, List<Taxation.Due> dues, List<Taxation.Former> former) {}

    private VillageTaxes() {}

    /** Регистрирует тип вложения до загрузки миров. */
    public static void initialize() {}

    public static void register(ModBootstrap bootstrap) {
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ticks % CHECK_TICKS == 0) collect(bootstrap, server);
        });
    }

    // ---- Чтение и запись ----

    private static LevelChunk chunk(ServerLevel level, Village village) {
        return level.getChunkSource().getChunkNow(village.center().x() >> 4, village.center().z() >> 4);
    }

    private static Taxation.Book book(LevelChunk chunk) { return chunk.getAttachedOrElse(TYPE, Taxation.Book.EMPTY); }

    private static void write(LevelChunk chunk, Taxation.Book book) {
        if (book.isEmpty()) {
            if (chunk.hasAttached(TYPE)) chunk.removeAttached(TYPE);
        } else if (!book.equals(chunk.getAttached(TYPE))) chunk.setAttached(TYPE, book);
    }

    private static long today(ServerLevel level) { return level.getGameTime() / VillageGovernance.DAY_TICKS; }

    /** Нужды деревни для правила мэра-жителя — из последнего решения мэра (G1); без решения — нужд нет. */
    private static Set<Taxation.Need> needs(MinecraftServer server, Village village) {
        return net.aulcolonies.AulColoniesMod.bootstrap().economy(server)
                .flatMap(economy -> economy.governance().report(village.id()))
                .map(report -> Taxation.needs(report.input())).orElse(Set.of());
    }

    /** Действующая ставка деревни; пусто, если чанк центра не загружен. */
    public static Optional<Taxation.Rate> rate(ServerLevel level, Village village) {
        var chunk = chunk(level, village);
        return chunk == null ? Optional.empty() : Optional.of(Taxation.effective(book(chunk).rate(), needs(level.getServer(), village)));
    }

    /**
     * Статус поселения для налога (P14): уровень P10 по живым жителям и меткам построек (как налог за дом P8), город из участков
     * (G12) и столица государства (G15). Только чтение загруженных сущностей и вложений.
     */
    public static Taxation.Rank rank(ServerLevel level, Village village) {
        var tier = VillageTier.of(CitizenController.residents(level, village).size(), BuildingMarkers.of(level, village).size());
        boolean city = VillageDistricts.read(level, village).map(VillageDistricts.Data::city).orElse(false);
        boolean capital = VillageStates.of(level.getServer(), village.id()).map(state -> state.capital().equals(village.id().value())).orElse(false);
        return new Taxation.Rank(tier, city, capital);
    }

    /** Имущество игроков в поселении для налога: кровати купленных домов (P8) по владельцу. */
    public static Map<UUID, Integer> property(ServerLevel level, Village village) { return PlayerHousing.beds(level, village); }

    /** Члены деревни; пусто, если чанк центра не загружен (тогда нельзя понять, кто платит налог члена, а кто — за дом). */
    static Optional<Set<UUID>> members(ServerLevel level, Village village) {
        var chunk = chunk(level, village);
        if (chunk == null) return Optional.empty();
        return Optional.of(chunk.getAttachedOrElse(VillageMembers.TYPE, Membership.Roster.EMPTY).members().stream()
                .map(Membership.Member::id).collect(Collectors.toSet()));
    }

    /** Налоговое положение члена для показа: налог за срок с разбивкой, запись (может ещё не быть), дней до конца срока, счёт. */
    public record Status(Taxation.Bill bill, Taxation.Due due, long daysLeft, int balance) {}

    /** Положение члена {@code player}; пусто, если чанк центра не загружен. */
    public static Optional<Status> status(ServerLevel level, Village village, UUID player) {
        var chunk = chunk(level, village);
        if (chunk == null) return Optional.empty();
        long today = today(level);
        var book = book(chunk);
        var rate = Taxation.effective(book.rate(), needs(level.getServer(), village));
        var bill = Taxation.bill(true, PlayerHousing.beds(level, village).getOrDefault(player, 0), rank(level, village), rate);
        var due = book.due(player).orElseGet(() -> Taxation.Due.start(player, today));
        return Optional.of(new Status(bill, due, Taxation.daysLeft(today), PlayerHousing.balance(level.getServer(), village.id(), player)));
    }

    /** Книга деревни для списка членов; пусто, если чанк центра не загружен. */
    public static Optional<Taxation.Book> book(ServerLevel level, Village village) {
        var chunk = chunk(level, village);
        return chunk == null ? Optional.empty() : Optional.of(book(chunk));
    }

    /** Задать ставку ({@code rate} пусто — вернуть правило мэра-жителя). Пусто — чанк центра не загружен, иначе изменилась ли. */
    public static Optional<Boolean> setRate(ServerLevel level, Village village, Optional<Integer> rate, String actor) {
        var chunk = chunk(level, village);
        if (chunk == null) return Optional.empty();
        var book = book(chunk);
        var value = rate.map(Taxation::clamp);
        if (book.rate().equals(value)) return Optional.of(false);
        write(chunk, book.withRate(value));
        ModConstants.LOGGER.info("[AUL Colonies] {} set tax rate of village {}: {} -> {}", actor, village.id().value(),
                book.rate().map(String::valueOf).orElse("rule"), value.map(String::valueOf).orElse("rule"));
        return Optional.of(true);
    }

    /**
     * Сверить книгу со списком членов после вступления, выхода или исключения: долг вышедшего сохраняется, вернувшемуся
     * члену возвращается. Без загруженного центра — ничего (сверит следующая проверка).
     */
    static void sync(ServerLevel level, Village village) {
        var chunk = chunk(level, village);
        if (chunk == null) return;
        var members = chunk.getAttachedOrElse(VillageMembers.TYPE, Membership.Roster.EMPTY).members().stream()
                .map(Membership.Member::id).collect(Collectors.toSet());
        write(chunk, book(chunk).retain(members, today(level)));
    }

    // ---- Сдача ресурсов в счёт налога ----

    /**
     * Сданное по заказу ({@code moved}: предмет → количество) закрывает долг члена по цене покупки прилавка. Возвращает,
     * сколько изумрудов долга закрыто (0 — долга не было или сданного не хватило на целый изумруд).
     */
    static int credit(ServerLevel level, Village village, UUID player, Map<String, Long> moved) {
        var chunk = chunk(level, village);
        if (chunk == null) return 0;
        var book = book(chunk);
        var due = book.due(player);
        if (due.isEmpty() || due.get().outstanding() <= 0) return 0;
        long units = 0;
        for (var entry : moved.entrySet()) {
            long part = Taxation.units(entry.getValue(), VillageMarket.maxStack(entry.getKey()));
            units = part >= Long.MAX_VALUE - units ? Long.MAX_VALUE : units + part;
        }
        var result = Taxation.credit(due.get(), units);
        write(chunk, book.with(result.due()));
        if (result.paid() > 0) {
            ModConstants.LOGGER.info("[AUL Colonies] Player {} paid {} emerald(s) of tax by delivery in village {}", player, result.paid(), village.id().value());
        }
        return result.paid();
    }

    // ---- Проверка ----

    /** Проверка налогов членов на сервере во всех деревнях с загруженным центром. */
    private static void collect(ModBootstrap bootstrap, MinecraftServer server) {
        var session = bootstrap.session(server);
        if (session.isEmpty() || !bootstrap.config().general().enabled() || !session.get().villages().writable()) return;
        for (var village : session.get().villages().villages()) {
            if (village.state() != VillageState.ACTIVE) continue;
            var level = CitizenController.level(server, village);
            if (level == null) continue;
            var chunk = chunk(level, village);
            if (chunk == null) continue;
            try {
                collect(level, village, chunk);
            } catch (RuntimeException e) {
                ModConstants.LOGGER.error("[AUL Colonies] Tax check failed for village {}", village.id().value(), e);
            }
        }
    }

    private static void collect(ServerLevel level, Village village, LevelChunk chunk) {
        var server = level.getServer();
        var roster = chunk.getAttachedOrElse(VillageMembers.TYPE, Membership.Roster.EMPTY);
        var members = roster.members().stream().map(Membership.Member::id).collect(Collectors.toSet());
        long today = today(level);
        var book = book(chunk).retain(members, today);
        if (roster.members().isEmpty()) {
            write(chunk, book);
            return;
        }
        var rate = Taxation.effective(book.rate(), needs(server, village));
        Taxation.Rank rank = null;
        Map<UUID, Integer> beds = null;
        for (var member : roster.members()) {
            var player = server.getPlayerList().getPlayer(member.id());
            if (player == null) continue;
            if (rank == null) {
                rank = rank(level, village);
                beds = PlayerHousing.beds(level, village);
            }
            // P14: один налог за срок — база члена и кровати его купленных домов (налог за дом P8 с члена не берётся).
            var bill = Taxation.bill(true, beds.getOrDefault(member.id(), 0), rank, rate);
            var due = book.due(member.id()).orElseGet(() -> Taxation.Due.start(member.id(), today));
            int paid = PlayerHousing.charge(server, village.id(), member.id(), due.outstanding());
            var step = Taxation.advance(due.pay(paid), today, bill.total());
            due = step.due();
            if (step.events().contains(Taxation.Event.EXPELLED)) {
                book = book.depart(due, today);
                write(chunk, book);
                expel(player, level, village, due);
                continue;
            }
            int houses = 0;
            if (step.events().contains(Taxation.Event.PENALIZED) && bill.beds() > 0) {
                // Долг относится к имуществу: как в P8, через день после предупреждения дома возвращаются деревне, а долг за
                // них прощается — остаётся налог без имущества.
                houses = PlayerHousing.release(level, village, member.id());
                if (houses > 0) due = due.cap(bill.withoutProperty().total());
            }
            int charged = PlayerHousing.charge(server, village.id(), member.id(), due.outstanding());
            due = due.pay(charged);
            paid += charged;
            book = book.with(due);
            if (paid > 0) {
                ModConstants.LOGGER.info("[AUL Colonies] Player {} paid {} emerald(s) of tax from account in village {}", member.id(), paid, village.id().value());
            }
            if (houses > 0) {
                ModConstants.LOGGER.info("[AUL Colonies] Village {} took {} house(s) of player {} for unpaid tax", village.id().value(), houses, member.id());
                var name = PlayerText.village(player, village.id());
                PlayerText.tell(player, ChatFormatting.RED, name + ": налог за имущество не уплачен — домов вернулось деревне: " + houses
                                + ". Долг за них прощён, остаётся " + due.outstanding() + " изум.",
                        name + ": property tax unpaid — " + houses + " house(s) returned to the village. Their debt is forgiven, "
                                + due.outstanding() + " emerald(s) remain.");
            }
            report(player, level, village, bill, step.events(), due, paid, today);
        }
        write(chunk, book);
    }

    private static void report(ServerPlayer player, ServerLevel level, Village village, Taxation.Bill bill, List<Taxation.Event> events,
                               Taxation.Due due, int paid, long today) {
        var name = PlayerText.village(player, village.id());
        long left = Taxation.daysLeft(today);
        if (events.contains(Taxation.Event.WARNED)) {
            PlayerText.tell(player, ChatFormatting.GOLD, name + ": налог члена деревни не уплачен, долг " + due.arrears() + " изум. Через " + Taxation.PENALTY_DAYS
                            + " дн. — падение репутации, а если долг останется к концу следующего срока (через " + left + " дн.) — исключение. "
                            + "Положите изумруды в сундук склада (счёт) или сдайте нужное деревне: /aul village order.",
                    name + ": your member tax is unpaid, debt " + due.arrears() + " emerald(s). In " + Taxation.PENALTY_DAYS
                            + " day(s) your reputation drops, and if the debt remains at the end of the next term (in " + left + " day(s)) you are expelled. "
                            + "Put emeralds into a warehouse chest (your account) or deliver what the village needs: /aul village order.");
        }
        if (events.contains(Taxation.Event.PENALIZED)) {
            VillageReputation.add(player, level, village, Taxation.REPUTATION_PENALTY, PlayerText.t(player, "налог не уплачен", "tax unpaid"));
            PlayerText.tell(player, ChatFormatting.RED, name + ": налог просрочен (долг " + due.arrears() + " изум.) — репутация снижена на "
                            + -Taxation.REPUTATION_PENALTY + ". Не уплатите к концу срока (через " + left + " дн.) — исключат из деревни.",
                    name + ": your tax is overdue (debt " + due.arrears() + " emerald(s)) — reputation reduced by " + -Taxation.REPUTATION_PENALTY
                            + ". Pay before the term ends (in " + left + " day(s)) or you will be expelled.");
        }
        if (events.contains(Taxation.Event.ASSESSED) || paid > 0) {
            String debt = due.outstanding() > 0
                    ? PlayerText.t(player, "; долг " + due.outstanding() + " изум. до конца срока (через " + left + " дн.)",
                    "; " + due.outstanding() + " emerald(s) due before the term ends (in " + left + " day(s))")
                    : PlayerText.t(player, "; налог за срок уплачен", "; the term's tax is paid");
            PlayerText.tell(player, due.outstanding() > 0 ? ChatFormatting.YELLOW : ChatFormatting.GRAY,
                    name + ": налог " + explain(bill, true) + (paid > 0 ? "; со счёта списано " + paid : "") + debt,
                    name + ": tax " + explain(bill, false) + (paid > 0 ? "; " + paid + " charged from your account" : "") + debt);
        }
    }

    /** Исключение за неуплату: как исключение мэром (G11) — членство, заказ, голос и кандидатура снимаются. */
    private static void expel(ServerPlayer player, ServerLevel level, Village village, Taxation.Due due) {
        var name = PlayerText.village(player, village.id());
        PlayerText.tell(player, ChatFormatting.RED, name + ": налог не уплачен два срока подряд (долг " + due.arrears() + " изум.) — вы исключены из деревни.",
                name + ": member tax unpaid for two terms in a row (debt " + due.arrears() + " emerald(s)) — you are expelled from the village.");
        VillageMembers.expel(level, village, player.getUUID(), "Taxes");
    }

    // ---- Показ ----

    /** Ставка мэра с объяснением на языке игрока ({@code ru}), например «125% (правило мэра-жителя: база 100%, нехватка еды +25%)». */
    public static String explain(Taxation.Rate rate, boolean ru) {
        String head = rate.value() + "%";
        if (rate.source() == Taxation.Source.SET) return head + (ru ? " (задана мэром)" : " (set by the mayor)");
        String plus = " +" + Taxation.NEED_RATE + "%";
        var needs = rate.needs().stream().map(need -> switch (need) {
            case FOOD -> (ru ? "нехватка еды" : "food shortage") + plus;
            case HOUSING -> (ru ? "нет свободных кроватей" : "no free beds") + plus;
            case WOOD -> (ru ? "стройке не хватает брёвен" : "construction short of logs") + plus;
        }).collect(Collectors.joining(", "));
        return head + (ru ? " (правило мэра-жителя: база " : " (resident mayor's rule: base ") + Taxation.BASE_RATE + "%"
                + (needs.isEmpty() ? "" : ", " + needs) + ")";
    }

    /** Множитель статуса поселения с объяснением, например «×4 (деревня, город из участков, столица)». */
    public static String explain(Taxation.Rank rank, boolean ru) {
        var parts = new java.util.ArrayList<String>();
        parts.add(rank.tier().label(ru) + " +" + rank.tier().ordinal());
        if (rank.city()) parts.add(ru ? "город из участков +1" : "city of districts +1");
        if (rank.capital()) parts.add(ru ? "столица государства +1" : "state capital +1");
        return "×" + rank.multiplier() + " (" + String.join(", ", parts) + ")";
    }

    /**
     * Налог за срок с разбивкой (P14), например «6 изум. за 7 дн. = (база 1 + кроватей 2) × статус ×2 (деревня +1) × ставка
     * 100% (…)».
     */
    public static String explain(Taxation.Bill bill, boolean ru) {
        String sum = bill.base() > 0
                ? (ru ? "база " + bill.base() + " + кроватей " + bill.property() : "base " + bill.base() + " + beds " + bill.property())
                : (ru ? "кроватей " + bill.property() : "beds " + bill.property());
        return bill.total() + (ru ? " изум. за " + Taxation.PERIOD_DAYS + " дн. = (" : " emerald(s) per " + Taxation.PERIOD_DAYS + " days = (")
                + sum + (ru ? ") × статус " : ") × status ") + explain(bill.rank(), ru) + (ru ? " × ставка " : " × rate ") + explain(bill.rate(), ru);
    }

    /** Строка о налоге члена: налог с разбивкой, долг и срок, счёт. */
    public static String describe(Status status, boolean ru) {
        var due = status.due();
        String debt;
        if (due.outstanding() <= 0) debt = ru ? "долга нет" : "no debt";
        else debt = (ru ? "долг " + due.outstanding() + " изум." : "debt " + due.outstanding() + " emerald(s)")
                + (due.arrears() > 0 ? (ru ? " (просрочено " + due.arrears() + ")" : " (" + due.arrears() + " overdue)") : "");
        return (ru ? "Налог: " : "Tax: ") + explain(status.bill(), ru) + "; " + debt + (ru ? ", срок через " + status.daysLeft() + " дн.; на счёте "
                + status.balance() + " изум." : ", term ends in " + status.daysLeft() + " day(s); account " + status.balance() + " emerald(s).");
    }
}
