package net.aulcolonies.economy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/**
 * Детерминированно распределяет фактические остатки между потребностями через журнал резервов.
 * Управляет только резервами с владельцем {@code need:<id>}; резервы задач не трогает и не вытесняет.
 */
public final class NeedPlanner {
    public static final String OWNER_PREFIX = "need:";

    /** Сколько зарезервировано за потребностью и сколько ещё не хватает. */
    public record NeedStatus(Need need, long reserved, long missing) {}

    public record Result(List<NeedStatus> needs, List<ReservationLedger.Trim> trims) {
        public Result {
            needs = List.copyOf(needs);
            trims = List.copyOf(trims);
        }
    }

    private NeedPlanner() {}

    /**
     * 1) сверка журнала с остатками (урезание, без минуса); 2) снятие резервов исчезнувших потребностей и
     * лишка сверх нормы; 3) выделение свободного остатка по {@link Need#ORDER}; 4) недостающее забирается
     * только у потребностей со строго меньшим приоритетом.
     */
    public static Result plan(List<Need> needs, Map<String, Long> stock, ReservationLedger ledger) {
        return plan(needs, stock, ledger, true);
    }

    /**
     * {@code stockComplete=false}: часть складов не загружена и остатки известны не полностью. Тогда
     * сверка и вытеснение не выполняются (резервы не урезаются по неполным данным), а потребности только
     * добирают свободное из известной части остатков.
     */
    public static Result plan(List<Need> needs, Map<String, Long> stock, ReservationLedger ledger, boolean stockComplete) {
        Objects.requireNonNull(needs, "needs");
        Objects.requireNonNull(stock, "stock");
        Objects.requireNonNull(ledger, "ledger");
        var byOwner = new HashMap<String, Need>();
        for (var need : needs) {
            if (byOwner.put(need.owner(), need) != null) throw new IllegalArgumentException("Duplicate need: " + need.id());
        }
        var trims = stockComplete ? ledger.reconcile(stock) : List.<ReservationLedger.Trim>of();
        for (var entry : ledger.reservations()) {
            if (!entry.owner().startsWith(OWNER_PREFIX)) continue;
            var need = byOwner.get(entry.owner());
            if (need == null || !need.filter().test(entry.itemId())) ledger.release(entry.id());
        }
        var ordered = new ArrayList<>(needs);
        ordered.sort(Need.ORDER);
        for (var need : ordered) {
            ledger.reprioritize(need.owner(), need.priority());
            shrink(ledger, need);
        }
        var items = new TreeSet<>(stock.keySet());
        var statuses = new ArrayList<NeedStatus>();
        for (var need : ordered) {
            long remaining = need.count() - ledger.reservedBy(need.owner());
            for (var item : items) {
                if (remaining <= 0) break;
                if (need.filter().test(item) && ledger.free(item, stock) > 0) {
                    remaining -= ledger.reserve(need.owner(), need.priority(), item, remaining, stock);
                }
            }
            if (remaining > 0 && stockComplete) remaining -= preempt(ledger, need, remaining, stock);
            long reserved = ledger.reservedBy(need.owner());
            statuses.add(new NeedStatus(need, reserved, Math.max(0, need.count() - reserved)));
        }
        return new Result(statuses, trims);
    }

    private static void shrink(ReservationLedger ledger, Need need) {
        long excess = ledger.reservedBy(need.owner()) - need.count();
        if (excess <= 0) return;
        var own = new ArrayList<>(ledger.reservations().stream().filter(entry -> entry.owner().equals(need.owner())).toList());
        own.sort(Reservation.TRIM_ORDER);
        for (var entry : own) {
            if (excess == 0) break;
            excess -= ledger.reduce(entry.id(), excess);
        }
    }

    private static long preempt(ReservationLedger ledger, Need need, long remaining, Map<String, Long> stock) {
        var victims = new ArrayList<>(ledger.reservations().stream()
                .filter(entry -> entry.owner().startsWith(OWNER_PREFIX) && entry.priority() < need.priority()
                        && need.filter().test(entry.itemId())).toList());
        victims.sort(Reservation.TRIM_ORDER);
        long taken = 0;
        for (var victim : victims) {
            if (taken == remaining) break;
            long moved = ledger.reduce(victim.id(), remaining - taken);
            // После reconcile сумма резервов не больше остатка, поэтому снятое сразу свободно.
            taken += ledger.reserve(need.owner(), need.priority(), victim.itemId(), moved, stock);
        }
        return taken;
    }
}
