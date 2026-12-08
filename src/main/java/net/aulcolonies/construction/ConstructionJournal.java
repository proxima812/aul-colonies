package net.aulcolonies.construction;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Открытые стройки поселений (идёт или приостановлена), по одной на поселение. В сохраняемом варианте принадлежит
 * единому SavedData: {@code onChange} помечает его изменённым только при фактическом изменении набора строек.
 * Хранится только задание стройки; прогресс каждый раз читается из мира, а резерв материалов — в журнале резервов.
 */
public final class ConstructionJournal {
    public static final int MAX_SITES = 4096;
    public static final int MAX_ID_LENGTH = 256;

    /** Задание стройки: поселение, измерение, чертёж, северо-западный нижний угол и преобразование. */
    public record Saved(UUID village, String dimension, String blueprint, int x, int y, int z, int turns, boolean mirror) {
        public Saved {
            Objects.requireNonNull(village, "village");
            if (!validId(dimension)) throw new IllegalArgumentException("Invalid construction dimension");
            if (!validId(blueprint)) throw new IllegalArgumentException("Invalid construction blueprint");
            if (turns < 0 || turns > 3) throw new IllegalArgumentException("Invalid construction rotation");
        }

        public BlueprintTransform transform() { return new BlueprintTransform(turns, mirror); }
    }

    private final Map<UUID, Saved> sites = new TreeMap<>();
    private final Runnable onChange;
    private final boolean persistent;

    /** Журнал только в памяти сессии (тесты, защитный режим). */
    public ConstructionJournal() { this(() -> {}, false); }

    public ConstructionJournal(Runnable onChange, boolean persistent) {
        this.onChange = Objects.requireNonNull(onChange, "onChange");
        this.persistent = persistent;
    }

    /** {@code false}: стройки не попадут в файл (защитный режим или изолированная сессия). */
    public boolean persistent() { return persistent; }

    static boolean validId(String value) {
        return value != null && value.length() <= MAX_ID_LENGTH && value.matches("[a-z0-9_.-]+:[a-z0-9/._-]+");
    }

    /** Загрузка из файла; не помечает данные изменёнными. */
    public void restore(Saved saved) {
        if (sites.containsKey(saved.village())) throw new IllegalArgumentException("Duplicate village construction");
        if (sites.size() >= MAX_SITES) throw new IllegalArgumentException("Too many constructions");
        sites.put(saved.village(), saved);
    }

    /** Записывает открытую стройку поселения; повтор того же задания — не изменение. */
    public void put(Saved saved) {
        Objects.requireNonNull(saved, "saved");
        if (saved.equals(sites.get(saved.village()))) return;
        if (!sites.containsKey(saved.village()) && sites.size() >= MAX_SITES) throw new IllegalStateException("Too many constructions");
        sites.put(saved.village(), saved);
        onChange.run();
    }

    /** Убирает стройку поселения (завершена или отменена); {@code true}, если она была. */
    public boolean remove(UUID village) {
        if (sites.remove(village) == null) return false;
        onChange.run();
        return true;
    }

    public Optional<Saved> get(UUID village) { return Optional.ofNullable(sites.get(village)); }

    /** Детерминированный снимок для записи: по UUID поселения. */
    public List<Saved> saved() { return List.copyOf(sites.values()); }
}
