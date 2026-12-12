package net.aulcolonies.economy;

import net.aulcolonies.village.Reputation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.ToIntFunction;

/**
 * Кредит члену деревни ресурсами (P13). Чистые правила без классов Minecraft; хранение, команды и перенос предметов — в
 * адаптере {@code integration/fabric/VillageCredit}. Числа — стартовые, не баланс.
 *
 * <p>Долг — предметы, а не изумруды: сколько каждого предмета игрок должен вернуть. Стоимость считается по цене, по которой
 * прилавок продаёт излишки ({@link MarketPlan#sellBatch}: восьмая часть стопки за изумруд), — по ней же изумрудами можно
 * закрыть долг. Каждые {@link #INTEREST_DAYS} дней со дня первого взятия долг каждого предмета растёт на
 * {@link #INTEREST_PERCENT}% (не меньше чем на 1); после второго срока проценты не растут. Срок — {@link #TERM_DAYS} дней:
 * после него долг просрочен, после второго такого же срока — дефолт.
 */
public final class PlayerCredit {
    /** Срок возврата в игровых днях от первого взятия. */
    public static final long TERM_DAYS = 14;
    /** Период начисления процентов в игровых днях. */
    public static final long INTEREST_DAYS = 7;
    /** Процент за период: на столько растёт долг каждого предмета (с округлением вверх, не меньше 1). */
    public static final int INTEREST_PERCENT = 10;
    /** Проценты начисляются только до второго срока: дальше долг не растёт. */
    public static final long MAX_PERIODS = 2 * TERM_DAYS / INTEREST_DAYS;
    /** Репутация за просрочку (один раз на долг). */
    public static final int OVERDUE_REPUTATION = -10;
    /** Лимит по уровню репутации, изумрудов: нейтральному, другу деревни и почётному гостю. */
    public static final int LIMIT_NEUTRAL = 4;
    public static final int LIMIT_FRIEND = 8;
    public static final int LIMIT_HONORED = 16;
    /** Надбавка к лимиту за каждые {@link #INTEREST_DAYS} дней членства, не больше {@link #MAX_SENIORITY_STEPS} раз. */
    public static final int LIMIT_PER_SENIORITY = 2;
    public static final int MAX_SENIORITY_STEPS = 4;
    /** Видов предметов в одном долге и долгов в одной деревне не больше этих чисел. */
    public static final int MAX_ITEMS = 8;
    public static final int MAX_LOANS = 64;
    /** За одну команду можно взять не больше стопки. */
    public static final int MAX_TAKE = 64;

    /** Состояние долга на день. */
    public enum Stage { CURRENT, OVERDUE, DEFAULTED }

    /**
     * Долг одного игрока в одной деревне. {@code day} — день первого взятия (от него срок и проценты), {@code periods} —
     * сколько периодов процентов уже начислено, {@code warned} — штраф репутации за просрочку уже применён,
     * {@code collected} — последствия дефолта уже применены (дом изъят или игрок исключён). Погашенный изъятием дома долг
     * без применённого штрафа ({@link #penaltyPending}) остаётся в книге до входа должника, чтобы штраф применился один раз.
     */
    public record Loan(UUID id, String name, SortedMap<String, Long> items, long day, long periods, boolean warned, boolean collected) {
        public Loan {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            if (day < 0 || periods < 0 || periods > MAX_PERIODS) throw new IllegalArgumentException("Invalid loan days");
            if (items.size() > MAX_ITEMS) throw new IllegalArgumentException("Too many loan items");
            var copy = new TreeMap<String, Long>();
            items.forEach((item, count) -> {
                if (item == null || item.isEmpty() || item.equals(MarketPlan.EMERALD)) throw new IllegalArgumentException("Invalid loan item");
                if (count == null || count < 0) throw new IllegalArgumentException("Invalid loan count");
                if (count > 0) copy.put(item, count);
            });
            items = java.util.Collections.unmodifiableSortedMap(copy);
        }

        /** Долг погашен. */
        public boolean cleared() { return items.isEmpty(); }

        /** Долг закрыт изъятием дома, пока должника не было на сервере: штраф просрочки ещё не применён. */
        public boolean penaltyPending() { return cleared() && collected && !warned; }

        public long due() { return day + TERM_DAYS; }

        /** День, после которого наступает дефолт. */
        public long finalDue() { return day + 2 * TERM_DAYS; }

        public Stage stage(long today) {
            if (today < due()) return Stage.CURRENT;
            if (today < finalDue()) return Stage.OVERDUE;
            return Stage.DEFAULTED;
        }

