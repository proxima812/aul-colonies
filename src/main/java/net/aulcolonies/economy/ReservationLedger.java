package net.aulcolonies.economy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Журнал резервов одного поселения поверх фактических остатков. Остатки передаются при каждом вызове,
 * потому что источник истины — реальные контейнеры, а не журнал. Не потокобезопасен: серверный поток.
 * Резервы задач (владелец не {@code need:*}) и счётчик ID сохраняются через {@link ReservationJournal};
 * резервы потребностей — производные данные {@link NeedPlanner} и пересчитываются после рестарта.
 */
public final class ReservationLedger {
    /** Изменение резерва после сверки: {@code after == 0} означает удаление. */
    public record Trim(Reservation before, long after) {}

    private final TreeMap<Long, Reservation> entries = new TreeMap<>();
    private final Runnable onPersistentChange;
    private long nextId = 1;

    public ReservationLedger() { this(() -> {}); }

    /**
     * @param onPersistentChange вызывается только при фактическом изменении сохраняемого состояния:
     *     резервов задач или счётчика ID (выдача нового ID любому владельцу, в том числе {@code need:*})
     */
    public ReservationLedger(Runnable onPersistentChange) {
        this.onPersistentChange = Objects.requireNonNull(onPersistentChange, "onPersistentChange");
    }

    /** Сохраняемый владелец: всё, кроме производных резервов потребностей {@code need:*}. */
    public static boolean persistent(String owner) { return !owner.startsWith(NeedPlanner.OWNER_PREFIX); }

    /**
     * Восстанавливает журнал из сохранения без вызова обработчика изменений. Записи должны быть
     * сохраняемыми, с уникальными ID меньше {@code nextId} и уникальной парой владелец+предмет.
     */
    public static ReservationLedger restore(long nextId, List<Reservation> saved, Runnable onPersistentChange) {
        var ledger = new ReservationLedger(onPersistentChange);
        if (nextId < 1 || nextId == Long.MAX_VALUE) throw new IllegalArgumentException("Invalid next reservation ID");
        var pairs = new java.util.HashSet<List<String>>();
        for (var entry : saved) {
            if (entry.id() < 1 || entry.id() >= nextId) throw new IllegalArgumentException("Reservation ID outside counter");
            if (!persistent(entry.owner())) throw new IllegalArgumentException("Need reservations are not saved");
            if (!pairs.add(List.of(entry.owner(), entry.itemId()))) throw new IllegalArgumentException("Duplicate owner/item reservation");
            if (ledger.entries.put(entry.id(), entry) != null) throw new IllegalArgumentException("Duplicate reservation ID");
        }
        ledger.nextId = nextId;
        return ledger;
    }

    /** Следующий выдаваемый ID; сохраняется, чтобы ID не повторялись после рестарта. */
    public long nextId() { return nextId; }

    /** Сохраняемые резервы по возрастанию ID (= порядку создания). */
    public List<Reservation> persistentReservations() {
        return entries.values().stream().filter(entry -> persistent(entry.owner())).toList();
    }

    private void changed(String owner) { if (persistent(owner)) onPersistentChange.run(); }

