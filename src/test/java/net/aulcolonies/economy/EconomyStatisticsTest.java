package net.aulcolonies.economy;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.village.VillageId;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Суточная статистика: окно 7 дней, смена дня, детерминированный снимок и строгая загрузка. */
class EconomyStatisticsTest {
    private static final VillageId HOME = new VillageId(new UUID(1, 1));
    private static final VillageId OTHER = new VillageId(new UUID(2, 2));
    private static final String LOG = "minecraft:oak_log";
    private static final String PLANKS = "minecraft:oak_planks";
    private static final long DAY = EconomyStatistics.TICKS_PER_DAY;

    private static long tick(long day) { return day * DAY + 100; }

    @Test void dayIsGameTimeDividedByDayLength() {
        assertEquals(0, EconomyStatistics.day(0));
        assertEquals(0, EconomyStatistics.day(DAY - 1));
        assertEquals(1, EconomyStatistics.day(DAY));
        assertEquals(41, EconomyStatistics.day(41 * DAY + 23_999));
        assertThrows(IllegalArgumentException.class, () -> EconomyStatistics.day(-1));
    }

    @Test void summaryAggregatesItemsAndSourcesOverTheRequestedDays() {
        var changes = new AtomicInteger();
        var statistics = new EconomyStatistics(changes::incrementAndGet);
        statistics.delivered(HOME, tick(10), Profession.LUMBERJACK, LOG, 30);
        statistics.delivered(HOME, tick(10) + 500, Profession.LUMBERJACK, LOG, 18);
        statistics.delivered(HOME, tick(11), Profession.BUILDER, PLANKS, 2);
        statistics.withdrawn(HOME, tick(11), Profession.BUILDER, PLANKS, 12);
        statistics.withdrawn(HOME, tick(12), Profession.BUILDER, LOG, 5);
        statistics.delivered(OTHER, tick(12), Profession.FARMER, "minecraft:wheat", 9);
        assertEquals(6, changes.get(), "Every recorded event is a change");

        var all = statistics.summary(HOME, tick(12), EconomyStatistics.DAYS);
        assertEquals(6, all.firstDay());
        assertEquals(12, all.lastDay());
        assertEquals(List.of(new EconomyStatistics.Line(LOG, 48, 5), new EconomyStatistics.Line(PLANKS, 2, 12)), all.items());
        assertEquals(43, all.items().getFirst().net());
        assertEquals(-10, all.items().get(1).net());
        assertEquals(Map.of("builder", 2L, "lumberjack", 48L), all.deliveredBySource());
        assertEquals(Map.of("builder", 17L), all.withdrawnBySource());

        var today = statistics.summary(HOME, tick(12), 1);
        assertEquals(List.of(new EconomyStatistics.Line(LOG, 0, 5)), today.items(), "One day means only the current day");
        assertTrue(statistics.summary(new VillageId(new UUID(9, 9)), tick(12), 3).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> statistics.summary(HOME, tick(12), 0));
        assertThrows(IllegalArgumentException.class, () -> statistics.summary(HOME, tick(12), EconomyStatistics.DAYS + 1));
    }

    @Test void dayChangeStartsANewBucketAndOnlySevenDaysAreKept() {
        var statistics = new EconomyStatistics();
        statistics.delivered(HOME, DAY - 1, Profession.LUMBERJACK, LOG, 1);
        statistics.delivered(HOME, DAY, Profession.LUMBERJACK, LOG, 2);
        var days = statistics.saved().getFirst().days();
        assertEquals(List.of(0L, 1L), days.stream().map(EconomyStatistics.Day::day).toList(), "Tick 24000 starts day 1");

        for (long day = 2; day <= 7; day++) statistics.delivered(HOME, tick(day), Profession.LUMBERJACK, LOG, 1);
        assertEquals(EconomyStatistics.DAYS, statistics.saved().getFirst().days().size(), "Day 7 drops day 0: 1..7 remain");
        assertEquals(1L, statistics.saved().getFirst().days().getFirst().day());
        assertEquals(new EconomyStatistics.Line(LOG, 8, 0), statistics.summary(HOME, tick(7), 7).items().getFirst());

        // Через неделю простоя старые дни не попадают в итог, а первая новая запись их отбрасывает.
        assertTrue(statistics.summary(HOME, tick(30), 7).isEmpty());
        assertEquals(7, statistics.saved().getFirst().days().size(), "Summary does not change data");
        statistics.withdrawn(HOME, tick(30), Profession.BUILDER, LOG, 4);
        assertEquals(List.of(30L), statistics.saved().getFirst().days().stream().map(EconomyStatistics.Day::day).toList());
    }

    @Test void timeGoingBackDropsFutureDays() {
        var statistics = new EconomyStatistics();
        statistics.delivered(HOME, tick(20), Profession.LUMBERJACK, LOG, 3);
        statistics.delivered(HOME, tick(18), Profession.LUMBERJACK, LOG, 1);
        assertEquals(List.of(18L), statistics.saved().getFirst().days().stream().map(EconomyStatistics.Day::day).toList(),
                "Day 20 is in the future of the restored clock and is dropped");
    }

