package net.aulcolonies.economy;

import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * Резервы одной задачи (владелец {@code task:*}) поверх общего {@link ReservationLedger}. API журнала не расширяется:
 * задача доводит свои резервы до нужного количества и при выдаче со склада не трогает чужие резервы.
 */
public final class TaskReservations {
    private TaskReservations() {}

    /**
     * Доводит резервы владельца до {@code want} (не больше свободного остатка). Лишние резервы снимаются, в том числе
     * по предметам, которых больше нет в {@code want}. {@code placeholder} даёт владельца резерва потребности, которой
     * эта же задача сообщила о нехватке ({@code need:construction/...}); такой резерв переходит задаче, а не удваивается.
     * @return сколько каждого предмета не удалось зарезервировать; пусто, если всего хватает
     */
    public static Map<String, Long> sync(ReservationLedger ledger, String owner, int priority, Map<String, Long> want,
                                         Map<String, Long> stock, Function<String, String> placeholder) {
        Objects.requireNonNull(ledger, "ledger");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(want, "want");
        Objects.requireNonNull(stock, "stock");
        Objects.requireNonNull(placeholder, "placeholder");
        var items = new TreeSet<>(want.keySet());
        for (var entry : ledger.reservations()) if (entry.owner().equals(owner)) items.add(entry.itemId());
        var missing = new TreeMap<String, Long>();
        for (var item : items) {
            ledger.find(placeholder.apply(item), item).ifPresent(entry -> ledger.release(entry.id()));
            long target = Math.max(0, want.getOrDefault(item, 0L));
            var own = ledger.find(owner, item);
            long current = own.map(Reservation::count).orElse(0L);
            if (current > target) ledger.reduce(own.orElseThrow().id(), current - target);
            else if (current < target) current += ledger.reserve(owner, priority, item, target - current, stock);
            if (current < target) missing.put(item, target - current);
        }
        return missing;
    }

    /**
     * Сколько предметов задача может забрать из одного контейнера: не больше нужного, лежащего в контейнере и
     * общего остатка за вычетом чужих резервов. Свои резервы этой формулой не ограничиваются.
     */
    public static long withdrawable(long want, long inContainer, long stockTotal, long reservedByOthers) {
        return Math.max(0, Math.min(Math.min(want, inContainer), stockTotal - reservedByOthers));
    }

    /** Чужие резервы предмета: всё, кроме владельца задачи и её резерва-заглушки потребности. */
    public static long reservedByOthers(ReservationLedger ledger, String owner, String placeholderOwner, String itemId) {
        long own = ledger.find(owner, itemId).map(Reservation::count).orElse(0L)
                + ledger.find(placeholderOwner, itemId).map(Reservation::count).orElse(0L);
        return Math.max(0, ledger.reserved(itemId) - own);
    }

    /** Снимает с резерва задачи фактически забранное; возвращает снятое количество. */
    public static long consume(ReservationLedger ledger, String owner, String itemId, long taken) {
        if (taken <= 0) return 0;
        return ledger.find(owner, itemId).map(entry -> ledger.reduce(entry.id(), taken)).orElse(0L);
    }
}
