package net.aulcolonies.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Время подсистем мода в серверном тике (монотонное {@link System#nanoTime}) за окна по {@link #WINDOW} тиков: сумма и
 * максимум за тик в текущем и последнем закрытом окне. Для {@code /aul debug perf}; не результат профилирования
 * без описания сценария.
 */
public final class PerfMetrics {
    public static final int WINDOW = 1200;

    /** Итог подсистемы за окно: суммарное время, максимум за один тик и число тиков окна. */
    public record Stat(long totalNanos, long maxNanos, int ticks) {
        public double averageMillis() { return ticks == 0 ? 0 : totalNanos / 1_000_000.0 / ticks; }
        public double maxMillis() { return maxNanos / 1_000_000.0; }
    }

    private final LongSupplier clock;
    private final Map<String, long[]> current = new LinkedHashMap<>();
    private Map<String, Stat> last = Map.of();
    private int ticks;

    public PerfMetrics() { this(System::nanoTime); }

    PerfMetrics(LongSupplier clock) { this.clock = clock; }

    /** Выполняет шаг подсистемы и учитывает его время. */
    public void measure(String subsystem, Runnable step) {
        long start = clock.getAsLong();
        try {
            step.run();
        } finally {
            long spent = Math.max(0, clock.getAsLong() - start);
            var slot = current.computeIfAbsent(subsystem, ignored -> new long[2]);
            slot[0] += spent;
            slot[1] = Math.max(slot[1], spent);
        }
    }

    /** Конец серверного тика: окно закрывается каждые {@link #WINDOW} тиков. */
    public void endTick() {
        if (++ticks < WINDOW) return;
        var closed = new LinkedHashMap<String, Stat>();
        current.forEach((name, slot) -> closed.put(name, new Stat(slot[0], slot[1], ticks)));
        // Порядок подсистем — как в тике (Map.copyOf его не сохраняет).
        last = java.util.Collections.unmodifiableMap(closed);
        current.clear();
        ticks = 0;
    }

    /** Последнее закрытое окно; пусто, пока не прошло {@link #WINDOW} тиков. */
    public Map<String, Stat> last() { return last; }

    /** Текущее незакрытое окно. */
    public Map<String, Stat> current() {
        var result = new LinkedHashMap<String, Stat>();
        current.forEach((name, slot) -> result.put(name, new Stat(slot[0], slot[1], Math.max(1, ticks))));
        return result;
    }
}