    @Test void snapshotIsDeterministicAndRestoresWithoutChanges() {
        var forward = new EconomyStatistics();
        forward.delivered(HOME, tick(3), Profession.LUMBERJACK, LOG, 4);
        forward.delivered(HOME, tick(3), Profession.BUILDER, "minecraft:dirt", 1);
        forward.withdrawn(HOME, tick(4), Profession.BUILDER, PLANKS, 6);
        forward.delivered(OTHER, tick(4), Profession.FARMER, "minecraft:wheat", 2);
        // Время идёт вперёд, поэтому внутри поселения дни идут по порядку; меняется порядок поселений и записей дня.
        var backward = new EconomyStatistics();
        backward.delivered(OTHER, tick(4), Profession.FARMER, "minecraft:wheat", 2);
        backward.delivered(HOME, tick(3), Profession.BUILDER, "minecraft:dirt", 1);
        backward.delivered(HOME, tick(3), Profession.LUMBERJACK, LOG, 4);
        backward.withdrawn(HOME, tick(4), Profession.BUILDER, PLANKS, 6);
        assertEquals(forward.saved(), backward.saved(), "Insertion order must not change the snapshot");
        var home = forward.saved().getFirst();
        assertEquals(HOME.value(), home.village());
        assertEquals(List.of(new EconomyStatistics.Entry("builder", "minecraft:dirt", 1), new EconomyStatistics.Entry("lumberjack", LOG, 4)),
                home.days().getFirst().delivered(), "Entries sorted by source, then item");

        var restored = new EconomyStatistics(() -> fail("Restore must not mark data dirty"));
        forward.saved().forEach(restored::restore);
        assertEquals(forward.saved(), restored.saved());
        assertEquals(forward.summary(HOME, tick(4), 7), restored.summary(HOME, tick(4), 7));
    }

    @Test void countersSaturateInsteadOfOverflowing() {
        var changes = new AtomicInteger();
        var statistics = new EconomyStatistics(changes::incrementAndGet);
        statistics.restore(new EconomyStatistics.Saved(HOME.value(), List.of(new EconomyStatistics.Day(5,
                List.of(new EconomyStatistics.Entry("lumberjack", LOG, Long.MAX_VALUE - 1)), List.of()))));
        statistics.delivered(HOME, tick(5), Profession.LUMBERJACK, LOG, 10);
        assertEquals(Long.MAX_VALUE, statistics.summary(HOME, tick(5), 1).items().getFirst().delivered());
        assertEquals(1, changes.get());
        statistics.delivered(HOME, tick(5), Profession.LUMBERJACK, LOG, 10);
        assertEquals(1, changes.get(), "A saturated counter does not change");
    }

    @Test void invalidEventsAreRejected() {
        var statistics = new EconomyStatistics();
        assertThrows(IllegalArgumentException.class, () -> statistics.delivered(HOME, 0, Profession.LUMBERJACK, LOG, 0));
        assertThrows(IllegalArgumentException.class, () -> statistics.delivered(HOME, 0, Profession.LUMBERJACK, "Oak Log", 1));
        assertThrows(IllegalArgumentException.class, () -> statistics.record(EconomyStatistics.Flow.WITHDRAWN, HOME, 0, "Builder", LOG, 1));
        assertThrows(IllegalArgumentException.class, () -> statistics.delivered(HOME, -1, Profession.LUMBERJACK, LOG, 1));
        assertTrue(statistics.saved().isEmpty(), "Rejected events leave no trace");
    }

    @Test void restoreRejectsInconsistentData() {
        var entry = new EconomyStatistics.Entry("lumberjack", LOG, 3);
        var day = new EconomyStatistics.Day(10, List.of(entry), List.of());
        assertThrows(IllegalArgumentException.class, () -> restore(new EconomyStatistics.Saved(HOME.value(), List.of())), "No days");
        assertThrows(IllegalArgumentException.class, () -> restore(new EconomyStatistics.Saved(HOME.value(),
                List.of(day, new EconomyStatistics.Day(10, List.of(), List.of(entry))))), "Duplicate day");
        assertThrows(IllegalArgumentException.class, () -> restore(new EconomyStatistics.Saved(HOME.value(),
                List.of(new EconomyStatistics.Day(11, List.of(entry), List.of()), day))), "Days out of order");
        assertThrows(IllegalArgumentException.class, () -> restore(new EconomyStatistics.Saved(HOME.value(),
                List.of(day, new EconomyStatistics.Day(17, List.of(entry), List.of())))), "Days 10 and 17 do not fit seven days");
        assertThrows(IllegalArgumentException.class, () -> restore(new EconomyStatistics.Saved(HOME.value(),
                List.of(new EconomyStatistics.Day(10, List.of(), List.of())))), "Empty day");
        assertThrows(IllegalArgumentException.class, () -> restore(new EconomyStatistics.Saved(HOME.value(),
                List.of(new EconomyStatistics.Day(10, List.of(entry, new EconomyStatistics.Entry("lumberjack", LOG, 1)), List.of())))), "Duplicate entry");
        assertThrows(IllegalArgumentException.class, () -> new EconomyStatistics.Entry("lumberjack", LOG, 0));
        assertThrows(IllegalArgumentException.class, () -> new EconomyStatistics.Day(-1, List.of(entry), List.of()));
        var statistics = new EconomyStatistics();
        statistics.restore(new EconomyStatistics.Saved(HOME.value(), List.of(day, new EconomyStatistics.Day(16, List.of(), List.of(entry)))));
        assertThrows(IllegalArgumentException.class, () -> statistics.restore(new EconomyStatistics.Saved(HOME.value(), List.of(day))),
                "One record per village");
    }

    private static void restore(EconomyStatistics.Saved saved) { new EconomyStatistics().restore(saved); }
}