        /** Долг с процентами на сегодня; без изменений, если новых периодов нет. */
        public Loan accrue(long today) {
            long target = Math.min(MAX_PERIODS, Math.max(0, today - day) / INTEREST_DAYS);
            if (target <= periods || cleared()) return target <= periods ? this : withPeriods(target);
            var next = new TreeMap<>(items);
            for (long period = periods; period < target; period++) next.replaceAll((item, count) -> count + interest(count));
            return new Loan(id, name, next, day, target, warned, collected);
        }

        private Loan withPeriods(long target) { return new Loan(id, name, items, day, target, warned, collected); }

        public Loan withItems(SortedMap<String, Long> next) { return new Loan(id, name, next, day, periods, warned, collected); }

        public Loan warn() { return new Loan(id, name, items, day, periods, true, collected); }

        public Loan collect() { return new Loan(id, name, items, day, periods, warned, true); }

        public Loan withName(String next) { return new Loan(id, next, items, day, periods, warned, collected); }

        /** Стоимость долга в изумрудах по цене продажи прилавка. */
        public double value(ToIntFunction<String> maxStack) { return PlayerCredit.value(items, maxStack); }
    }

    /** Долги деревни: не больше одного на игрока. */
    public record Book(List<Loan> loans) {
        public static final Book EMPTY = new Book(List.of());

        public Book {
            loans = List.copyOf(loans);
            if (loans.size() > MAX_LOANS) throw new IllegalArgumentException("Too many loans");
            if (loans.stream().map(Loan::id).distinct().count() != loans.size()) throw new IllegalArgumentException("Duplicate loan");
        }

        public Optional<Loan> loan(UUID id) { return loans.stream().filter(loan -> loan.id().equals(id)).findFirst(); }

        public boolean full() { return loans.size() >= MAX_LOANS; }

        /** Заменяет долг игрока; погашенный долг удаляется, кроме ждущего штрафа ({@link Loan#penaltyPending}). */
        public Book with(Loan loan) {
            var next = new ArrayList<Loan>();
            for (var current : loans) if (!current.id().equals(loan.id())) next.add(current);
            if (!loan.cleared() || loan.penaltyPending()) next.add(loan);
            return new Book(next);
        }

        public Book without(UUID id) { return new Book(loans.stream().filter(loan -> !loan.id().equals(id)).toList()); }

        /** Проценты по всем долгам на сегодня. */
        public Book accrue(long today) {
            var next = loans.stream().map(loan -> loan.accrue(today)).toList();
            return next.equals(loans) ? this : new Book(next);
        }
    }

    private PlayerCredit() {}

    /** Прирост долга одного предмета за период: {@link #INTEREST_PERCENT}% с округлением вверх, не меньше 1. */
    public static long interest(long count) {
        if (count <= 0) return 0;
        return Math.max(1, Math.ceilDiv(count * INTEREST_PERCENT, 100));
    }

    /** Стоимость предметов в изумрудах по цене продажи прилавка (восьмая часть стопки — изумруд). */
    public static double value(Map<String, Long> items, ToIntFunction<String> maxStack) {
        double total = 0;
        for (var entry : items.entrySet()) total += (double) entry.getValue() / MarketPlan.sellBatch(maxStack.applyAsInt(entry.getKey()));
        return total;
    }

    /**
     * Лимит кредита в изумрудах: по уровню репутации ({@link Reputation#standing}) — подозрительному и изгою ничего,
     * нейтральному {@link #LIMIT_NEUTRAL}, другу {@link #LIMIT_FRIEND}, почётному гостю {@link #LIMIT_HONORED} — плюс
     * {@link #LIMIT_PER_SENIORITY} за каждую неделю членства (не больше {@link #MAX_SENIORITY_STEPS} недель).
     */
    public static int limit(int reputation, long memberDays) {
        int base = switch (Reputation.standing(reputation)) {
            case OUTCAST, SUSPECT -> 0;
            case NEUTRAL -> LIMIT_NEUTRAL;
            case FRIEND -> LIMIT_FRIEND;
            case HONORED -> LIMIT_HONORED;
        };
        if (base == 0) return 0;
        long steps = Math.min(MAX_SENIORITY_STEPS, Math.max(0, memberDays) / INTEREST_DAYS);
        return base + (int) steps * LIMIT_PER_SENIORITY;
    }