    /**
     * Резервирует не больше свободного остатка: {@code stock - уже зарезервировано}, но не меньше нуля.
     * Резерв того же владельца на тот же предмет увеличивается, а приоритет обновляется.
     * @return фактически добавленное количество (0, если свободного нет)
     */
    public long reserve(String owner, int priority, String itemId, long requested, Map<String, Long> stock) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(itemId, "itemId");
        Objects.requireNonNull(stock, "stock");
        if (requested <= 0) throw new IllegalArgumentException("Requested count must be positive");
        long granted = Math.min(requested, free(itemId, stock));
        if (granted == 0) return 0;
        var existing = find(owner, itemId);
        if (existing.isPresent()) {
            var current = existing.get();
            entries.put(current.id(), new Reservation(current.id(), owner, itemId, current.count() + granted, priority));
            changed(owner);
        } else {
            if (nextId == Long.MAX_VALUE) throw new IllegalStateException("Reservation ID counter exhausted");
            long id = nextId++;
            entries.put(id, new Reservation(id, owner, itemId, granted, priority));
            // Счётчик сохраняется: новый ID меняет сохраняемое состояние даже для резерва потребности.
            onPersistentChange.run();
        }
        return granted;
    }

    /** Свободный остаток предмета; расхождение (резерв больше остатка) даёт 0, а не минус. */
    public long free(String itemId, Map<String, Long> stock) {
        long actual = Math.max(0, stock.getOrDefault(itemId, 0L));
        return Math.max(0, actual - reserved(itemId));
    }

    public long reserved(String itemId) {
        long total = 0;
        for (var entry : entries.values()) if (entry.itemId().equals(itemId)) total += entry.count();
        return total;
    }

    public long reservedBy(String owner) {
        long total = 0;
        for (var entry : entries.values()) if (entry.owner().equals(owner)) total += entry.count();
        return total;
    }

    public boolean release(long id) {
        var removed = entries.remove(id);
        if (removed != null) changed(removed.owner());
        return removed != null;
    }

    /** Освобождает все резервы владельца, например при завершении или отмене задачи. */
    public long releaseOwner(String owner) {
        long released = 0;
        var iterator = entries.values().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (entry.owner().equals(owner)) { released += entry.count(); iterator.remove(); }
        }
        if (released > 0) changed(owner);
        return released;
    }

    /** Уменьшает резерв на {@code amount} (не ниже нуля); возвращает фактически снятое количество. */
    public long reduce(long id, long amount) {
        if (amount < 0) throw new IllegalArgumentException("Amount cannot be negative");
        var entry = entries.get(id);
        if (entry == null || amount == 0) return 0;
        long removed = Math.min(amount, entry.count());
        if (removed == entry.count()) entries.remove(id);
        else entries.put(id, entry.withCount(entry.count() - removed));
        changed(entry.owner());
        return removed;
    }

    /**
     * Повторная сверка с фактическими остатками. Для каждого предмета, где резервов больше, чем есть,
     * резервы урезаются в порядке {@link Reservation#TRIM_ORDER} до совпадения суммы с остатком.
     */
    public List<Trim> reconcile(Map<String, Long> stock) {
        Objects.requireNonNull(stock, "stock");
        var byItem = new TreeMap<String, List<Reservation>>();
        for (var entry : entries.values()) byItem.computeIfAbsent(entry.itemId(), ignored -> new ArrayList<>()).add(entry);
        var trims = new ArrayList<Trim>();
        for (var item : byItem.entrySet()) {
            long actual = Math.max(0, stock.getOrDefault(item.getKey(), 0L));
            long excess = item.getValue().stream().mapToLong(Reservation::count).sum() - actual;
            if (excess <= 0) continue;
            var order = new ArrayList<>(item.getValue());
            order.sort(Reservation.TRIM_ORDER);
            for (var entry : order) {
                if (excess == 0) break;
                long removed = reduce(entry.id(), excess);
                excess -= removed;
                trims.add(new Trim(entry, entry.count() - removed));
            }
        }
        return List.copyOf(trims);
    }

    public Optional<Reservation> find(String owner, String itemId) {
        return entries.values().stream().filter(entry -> entry.owner().equals(owner) && entry.itemId().equals(itemId)).findFirst();
    }

    /** Снимок по возрастанию ID. */
    public List<Reservation> reservations() { return List.copyOf(entries.values()); }

    /** Сумма резервов по предметам, отсортированная по ID предмета. */
    public Map<String, Long> totals() {
        var result = new TreeMap<String, Long>();
        for (var entry : entries.values()) result.merge(entry.itemId(), entry.count(), Long::sum);
        return result;
    }

    /** Меняет приоритет всех резервов владельца, не меняя количества. */
    public void reprioritize(String owner, int priority) {
        for (var entry : List.copyOf(entries.values())) {
            if (entry.owner().equals(owner) && entry.priority() != priority) {
                entries.put(entry.id(), new Reservation(entry.id(), owner, entry.itemId(), entry.count(), priority));
                changed(owner);
            }
        }
    }
}
