package net.aulcolonies.village;

import java.util.Objects;

/**
 * Расписание схода жителей (B5): один сход в игровой день, в дневное окно {@link #EARLIEST}–{@link #LATEST_END} тиков
 * дня. Начало и длительность ({@link #MIN_TICKS}–{@link #MAX_TICKS}) выводятся смешиванием битов UUID деревни и номера
 * дня, без генератора случайных чисел: время различается по дням и деревням и одинаково после рестарта, поэтому
 * сохранять расписание не нужно. Время — ванильное время суток ({@code getDayTime}), как у распорядка жителей.
 *
 * @param day   номер дня ({@code dayTime / 24000})
 * @param start время суток начала, абсолютное ({@code day * 24000 + …})
 * @param end   время суток конца, исключительно
 */
public record AssemblySchedule(long day, long start, long end) {
    public static final long DAY_TICKS = 24_000;
    /** Не раньше начала ванильной работы (2000): утром жители встают и расходятся по рабочим местам. */
    public static final long EARLIEST = 2_000;
    /** Сход заканчивается до конца рабочего дня мода ({@code CitizenJob.WORK_DAY_END} = 11500), чтобы вечером жители шли спать. */
    public static final long LATEST_END = 11_000;
    public static final int MIN_TICKS = 600;
    public static final int MAX_TICKS = 1_200;

    public AssemblySchedule {
        if (start < 0 || end <= start) throw new IllegalArgumentException("Bad assembly window");
    }

    /** Сход деревни {@code village} в день {@code day}. */
    public static AssemblySchedule of(VillageId village, long day) {
        Objects.requireNonNull(village, "village");
        if (day < 0) throw new IllegalArgumentException("Negative day");
        long seed = mix(village.value().getMostSignificantBits() ^ Long.rotateLeft(village.value().getLeastSignificantBits(), 29)
                ^ day * 0x9E3779B97F4A7C15L);
        int duration = MIN_TICKS + (int) Math.floorMod(seed, (long) (MAX_TICKS - MIN_TICKS + 1));
        long latestStart = LATEST_END - duration;
        long offset = EARLIEST + Math.floorMod(mix(seed ^ 0x5EED_B005L), latestStart - EARLIEST + 1);
        long start = day * DAY_TICKS + offset;
        return new AssemblySchedule(day, start, start + duration);
    }

    /** Сход деревни на сутки, в которые попадает время {@code dayTime}. */
    public static AssemblySchedule at(VillageId village, long dayTime) {
        return of(village, Math.floorDiv(Math.max(0, dayTime), DAY_TICKS));
    }

    /** Время суток {@code dayTime} внутри окна схода. */
    public boolean active(long dayTime) { return dayTime >= start && dayTime < end; }

    /** Начало и конец внутри суток (0–23999), для вывода. */
    public long startOfDay() { return start - day * DAY_TICKS; }

    public long endOfDay() { return end - day * DAY_TICKS; }

    /** Финализатор SplitMix64: хорошо перемешивает соседние номера дней. */
    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