    /** Почему нельзя взять {@code count} предмета {@code item}; пусто — можно. */
    public enum Refusal { OVERDUE, NO_LIMIT, OVER_LIMIT, NOT_AVAILABLE, TOO_MANY_ITEMS, BOOK_FULL, INVALID }

    /**
     * Проверка взятия: долг не просрочен, предмет есть в свободных излишках ({@code available}), стоимость всего долга после
     * взятия не больше лимита, видов предметов не больше {@link #MAX_ITEMS}.
     */
    public static Optional<Refusal> check(Optional<Loan> loan, Book book, String item, long count, long available, int limit, long today,
                                          ToIntFunction<String> maxStack) {
        if (item == null || item.equals(MarketPlan.EMERALD) || count < 1 || count > MAX_TAKE) return Optional.of(Refusal.INVALID);
        if (loan.isPresent() && loan.get().stage(today) != Stage.CURRENT) return Optional.of(Refusal.OVERDUE);
        if (limit <= 0) return Optional.of(Refusal.NO_LIMIT);
        if (loan.isEmpty() && book.full()) return Optional.of(Refusal.BOOK_FULL);
        if (count > available) return Optional.of(Refusal.NOT_AVAILABLE);
        var items = new TreeMap<>(loan.map(Loan::items).orElse(new TreeMap<>()));
        items.merge(item, count, Long::sum);
        if (items.size() > MAX_ITEMS) return Optional.of(Refusal.TOO_MANY_ITEMS);
        if (value(items, maxStack) > limit + 1e-9) return Optional.of(Refusal.OVER_LIMIT);
        return Optional.empty();
    }

    /** Сколько ещё предмета можно взять в пределах лимита (без учёта излишков). */
    public static long room(Optional<Loan> loan, String item, int limit, ToIntFunction<String> maxStack) {
        double used = loan.map(value -> value.value(maxStack)).orElse(0.0);
        double left = limit - used;
        if (left <= 0) return 0;
        return Math.min(MAX_TAKE, (long) Math.floor(left * MarketPlan.sellBatch(maxStack.applyAsInt(item)) + 1e-9));
    }

    /** Долг после взятия: новый долг начинает срок и проценты сегодня, к прежнему предмет добавляется. */
    public static Loan borrow(Optional<Loan> loan, UUID id, String name, String item, long count, long today) {
        var base = loan.orElseGet(() -> new Loan(id, name, new TreeMap<>(), today, 0, false, false)).withName(name);
        var items = new TreeMap<>(base.items());
        items.merge(item, count, Long::sum);
        return base.withItems(items);
    }

    /** Возврат предметом: принимается не больше долга по нему. Итог — новый долг и сколько принято. */
    public record Repaid(Loan loan, long accepted) {}

    public static Repaid repayItem(Loan loan, String item, long count) {
        long owed = loan.items().getOrDefault(item, 0L);
        long accepted = Math.max(0, Math.min(owed, count));
        if (accepted == 0) return new Repaid(loan, 0);
        var items = new TreeMap<>(loan.items());
        items.put(item, owed - accepted);
        return new Repaid(loan.withItems(items), accepted);
    }

    /** Сколько изумрудов закрывает весь долг по цене продажи прилавка (каждый предмет — с округлением вверх). */
    public static long emeraldsDue(Loan loan, ToIntFunction<String> maxStack) {
        long total = 0;
        for (var entry : loan.items().entrySet()) total += Math.ceilDiv(entry.getValue(), MarketPlan.sellBatch(maxStack.applyAsInt(entry.getKey())));
        return total;
    }

    /**
     * Возврат изумрудами: каждый изумруд закрывает {@link MarketPlan#sellBatch} предмета (по порядку предметов, остаток меньше
     * партии закрывается целым изумрудом). Итог — новый долг и сколько изумрудов потрачено.
     */
    public static Repaid repayEmeralds(Loan loan, long emeralds, ToIntFunction<String> maxStack) {
        long left = Math.max(0, emeralds);
        var items = new TreeMap<>(loan.items());
        for (var entry : loan.items().entrySet()) {
            if (left == 0) break;
            int batch = MarketPlan.sellBatch(maxStack.applyAsInt(entry.getKey()));
            long need = Math.ceilDiv(entry.getValue(), batch);
            long spent = Math.min(need, left);
            items.put(entry.getKey(), Math.max(0, entry.getValue() - spent * batch));
            left -= spent;
        }
        return new Repaid(loan.withItems(items), Math.max(0, emeralds) - left);
    }
}
