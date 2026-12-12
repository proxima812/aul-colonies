package net.aulcolonies.governance;

import net.aulcolonies.economy.MarketPlan;
import net.aulcolonies.village.VillageTier;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Налог поселения (P12, P14, docs/PLAYER_PLAN.md). Чистые правила без классов Minecraft: сумма налога за срок
 * ({@link Bill}: (база члена + кровати купленных домов) × множитель статуса поселения × ставка мэра в процентах), ставка
 * (мэр-игрок или оператор задают её в пределах {@link #MIN_RATE}–{@link #MAX_RATE}%, иначе — правило мэра-жителя от нужд
 * деревни), начисление раз в {@link #PERIOD_DAYS} игровых дней, оплата изумрудами и долями изумруда от сдачи ресурсов,
 * неуплата: предупреждение, через {@link #PENALTY_DAYS} день — штраф репутации, на втором сроке подряд с долгом — исключение.
 *
 * <p>Налог члена деревни (P12) и налог за дом (P8) — один налог (P14): член платит за срок одну сумму, в которой есть и база,
 * и его дома; владелец дома не член деревни платит по той же формуле без базы.
 *
 * <p>Сроки общие для деревни: срок — номер {@code день / PERIOD_DAYS}. Налог за срок начисляется в его начале и должен быть
 * уплачен до начала следующего. Пропущенные сроки (член не был на сервере или деревня не загружена) не копятся: при
 * следующей проверке обрабатывается одна граница срока. Новый член платит с первого полного срока.
 *
 * <p>Вышедший или исключённый с долгом не обнуляет его: запись уходит в список прежних членов книги ({@link Former}, не
 * больше {@link #MAX_FORMER}, не дольше {@link #FORMER_DAYS} дней) и возвращается при повторном вступлении в ту же деревню
 * с долгом и счётом сроков с долгом ({@link Due#rejoin}).
 */
public final class Taxation {
    /** Длина срока в игровых днях. */
    public static final long PERIOD_DAYS = 7;
    /** Пределы ставки мэра в процентах (P14: ставка — множитель налога). */
    public static final int MIN_RATE = 50;
    public static final int MAX_RATE = 200;
    /** Ставка мэра-жителя без нужд, %. */
    public static final int BASE_RATE = 100;
    /** Надбавка мэра-жителя за каждую нужду деревни, %. */
    public static final int NEED_RATE = 25;
    /** База налога члена деревни за срок, изумрудов. */
    public static final int BASE_TAX = 1;
    /** Налог за кровать купленного дома (P8) за срок, изумрудов. */
    public static final int BED_TAX = 1;
    /** Больше кроватей налог не считает (защита от переполнения). */
    public static final int MAX_BEDS = 1024;
    /** Через сколько игровых дней после предупреждения неуплата снижает репутацию. */
    public static final long PENALTY_DAYS = 1;
    /** Штраф репутации за просроченный налог (один раз на просрочку). */
    public static final int REPUTATION_PENALTY = -10;
    /** Сколько сроков подряд с долгом ведут к исключению. */
    public static final int EXPEL_STRIKES = 2;
    /** Сколько записей вышедших с долгом хранит книга деревни. */
    public static final int MAX_FORMER = Membership.MAX_MEMBERS;
    /** Сколько игровых дней хранится долг вышедшего; позже он прощается. */
    public static final long FORMER_DAYS = 4 * PERIOD_DAYS;
    /** Долей в изумруде: сдача ресурсов копит доли (делится на партии прилавка 1, 2, 4, …, 16 без остатка). */
    public static final long UNITS = 720_720;

    private Taxation() {}

    /** Нужда деревни, повышающая ставку мэра-жителя на {@link #NEED_RATE}%. */
    public enum Need { FOOD, HOUSING, WOOD }

    /** Откуда ставка: задана мэром-игроком или оператором, либо правило мэра-жителя. */
    public enum Source { SET, RULE }

    /** Действующая ставка в процентах, её источник и нужды, по которым её вычислил мэр-житель. */
    public record Rate(int value, Source source, Set<Need> needs) {
        public Rate {
            Objects.requireNonNull(source, "source");
            needs = needs.isEmpty() ? Set.of() : Collections.unmodifiableSet(EnumSet.copyOf(needs));
            if (value < MIN_RATE || value > MAX_RATE) throw new IllegalArgumentException("Tax rate out of range: " + value);
        }
    }

    /** Ставка, которую задал мэр-игрок или оператор, приведённая к пределам. */
    public static int clamp(int rate) { return Math.max(MIN_RATE, Math.min(MAX_RATE, rate)); }

    /**
     * Ставка из книги до P14 (тогда она хранилась в изумрудах за срок при базе 1): {@code n} изумрудов — {@code n × 100}%,
     * приведённые к пределам.
     */
    public static int legacy(int emeralds) { return clamp((int) Math.min(Integer.MAX_VALUE, Math.max(0L, emeralds) * 100L)); }

    /** Ставка мэра-жителя: {@link #BASE_RATE}% плюс по {@link #NEED_RATE}% за каждую нужду деревни. */
    public static Rate rule(Set<Need> needs) {
        Objects.requireNonNull(needs, "needs");
        return new Rate(clamp(BASE_RATE + NEED_RATE * needs.size()), Source.RULE, needs);
    }

    /**
     * Статус поселения (P14): уровень P10, город из участков (G12) и столица государства (G15). Множитель налога — 1 плюс номер
     * уровня (хутор 0 … город 3, как в налоге за дом P8), плюс 1 за город из участков и плюс 1 за столицу: от 1 до 6.
     */
    public record Rank(VillageTier tier, boolean city, boolean capital) {
        public Rank { Objects.requireNonNull(tier, "tier"); }

        public int multiplier() { return 1 + tier.ordinal() + (city ? 1 : 0) + (capital ? 1 : 0); }
    }

    /**
     * Налог одного игрока за срок (P14): база ({@link #BASE_TAX} у члена деревни, 0 у владельца дома не члена), кровати
     * купленных им домов в этом поселении, статус поселения и ставка мэра.
     */
    public record Bill(int base, int beds, Rank rank, Rate rate) {
        public Bill {
            Objects.requireNonNull(rank, "rank");
            Objects.requireNonNull(rate, "rate");
            if (base < 0 || beds < 0) throw new IllegalArgumentException("Tax bill out of range");
            beds = Math.min(beds, MAX_BEDS);
        }

        /** Имущество в изумрудах до множителей. */
        public int property() { return beds * BED_TAX; }

        /** Налог за срок: ⌈(база + имущество) × множитель статуса × ставка / 100⌉. */
        public int total() {
            long sum = (long) (base + property()) * rank.multiplier() * rate.value();
            return (int) Math.min(Integer.MAX_VALUE, (sum + 99) / 100);
        }

        /** Тот же налог без имущества — сколько долга остаётся, когда дома ушли деревне. */
        public Bill withoutProperty() { return new Bill(base, 0, rank, rate); }
    }

    /** Налог члена деревни ({@code member}) или владельца дома не члена с {@code beds} кроватями купленных домов. */
    public static Bill bill(boolean member, int beds, Rank rank, Rate rate) {
        return new Bill(member ? BASE_TAX : 0, Math.max(0, beds), rank, rate);
    }

    /** Нужды из утреннего состояния поселения, которое видит мэр-житель ({@link MayorPolicy.Input}). */
    public static Set<Need> needs(MayorPolicy.Input input) {
        var needs = EnumSet.noneOf(Need.class);
        if (input == null) return needs;
        if (input.food() < input.foodNorm()) needs.add(Need.FOOD);
        if (input.freeBeds() < 1 && input.residents() > 0) needs.add(Need.HOUSING);
        if (input.constructionOpen() && input.constructionShortOfWood()) needs.add(Need.WOOD);
        return needs;
    }

    /** Действующая ставка: заданная (если есть) или правило мэра-жителя. */
    public static Rate effective(Optional<Integer> set, Set<Need> needs) {
        return set.map(value -> new Rate(clamp(value), Source.SET, Set.of())).orElseGet(() -> rule(needs));
    }

    /** Номер срока для игрового дня. */
    public static long period(long day) { return Math.floorDiv(day, PERIOD_DAYS); }

    /** Сколько дней до конца текущего срока (до начала следующего). */
    public static long daysLeft(long today) { return (period(today) + 1) * PERIOD_DAYS - today; }

    /**
     * Налоговая запись члена: срок последнего начисления, долг текущего срока ({@code owed}) и просроченный долг
     * ({@code arrears}), сколько сроков подряд закончились с долгом ({@code strikes}), день, когда долг стал просроченным
     * ({@code overdue}, −1 — нет), применён ли штраф за эту просрочку и накопленные доли изумруда от сдачи ресурсов.
     */
    public record Due(UUID id, long period, int owed, int arrears, int strikes, long overdue, boolean penalized, long change) {
        public Due {
            Objects.requireNonNull(id, "id");
            if (owed < 0 || arrears < 0 || strikes < 0 || change < 0 || change >= UNITS) throw new IllegalArgumentException("Tax due out of range");
        }

        /** Новый член: первый налог — в начале следующего срока. */
        public static Due start(UUID id, long today) { return new Due(id, Taxation.period(today), 0, 0, 0, -1, false, 0); }

        /** Весь долг: текущий и просроченный. */
        public int outstanding() { return owed + arrears; }

        /**
         * Уплатить {@code emeralds}: сначала просроченное, затем текущее; лишнее не засчитывается. Закрытая просрочка обнуляет
         * счёт сроков с долгом: исключает только долг, не уплаченный и к концу следующего срока.
         */
        public Due pay(int emeralds) {
            if (emeralds <= 0) return this;
            int toArrears = Math.min(emeralds, arrears);
            int toOwed = Math.min(emeralds - toArrears, owed);
            int left = arrears - toArrears;
            return new Due(id, period, owed - toOwed, left, left > 0 ? strikes : 0, left > 0 ? overdue : -1, left > 0 && penalized,
                    owed - toOwed + left > 0 ? change : 0);
        }

        /**
         * Долг не больше {@code limit} изумрудов — и просроченный, и текущий (P14: дома ушли деревне, долг за имущество
         * прощается). Закрытая так просрочка обнуляет счёт сроков с долгом, как уплата.
         */
        public Due cap(int limit) {
            int keep = Math.max(0, limit);
            int arrearsLeft = Math.min(arrears, keep);
            int owedLeft = Math.min(owed, keep);
            return new Due(id, period, owedLeft, arrearsLeft, arrearsLeft > 0 ? strikes : 0, arrearsLeft > 0 ? overdue : -1,
                    arrearsLeft > 0 && penalized, owedLeft + arrearsLeft > 0 ? change : 0);
        }

        /**
         * Запись вышедшего с долгом при повторном вступлении {@code today}: долг, счёт сроков с долгом и штраф сохраняются. Если
         * срок сменился, весь долг становится просроченным с сегодня (если не был раньше), без нового удара за сроки вне
         * деревни.
         */
        public Due rejoin(long today) {
            long now = Taxation.period(today);
            if (now <= period) return this;
            int debt = outstanding();
            return new Due(id, now, 0, debt, strikes, overdue >= 0 ? overdue : today, penalized, change);
        }
    }

    /** Долг вышедшего члена и день выхода. */
    public record Former(Due due, long left) {
        public Former { Objects.requireNonNull(due, "due"); }
    }

    /** Что произошло с записью при проверке. */
    public enum Event {
        /** Начислен налог нового срока. */
        ASSESSED,
        /** Срок закончился с долгом — предупреждение. */
        WARNED,
        /** Просрочка дольше {@link #PENALTY_DAYS} — штраф репутации. */
        PENALIZED,
        /** {@link #EXPEL_STRIKES} сроков подряд с долгом — исключение. */
        EXPELLED
    }

    /** Запись после проверки и события по порядку. */
    public record Step(Due due, List<Event> events) {
        public Step { events = List.copyOf(events); }
    }

    /**
     * Проверка записи на сегодня с налогом за срок {@code amount} изумрудов ({@link Bill#total}). На границе срока: долг становится просроченным (предупреждение,
     * второй такой срок подряд — исключение), срок без долга обнуляет счёт, затем начисляется налог нового срока. Внутри
     * срока: просрочка дольше {@link #PENALTY_DAYS} дня — однократный штраф. День из «прошлого» (откат времени мира)
     * переводит запись на текущий срок без начисления.
     */
    public static Step advance(Due due, long today, int amount) {
        Objects.requireNonNull(due, "due");
        long now = period(today);
        var events = new ArrayList<Event>();
        if (now < due.period()) return new Step(new Due(due.id(), now, due.owed(), due.arrears(), due.strikes(), -1, due.penalized(), due.change()), events);
        var next = due;
        if (now > due.period()) {
            int unpaid = due.outstanding();
            if (unpaid > 0) {
                int strikes = due.strikes() + 1;
                next = new Due(due.id(), now, 0, unpaid, strikes, today, false, due.change());
                events.add(strikes >= EXPEL_STRIKES ? Event.EXPELLED : Event.WARNED);
                if (strikes >= EXPEL_STRIKES) return new Step(next, events);
            } else {
                next = new Due(due.id(), now, 0, 0, 0, -1, false, due.change());
            }
            int value = Math.max(0, amount);
            if (value > 0) {
                next = new Due(next.id(), now, value, next.arrears(), next.strikes(), next.overdue(), next.penalized(), next.change());
                events.add(Event.ASSESSED);
            }
        }
        if (next.arrears() > 0 && next.overdue() >= 0 && !next.penalized() && today - next.overdue() >= PENALTY_DAYS) {
            next = new Due(next.id(), next.period(), next.owed(), next.arrears(), next.strikes(), next.overdue(), true, next.change());
            events.add(Event.PENALIZED);
        }
        return new Step(next, events);
    }

    /** Доли изумруда за {@code count} предметов со стопкой {@code maxStack} по цене покупки прилавка (P5). */
    public static long units(long count, int maxStack) {
        if (count <= 0) return 0;
        long per = UNITS / MarketPlan.buyBatch(maxStack);
        return count > Long.MAX_VALUE / per ? Long.MAX_VALUE : count * per;
    }

    /** Итог сдачи ресурсов в счёт налога: запись и сколько изумрудов долга закрыто. */
    public record Credit(Due due, int paid) {}

    /**
     * Сдача ресурсов в счёт налога: доли копятся, каждый целый изумруд закрывает изумруд долга. Без долга сдача налог не
     * закрывает и доли не копит (не предоплата).
     */
    public static Credit credit(Due due, long units) {
        Objects.requireNonNull(due, "due");
        if (units <= 0 || due.outstanding() <= 0) return new Credit(due, 0);
        long total = units >= Long.MAX_VALUE - due.change() ? Long.MAX_VALUE : due.change() + units;
        int paid = (int) Math.min(due.outstanding(), total / UNITS);
        var next = due.pay(paid);
        long change = next.outstanding() > 0 ? total - paid * UNITS : 0;
        if (change >= UNITS) change = UNITS - 1;
        return new Credit(new Due(next.id(), next.period(), next.owed(), next.arrears(), next.strikes(), next.overdue(), next.penalized(), change), paid);
    }

    /**
     * Налоговая книга деревни: ставка, заданная мэром-игроком или оператором (пусто — правило мэра-жителя), записи членов и
     * долги вышедших ({@link Former}: свежие первыми, не больше {@link #MAX_FORMER}).
     */
    public record Book(Optional<Integer> rate, List<Due> dues, List<Former> former) {
        public static final Book EMPTY = new Book(Optional.empty(), List.of());

        public Book {
            Objects.requireNonNull(rate, "rate");
            rate = rate.map(Taxation::clamp);
            var ids = new HashSet<UUID>();
            var list = new ArrayList<Due>();
            for (var due : dues) if (ids.add(due.id()) && list.size() < Membership.MAX_MEMBERS) list.add(due);
            list.sort(java.util.Comparator.comparing(Due::id));
            dues = List.copyOf(list);
            var away = new ArrayList<Former>();
            for (var entry : former) if (ids.add(entry.due().id())) away.add(entry);
            away.sort(java.util.Comparator.comparingLong(Former::left).reversed().thenComparing(entry -> entry.due().id()));
            former = List.copyOf(away.subList(0, Math.min(away.size(), MAX_FORMER)));
        }

        public Book(Optional<Integer> rate, List<Due> dues) { this(rate, dues, List.of()); }

        public Optional<Due> due(UUID id) { return dues.stream().filter(due -> due.id().equals(id)).findFirst(); }

        public Book with(Due due) {
            var list = new ArrayList<>(dues.stream().filter(other -> !other.id().equals(due.id())).toList());
            list.add(due);
            return new Book(rate, list, former);
        }

        public Book withRate(Optional<Integer> value) { return new Book(value, dues, former); }

        /** Запись члена уходит из книги {@code today}; долг остаётся среди вышедших (см. {@link #retain}). */
        public Book depart(Due due, long today) {
            var list = dues.stream().filter(other -> !other.id().equals(due.id())).toList();
            var away = new ArrayList<>(former);
            if (due.outstanding() > 0) away.add(new Former(due, today));
            return new Book(rate, list, away);
        }

        /**
         * Книга для членов {@code members} на день {@code today}: записи не-членов с долгом уходят к вышедшим, вернувшиеся члены
         * получают свою запись обратно ({@link Due#rejoin}), долги вышедших старше {@link #FORMER_DAYS} дней прощаются.
         */
        public Book retain(Set<UUID> members, long today) {
            var kept = new ArrayList<Due>();
            var away = new ArrayList<Former>();
            for (var entry : former) {
                if (today - entry.left() > FORMER_DAYS) continue;
                if (members.contains(entry.due().id())) kept.add(entry.due().rejoin(today));
                else away.add(entry);
            }
            for (var due : dues) {
                if (members.contains(due.id())) kept.add(due);
                else if (due.outstanding() > 0) away.add(new Former(due, today));
            }
            return new Book(rate, kept, away);
        }

        public boolean isEmpty() { return rate.isEmpty() && dues.isEmpty() && former.isEmpty(); }
    }
}
