package net.aulcolonies.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Метрики времени подсистем с фальшивыми часами: окна по WINDOW тиков, суммы, максимум и средние. */
class PerfMetricsTest {
    private static final long MS = 1_000_000L;

    private final long[] now = {1_000};
    private final PerfMetrics metrics = new PerfMetrics(() -> now[0]);

    private void spend(String subsystem, long nanos) {
        metrics.measure(subsystem, () -> now[0] += nanos);
    }

    private void tick(int count) {
        for (int i = 0; i < count; i++) metrics.endTick();
    }

    @Test void windowClosesExactlyOnWindowTicks() {
        spend("a", MS);
        tick(PerfMetrics.WINDOW - 1);
        assertTrue(metrics.last().isEmpty(), "Window is not closed yet");
        metrics.endTick();
        assertEquals(1, metrics.last().size());
        assertTrue(metrics.current().isEmpty(), "The new window starts empty");
    }

    @Test void windowSizeIsTwelveHundredTicks() {
        assertEquals(1200, PerfMetrics.WINDOW);
    }

    @Test void sumMaxAndAverageOverTheWindow() {
        for (int t = 0; t < PerfMetrics.WINDOW; t++) {
            spend("a", t == 5 ? 10 * MS : MS);
            metrics.endTick();
        }
        var stat = metrics.last().get("a");
        assertEquals(1199 * MS + 10 * MS, stat.totalNanos());
        assertEquals(10 * MS, stat.maxNanos());
        assertEquals(PerfMetrics.WINDOW, stat.ticks());
        assertEquals(10.0, stat.maxMillis(), 1e-9);
        assertEquals(1209.0 / 1200.0, stat.averageMillis(), 1e-9);
    }

    @Test void severalMeasurementsInOneTickAddUpAndMaxIsPerMeasurement() {
        spend("a", 2 * MS);
        spend("a", 3 * MS);
        var current = metrics.current().get("a");
        assertEquals(5 * MS, current.totalNanos());
        assertEquals(3 * MS, current.maxNanos(), "Max is the longest single step");
    }

    @Test void subsystemsAreTrackedSeparately() {
        spend("a", MS);
        spend("b", 4 * MS);
        spend("a", MS);
        var current = metrics.current();
        assertEquals(2 * MS, current.get("a").totalNanos());
        assertEquals(4 * MS, current.get("b").totalNanos());
        assertEquals(java.util.List.of("a", "b"), java.util.List.copyOf(current.keySet()), "Insertion order is kept in the current window");
    }

    @Test void subsystemThatRanRarelyIsAveragedOverAllTicks() {
        spend("rare", 1200 * MS);
        tick(PerfMetrics.WINDOW);
        var stat = metrics.last().get("rare");
        assertEquals(PerfMetrics.WINDOW, stat.ticks());
        assertEquals(1.0, stat.averageMillis(), 1e-9);
        assertEquals(1200.0, stat.maxMillis(), 1e-9);
    }

    @Test void currentWindowUsesElapsedTicksWithAMinimumOfOne() {
        spend("a", 6 * MS);
        assertEquals(1, metrics.current().get("a").ticks(), "Before any tick ends the divisor is one");
        assertEquals(6.0, metrics.current().get("a").averageMillis(), 1e-9);
        tick(3);
        assertEquals(3, metrics.current().get("a").ticks());
        assertEquals(2.0, metrics.current().get("a").averageMillis(), 1e-9);
    }

    @Test void nextWindowReplacesLastAndStartsFromZero() {
        spend("a", 5 * MS);
        tick(PerfMetrics.WINDOW);
        assertEquals(5 * MS, metrics.last().get("a").totalNanos());
        spend("b", 2 * MS);
        tick(PerfMetrics.WINDOW);
        assertEquals(java.util.Set.of("b"), metrics.last().keySet(), "Subsystem from the previous window is gone");
        assertEquals(2 * MS, metrics.last().get("b").totalNanos());
    }

    @Test void lastIsASnapshotNotAffectedByLaterWork() {
        spend("a", MS);
        tick(PerfMetrics.WINDOW);
        var snapshot = metrics.last();
        spend("a", 100 * MS);
        assertEquals(MS, snapshot.get("a").totalNanos());
        assertEquals(MS, metrics.last().get("a").totalNanos());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.put("x", null));
    }

    @Test void clockGoingBackwardsCountsAsZero() {
        metrics.measure("a", () -> now[0] -= 500);
        var stat = metrics.current().get("a");
        assertEquals(0, stat.totalNanos());
        assertEquals(0, stat.maxNanos());
    }

    @Test void failedStepStillCountsAndPropagates() {
        assertThrows(IllegalStateException.class, () -> metrics.measure("a", () -> {
            now[0] += 7 * MS;
            throw new IllegalStateException("boom");
        }));
        assertEquals(7 * MS, metrics.current().get("a").totalNanos());
    }

    @Test void emptyStatAveragesToZero() {
        var stat = new PerfMetrics.Stat(0, 0, 0);
        assertEquals(0.0, stat.averageMillis());
        assertEquals(0.0, stat.maxMillis());
    }

    @Test void publicConstructorUsesTheRealClock() {
        var real = new PerfMetrics();
        var ran = new boolean[1];
        real.measure("x", () -> ran[0] = true);
        assertTrue(ran[0]);
        assertTrue(real.current().get("x").totalNanos() >= 0);
    }
}
