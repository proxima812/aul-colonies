package net.aulcolonies.economy;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.village.VillageId;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Суточная статистика оборота складов: сколько предметов жители сдали на склад и взяли со склада, по поселению,
 * номеру игрового дня ({@code gameTime / 24000}), профессии и предмету. У каждого поселения хранятся только последние
 * {@link #DAYS} дней: запись нового дня отбрасывает более старые (и «будущие», если время мира откатили). Снимок
 * детерминирован: поселения по UUID, дни по возрастанию, записи по профессии и предмету. {@code onChange} вызывается
 * при каждом фактическом изменении счётчиков. Серверный поток.
 */
public final class EconomyStatistics {
    /** Сколько последних игровых дней хранится у поселения. */
    public static final int DAYS = 7;
    public static final long TICKS_PER_DAY = 24_000L;
    /** Предел записей одного направления за один день поселения; новые пары сверх него не учитываются. */
    public static final int MAX_ENTRIES_PER_DAY = 10_000;
    public static final int MAX_SOURCE_LENGTH = 64;

    /** Направление оборота: сдано на склад или взято со склада. */
    public enum Flow { DELIVERED, WITHDRAWN }

    /** Счётчик одного источника (ID профессии) и предмета за день; {@code count > 0}. */
    public record Entry(String source, String item, long count) {
        public Entry {
            if (!validSource(source)) throw new IllegalArgumentException("Invalid statistics source");
            if (!validItem(item)) throw new IllegalArgumentException("Invalid statistics item");
            if (count <= 0) throw new IllegalArgumentException("Statistics count must be positive");
        }
    }

    /** Один игровой день поселения: сданное и взятое. */
    public record Day(long day, List<Entry> delivered, List<Entry> withdrawn) {
        public Day {
            if (day < 0) throw new IllegalArgumentException("Negative statistics day");
            delivered = List.copyOf(delivered);
            withdrawn = List.copyOf(withdrawn);
        }
    }

    /** Сохраняемая часть статистики одного поселения. */
    public record Saved(UUID village, List<Day> days) {
        public Saved {
            Objects.requireNonNull(village, "village");
            days = List.copyOf(days);
        }
    }

    /** Итог по предмету за период: сдано, взято и разница. */
    public record Line(String item, long delivered, long withdrawn) {
        public long net() { return saturated(delivered, -withdrawn); }
    }

    /** Итог за дни {@code firstDay..lastDay}: по предметам и суммы по источникам (ID профессий). */
    public record Summary(long firstDay, long lastDay, List<Line> items, Map<String, Long> deliveredBySource,
                          Map<String, Long> withdrawnBySource) {
        public Summary {
            items = List.copyOf(items);
            deliveredBySource = java.util.Collections.unmodifiableMap(new TreeMap<>(deliveredBySource));
            withdrawnBySource = java.util.Collections.unmodifiableMap(new TreeMap<>(withdrawnBySource));
        }

        public boolean isEmpty() { return items.isEmpty(); }
    }

    private record Key(String source, String item) {}
    private static final Comparator<Key> KEY_ORDER = Comparator.comparing(Key::source).thenComparing(Key::item);

    private final Map<UUID, TreeMap<Long, EnumMap<Flow, TreeMap<Key, Long>>>> villages = new TreeMap<>();
    private final Runnable onChange;

    /** Только в памяти сессии (тесты, защитный режим). */
    public EconomyStatistics() { this(() -> {}); }

    public EconomyStatistics(Runnable onChange) { this.onChange = Objects.requireNonNull(onChange, "onChange"); }

    /** Номер игрового дня: целые сутки по 24000 тиков от начала мира, без учёта сна и {@code /time set}. */
    public static long day(long gameTime) {
        if (gameTime < 0) throw new IllegalArgumentException("Negative game time");
        return gameTime / TICKS_PER_DAY;
    }

    /** Житель профессии {@code profession} сдал на склад {@code count} предметов. */
    public void delivered(VillageId village, long gameTime, Profession profession, String item, long count) {
        record(Flow.DELIVERED, village, gameTime, Objects.requireNonNull(profession, "profession").id(), item, count);
    }

    /** Житель профессии {@code profession} взял со склада {@code count} предметов. */
    public void withdrawn(VillageId village, long gameTime, Profession profession, String item, long count) {
        record(Flow.WITHDRAWN, village, gameTime, Objects.requireNonNull(profession, "profession").id(), item, count);
    }

    public void record(Flow flow, VillageId village, long gameTime, String source, String item, long count) {
        Objects.requireNonNull(flow, "flow");
        Objects.requireNonNull(village, "village");
        if (!validSource(source)) throw new IllegalArgumentException("Invalid statistics source: " + source);
        if (!validItem(item)) throw new IllegalArgumentException("Invalid statistics item: " + item);
        if (count <= 0) throw new IllegalArgumentException("Statistics count must be positive");
        long today = day(gameTime);
        var days = villages.computeIfAbsent(village.value(), ignored -> new TreeMap<>());
        boolean changed = prune(days, today);
        var counters = days.get(today);
        var key = new Key(source, item);
        if (counters == null || counters.get(flow).containsKey(key) || counters.get(flow).size() < MAX_ENTRIES_PER_DAY) {
            if (counters == null) days.put(today, counters = emptyDay());
            var target = counters.get(flow);
            long before = target.getOrDefault(key, 0L);
            long after = saturated(before, count);
            if (after != before) { target.put(key, after); changed = true; }
        }
        if (days.isEmpty()) villages.remove(village.value());
        if (changed) onChange.run();
    }

    /**
     * Итог поселения за последние {@code days} дней, включая текущий ({@code 1..}{@link #DAYS}). Дни вне периода, в том
     * числе ещё не отброшенные устаревшие, не учитываются. Не меняет данные.
     */
    public Summary summary(VillageId village, long gameTime, int days) {
        Objects.requireNonNull(village, "village");
        if (days < 1 || days > DAYS) throw new IllegalArgumentException("Days must be between 1 and " + DAYS);
        long today = day(gameTime);
        long first = Math.max(0, today - days + 1);
        var delivered = new TreeMap<String, Long>();
        var withdrawn = new TreeMap<String, Long>();
        var bySource = new EnumMap<Flow, TreeMap<String, Long>>(Flow.class);
        for (var flow : Flow.values()) bySource.put(flow, new TreeMap<>());
        var stored = villages.get(village.value());
        if (stored != null) {
            for (var day : stored.subMap(first, true, today, true).values()) {
                for (var flow : Flow.values()) {
                    var items = flow == Flow.DELIVERED ? delivered : withdrawn;
                    day.get(flow).forEach((key, count) -> {
                        items.merge(key.item(), count, EconomyStatistics::saturated);
                        bySource.get(flow).merge(key.source(), count, EconomyStatistics::saturated);
                    });
                }
            }
        }
        var keys = new java.util.TreeSet<>(delivered.keySet());
        keys.addAll(withdrawn.keySet());
        var lines = new ArrayList<Line>();
        for (var item : keys) lines.add(new Line(item, delivered.getOrDefault(item, 0L), withdrawn.getOrDefault(item, 0L)));
        return new Summary(first, today, lines, bySource.get(Flow.DELIVERED), bySource.get(Flow.WITHDRAWN));
    }

    /** Детерминированный снимок для записи. */
    public List<Saved> saved() {
        var result = new ArrayList<Saved>();
        villages.forEach((village, days) -> {
            var savedDays = new ArrayList<Day>();
            days.forEach((day, counters) -> savedDays.add(new Day(day, entries(counters.get(Flow.DELIVERED)),
                    entries(counters.get(Flow.WITHDRAWN)))));
            result.add(new Saved(village, savedDays));
        });
        return List.copyOf(result);
    }

    /**
     * Загрузка из файла без {@code onChange}. Строгая проверка: одно описание на поселение, от 1 до {@link #DAYS}
     * разных дней по возрастанию в пределах {@link #DAYS} подряд, в каждом дне хотя бы одна запись, пары
     * «источник + предмет» не повторяются, не больше {@link #MAX_ENTRIES_PER_DAY} записей направления за день.
     */
    public void restore(Saved saved) {
        Objects.requireNonNull(saved, "saved");
        if (villages.containsKey(saved.village())) throw new IllegalArgumentException("Duplicate village statistics");
        if (saved.days().isEmpty() || saved.days().size() > DAYS) throw new IllegalArgumentException("Invalid statistics day count");
        var days = new TreeMap<Long, EnumMap<Flow, TreeMap<Key, Long>>>();
        long previous = -1;
        for (var day : saved.days()) {
            if (day.day() <= previous) throw new IllegalArgumentException("Statistics days must be unique and ascending");
            previous = day.day();
            if (day.delivered().isEmpty() && day.withdrawn().isEmpty()) throw new IllegalArgumentException("Empty statistics day");
            var counters = emptyDay();
            fill(counters.get(Flow.DELIVERED), day.delivered());
            fill(counters.get(Flow.WITHDRAWN), day.withdrawn());
            days.put(day.day(), counters);
        }
        if (days.lastKey() - days.firstKey() >= DAYS) throw new IllegalArgumentException("Statistics days exceed the window");
        villages.put(saved.village(), days);
    }

    /** ID профессии: строчные латинские буквы, цифры и подчёркивание, не длиннее {@link #MAX_SOURCE_LENGTH}. */
    public static boolean validSource(String source) {
        return source != null && !source.isEmpty() && source.length() <= MAX_SOURCE_LENGTH && source.matches("[a-z0-9_]+");
    }

    /** Namespaced ID предмета, как в журнале резервов. */
    public static boolean validItem(String item) {
        return item != null && item.matches("[a-z0-9_.-]+:[a-z0-9/._-]+");
    }

    /** Отбрасывает дни вне окна {@code [today - DAYS + 1, today]}. */
    private static boolean prune(TreeMap<Long, EnumMap<Flow, TreeMap<Key, Long>>> days, long today) {
        var old = days.headMap(today - DAYS + 1, false);
        var future = days.tailMap(today, false);
        boolean changed = !old.isEmpty() || !future.isEmpty();
        old.clear();
        future.clear();
        return changed;
    }

    private static EnumMap<Flow, TreeMap<Key, Long>> emptyDay() {
        var day = new EnumMap<Flow, TreeMap<Key, Long>>(Flow.class);
        for (var flow : Flow.values()) day.put(flow, new TreeMap<>(KEY_ORDER));
        return day;
    }

    private static void fill(TreeMap<Key, Long> target, List<Entry> entries) {
        if (entries.size() > MAX_ENTRIES_PER_DAY) throw new IllegalArgumentException("Too many statistics entries");
        var seen = new HashSet<Key>();
        for (var entry : entries) {
            var key = new Key(entry.source(), entry.item());
            if (!seen.add(key)) throw new IllegalArgumentException("Duplicate statistics entry");
            target.put(key, entry.count());
        }
    }

    private static List<Entry> entries(TreeMap<Key, Long> counters) {
        var result = new ArrayList<Entry>(counters.size());
        counters.forEach((key, count) -> result.add(new Entry(key.source(), key.item(), count)));
        return result;
    }

    /** Сумма без переполнения: счётчик упирается в предел long. */
    private static long saturated(long left, long right) {
        long sum = left + right;
        if (((left ^ sum) & (right ^ sum)) < 0) return left < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
        return sum;
    }
}
