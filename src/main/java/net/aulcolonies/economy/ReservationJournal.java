package net.aulcolonies.economy;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Журналы резервов всех поселений сервера. В сохраняемом варианте принадлежит единому SavedData:
 * {@code onChange} помечает его изменённым только при фактической смене резервов задач или счётчика ID.
 * Восстановленные из файла резервы считаются непроверенными, пока не пройдёт сверка с доступными складами.
 */
public final class ReservationJournal {
    public static final int MAX_PER_VILLAGE = 10_000;
    public static final int MAX_OWNER_LENGTH = 256;

    /** Сохраняемая часть журнала одного поселения. */
    public record Saved(UUID village, long nextId, List<Reservation> reservations) {
        public Saved {
            Objects.requireNonNull(village, "village");
            reservations = List.copyOf(reservations);
        }
    }

    private final Map<UUID, ReservationLedger> ledgers = new TreeMap<>();
    private final Set<UUID> unverified = new TreeSet<>();
    private final Runnable onChange;
    private final boolean persistent;

    /** Журнал только в памяти сессии (тесты, защитный режим). */
    public ReservationJournal() { this(() -> {}, false); }

    public ReservationJournal(Runnable onChange, boolean persistent) {
        this.onChange = Objects.requireNonNull(onChange, "onChange");
        this.persistent = persistent;
    }

    /** {@code false}: резервы не попадут в файл (защитный режим или изолированная сессия). */
    public boolean persistent() { return persistent; }

    public ReservationLedger ledger(UUID village) {
        return ledgers.computeIfAbsent(Objects.requireNonNull(village, "village"), ignored -> new ReservationLedger(onChange));
    }

    /** Загрузка из файла; не помечает данные изменёнными. Непустой журнал ждёт сверки. */
    public void restore(Saved saved) {
        if (ledgers.containsKey(saved.village())) throw new IllegalArgumentException("Duplicate village reservations");
        if (saved.reservations().size() > MAX_PER_VILLAGE) throw new IllegalArgumentException("Too many reservations");
        ledgers.put(saved.village(), ReservationLedger.restore(saved.nextId(), saved.reservations(), onChange));
        if (!saved.reservations().isEmpty()) unverified.add(saved.village());
    }

    /** Поселения с восстановленными резервами, ещё не сверенными с фактическими остатками, по UUID. */
    public List<UUID> unverified() { return List.copyOf(unverified); }

    /** Отмечает сверку выполненной; возвращает {@code true}, если поселение её ждало. */
    public boolean verified(UUID village) { return unverified.remove(village); }

    /**
     * Детерминированный снимок для записи: поселения по UUID, резервы по ID. Журналы, которые ни разу
     * не выдавали ID, пропускаются; счётчик пишется и без резервов, чтобы ID не повторялись.
     */
    public List<Saved> saved() {
        return ledgers.entrySet().stream()
                .filter(entry -> entry.getValue().nextId() > 1 || !entry.getValue().persistentReservations().isEmpty())
                .map(entry -> new Saved(entry.getKey(), entry.getValue().nextId(), entry.getValue().persistentReservations()))
                .toList();
    }
}
