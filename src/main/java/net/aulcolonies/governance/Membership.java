package net.aulcolonies.governance;

import net.aulcolonies.economy.WorkOrder;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Членство игроков в деревне и их заказы работы (G2, docs/GOVERNANCE_PLAN.md). Чистые правила без классов Minecraft:
 * список членов по UUID ({@link Roster}), стаж для кандидатуры, выбор заказа с доски поселения для игрока ({@link #offer}),
 * захват заказа одним игроком ({@link Claim}), сколько можно принять при сдаче ({@link #accept}) и истечение заявки.
 *
 * <p>Идея захвата — {@code WorkManager} MineColonies (заказ с отметкой «кем захвачен» и снятие захвата, когда исполнителя
 * больше нет); код свой. Дни — номера игровых дней {@code gameTime / 24000}.
 */
public final class Membership {
    /** Предел членов-игроков на деревню. */
    public static final int MAX_MEMBERS = 64;
    /** Сколько полных игровых дней членства нужно, чтобы баллотироваться (защита от вторых аккаунтов). */
    public static final long CANDIDATE_DAYS = 1;
    /** Заявка без сдачи дольше стольких игровых дней освобождается. */
    public static final long CLAIM_DAYS = 2;
    /** Наибольшая заявка игрока: одна стопка. */
    public static final int MAX_CLAIM = 64;
    /** Предел длины имени игрока в списке. */
    public static final int MAX_NAME = 32;

    private Membership() {}

    /**
     * Заказ, захваченный игроком: ID заказа доски, предмет ({@code ItemSpec.key}: точный ID, {@code #тег} или
     * {@code @категория}), сколько взято, сколько уже сдано и день последнего
     * действия (захвата или сдачи) — от него считается {@link #CLAIM_DAYS}.
     */
    public record Claim(String order, String item, long count, long delivered, long day) {
        public Claim {
            Objects.requireNonNull(order, "order");
            Objects.requireNonNull(item, "item");
            if (order.isBlank() || item.isBlank()) throw new IllegalArgumentException("Claim order and item must not be blank");
            if (count <= 0 || count > MAX_CLAIM) throw new IllegalArgumentException("Claim count out of range: " + count);
            if (delivered < 0 || delivered > count) throw new IllegalArgumentException("Claim delivered out of range: " + delivered);
        }

        public long remaining() { return count - delivered; }

        public boolean done() { return delivered >= count; }

        /** Заявка без сдачи дольше {@link #CLAIM_DAYS} дней (или из «будущего» после отката времени мира) освобождается. */
        public boolean expired(long today) { return today - day >= CLAIM_DAYS || today < day; }

        /** Сдано ещё {@code amount}; день действия — сегодня. */
        public Claim deliver(long amount, long today) {
            if (amount <= 0 || amount > remaining()) throw new IllegalArgumentException("Delivery out of range: " + amount);
            return new Claim(order, item, count, delivered + amount, today);
        }
    }

    /** Член деревни: UUID, последнее известное имя, день вступления, вклад (сдано по заказам и выполнено заказов), заявка. */
    public record Member(UUID id, String name, long joinedDay, long delivered, int completed, Optional<Claim> claim) {
        public Member {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(claim, "claim");
            if (name.length() > MAX_NAME) name = name.substring(0, MAX_NAME);
            if (delivered < 0 || completed < 0) throw new IllegalArgumentException("Member contribution must not be negative");
        }

        public static Member joined(UUID id, String name, long day) { return new Member(id, name, day, 0, 0, Optional.empty()); }

        public Member withClaim(Optional<Claim> value) { return new Member(id, name, joinedDay, delivered, completed, value); }

        public Member withName(String value) { return new Member(id, value, joinedDay, delivered, completed, claim); }

        /** Зачесть сдачу {@code amount} предметов по заявке; выполненная заявка снимается и считается в {@link #completed}. */
        public Member credit(long amount, long today) {
            var current = claim.orElseThrow(() -> new IllegalStateException("No claim to credit"));
            var next = current.deliver(amount, today);
            return new Member(id, name, joinedDay, saturated(delivered, amount), next.done() ? completed + 1 : completed,
                    next.done() ? Optional.empty() : Optional.of(next));
        }

        /** Полных игровых дней членства на сегодня. */
        public long days(long today) { return Math.max(0, today - joinedDay); }
    }

    /** Члены деревни в порядке вступления (затем UUID): порядок детерминирован и переживает сохранение. */
    public record Roster(List<Member> members) {
        public static final Roster EMPTY = new Roster(List.of());
        private static final Comparator<Member> ORDER = Comparator.comparingLong(Member::joinedDay).thenComparing(Member::id);

        public Roster {
            var ids = new HashSet<UUID>();
            for (var member : members) {
                if (!ids.add(member.id())) throw new IllegalArgumentException("Duplicate member: " + member.id());
            }
            members = members.stream().sorted(ORDER).toList();
        }

        public Optional<Member> member(UUID id) { return members.stream().filter(member -> member.id().equals(id)).findFirst(); }

        public boolean contains(UUID id) { return member(id).isPresent(); }

        public boolean full() { return members.size() >= MAX_MEMBERS; }

        /** Добавить или заменить члена с тем же UUID. */
        public Roster with(Member member) {
            var list = new java.util.ArrayList<>(members.stream().filter(other -> !other.id().equals(member.id())).toList());
            list.add(member);
            return new Roster(list);
        }

        public Roster without(UUID id) { return new Roster(members.stream().filter(member -> !member.id().equals(id)).toList()); }

        /** ID заказов, захваченных членами (кроме {@code except}) по действующим заявкам. */
        public Set<String> claimed(long today, UUID except) {
            var result = new HashSet<String>();
            for (var member : members) {
                if (member.id().equals(except)) continue;
                member.claim().filter(claim -> !claim.expired(today)).ifPresent(claim -> result.add(claim.order()));
            }
            return result;
        }

        /** Снимает истёкшие заявки; тот же объект, если снимать нечего. */
        public Roster expire(long today) {
            if (members.stream().noneMatch(member -> member.claim().filter(claim -> claim.expired(today)).isPresent())) return this;
            return new Roster(members.stream().map(member -> member.claim().filter(claim -> claim.expired(today)).isPresent()
                    ? member.withClaim(Optional.empty()) : member).toList());
        }
    }

    /** Может ли член баллотироваться: членство не меньше {@link #CANDIDATE_DAYS} полных дней. */
    public static boolean canStand(Roster roster, UUID player, long today) {
        return roster.member(player).filter(member -> member.days(today) >= CANDIDATE_DAYS).isPresent();
    }

    /**
     * Заказ для игрока: первый в порядке доски ({@link WorkOrder#ORDER}), ещё не захваченный другим членом. Подходят
     * заказы любой профессии, в том числе ремесленные (игрок может сделать предмет сам) и заказы тега или категории.
     */
    public static Optional<WorkOrder> offer(Collection<WorkOrder> board, Set<String> taken) {
        return board.stream().filter(order -> !taken.contains(order.id())).sorted(WorkOrder.ORDER).findFirst();
    }

    /** Заявка на заказ: не больше {@link #MAX_CLAIM} предметов. */
    public static Claim claim(WorkOrder order, long today) {
        return new Claim(order.id(), order.item().key(), Math.min(order.count(), MAX_CLAIM), 0, today);
    }

    /**
     * Сколько предметов принять при сдаче: не больше остатка заявки, текущей нужды заказа на доске ({@code boardCount};
     * план пересчитывает её по складу, и сделанное жителями её уменьшает) и того, что есть у игрока. Так одну и ту же нужду
     * нельзя закрыть дважды.
     */
    public static long accept(Claim claim, long boardCount, long available) {
        return Math.max(0, Math.min(claim.remaining(), Math.min(boardCount, available)));
    }

    /** Заявка ещё нужна: заказ с тем же ID и тем же предметом ({@code ItemSpec.key}) есть на доске. */
    public static Optional<WorkOrder> current(Claim claim, Collection<WorkOrder> board) {
        return board.stream().filter(order -> order.id().equals(claim.order()) && order.item().key().equals(claim.item())).findFirst();
    }

    private static long saturated(long a, long b) {
        long sum = a + b;
        return ((a ^ sum) & (b ^ sum)) < 0 ? Long.MAX_VALUE : sum;
    }
}
