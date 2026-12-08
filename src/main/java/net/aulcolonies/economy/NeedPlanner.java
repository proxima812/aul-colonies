package net.aulcolonies.economy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

/**
 * Сверка журнала резервов и состояние потребностей поселения. Резервов потребностей нет: нормы еды и брёвен — цели
 * производства плана запросов ({@link RequestPlanner}), а нехватка строек закрывается резервом самой задачи
 * ({@link TaskReservations}). Поэтому планировщик не мешает задачам расходовать запас: он только читает свободный остаток
 * (фактический минус резервы задач) и показывает, какая часть каждой потребности им покрыта.
 */
public final class NeedPlanner {
    /** Владельцы потребностей ({@code need:food}, {@code need:construction/...}); такие резервы не сохраняются. */
    public static final String OWNER_PREFIX = "need:";

    /** Сколько потребности покрывает свободный остаток и сколько не хватает. */
    public record NeedStatus(Need need, long inStock, long missing) {}

    public record Result(List<NeedStatus> needs, List<ReservationLedger.Trim> trims) {
        public Result {
            needs = List.copyOf(needs);
            trims = List.copyOf(trims);
        }
    }

    private NeedPlanner() {}

    public static Result plan(List<Need> needs, Map<String, Long> stock, ReservationLedger ledger) {
        return plan(needs, stock, ledger, true);
    }

    /**
     * 1) При полных остатках — сверка журнала (резервы задач урезаются до фактического остатка, без минуса);
     * {@code stockComplete=false} (часть складов не загружена) — без сверки. 2) Резервы {@code need:*}, если они ещё есть,
     * снимаются: потребности больше не резервируют. 3) Свободный остаток распределяется только на бумаге: сначала нехватка
     * строек ({@link NeedKind#CONSTRUCTION}, это расход) по {@link Need#ORDER}, затем нормы — по тому, что осталось.
     * Результат — в порядке {@link Need#ORDER}.
     */
    public static Result plan(List<Need> needs, Map<String, Long> stock, ReservationLedger ledger, boolean stockComplete) {
        Objects.requireNonNull(needs, "needs");
        Objects.requireNonNull(stock, "stock");
        Objects.requireNonNull(ledger, "ledger");
        var owners = new HashSet<String>();
        for (var need : needs) {
            if (!owners.add(need.owner())) throw new IllegalArgumentException("Duplicate need: " + need.id());
        }
        var trims = stockComplete ? ledger.reconcile(stock) : List.<ReservationLedger.Trim>of();
        for (var entry : ledger.reservations()) {
            if (entry.owner().startsWith(OWNER_PREFIX)) ledger.release(entry.id());
        }
        var free = new HashMap<String, Long>();
        stock.forEach((item, count) -> free.put(item, ledger.free(item, stock)));
        var items = new TreeSet<>(stock.keySet());
        var ordered = new ArrayList<>(needs);
        ordered.sort(Need.ORDER);
        var covered = new HashMap<String, Long>();
        for (boolean norms : new boolean[]{false, true}) {
            for (var need : ordered) {
                if ((need.kind() != NeedKind.CONSTRUCTION) != norms) continue;
                long remaining = need.count();
                for (var item : items) {
                    if (remaining == 0) break;
                    if (!need.filter().test(item)) continue;
                    long take = Math.min(remaining, free.getOrDefault(item, 0L));
                    free.merge(item, -take, Long::sum);
                    remaining -= take;
                }
                covered.put(need.owner(), need.count() - remaining);
            }
        }
        var statuses = new ArrayList<NeedStatus>();
        for (var need : ordered) {
            long inStock = covered.get(need.owner());
            statuses.add(new NeedStatus(need, inStock, need.count() - inStock));
        }
        return new Result(statuses, trims);
    }
}
