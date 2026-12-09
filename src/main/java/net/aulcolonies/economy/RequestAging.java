package net.aulcolonies.economy;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Старение запросов одного поселения: запрос, который склад не закрывает полностью дольше игрового дня, получает надбавку
 * к приоритету — {@link #STEP} за каждый полный период ожидания {@link #PERIOD_TICKS}, не больше {@link #MAX_BONUS}; итог
 * не выше {@link PriorityTable#MAX}. Так низкоприоритетная стройка не ждёт вечно, а порядок категорий, заданный игроком,
 * остаётся грубым ориентиром: предел надбавки — один шаг между категориями по умолчанию (100).
 *
 * <p>Учитываются запросы верхнего уровня по ID ({@link Request#idOf}). Дочерние запросы — входы рецепта и добыча для
 * них — наследуют приоритет родителя вместе с надбавкой ({@link RequestPlanner}), поэтому их возраст не нужен. Запрос,
 * который склад покрыл полностью или который исчез из плана, забывается: при новой нехватке возраст считается заново.
 *
 * <p>Возраст — тик, с которого запрос ждёт, — хранится только в памяти сессии; после рестарта он считается заново.
 * Время — {@code gameTime} (монотонный счётчик тиков), поэтому сон и {@code /time set} на возраст не влияют.
 * Результат зависит только от запросов, учёта и тика, а не от порядка запросов. Серверный поток.
 */
public final class RequestAging {
    /** Игровой день в тиках: период, за который ожидание даёт одну надбавку. */
    public static final long PERIOD_TICKS = 24_000;
    /** Надбавка за каждый полный период ожидания. */
    public static final int STEP = 25;
    /** Наибольшая надбавка за ожидание. */
    public static final int MAX_BONUS = 100;

    /** Запросы с надбавкой (в исходном порядке) и действующие надбавки по ID — только ненулевые. */
    public record Aged(List<Request> requests, SortedMap<String, Integer> bonuses) {
        public Aged {
            requests = List.copyOf(requests);
            bonuses = Collections.unmodifiableSortedMap(new TreeMap<>(bonuses));
        }
    }

    private final long period;
    private final Map<String, Long> since = new TreeMap<>();

    /** Игровое старение: период — игровой день. */
    public RequestAging() { this(PERIOD_TICKS); }

    /** {@code period} — длина периода надбавки в тиках; меньше игрового дня только в тестах. */
    public RequestAging(long period) {
        if (period <= 0) throw new IllegalArgumentException("Aging period must be positive");
        this.period = period;
    }

    public long period() { return period; }

    /** Надбавка за ожидание {@code waited} тиков: {@link #STEP} за полный период, не больше {@link #MAX_BONUS}. */
    public static int bonus(long waited, long period) {
        if (period <= 0) throw new IllegalArgumentException("Aging period must be positive");
        if (waited < period) return 0;
        long periods = Math.min(waited / period, MAX_BONUS);
        return (int) Math.min(MAX_BONUS, periods * STEP);
    }

    /** Надбавка запроса на тике {@code now}; 0 для нового, закрытого или ждущего меньше периода. */
    public int bonus(String requestId, long now) {
        var start = since.get(Objects.requireNonNull(requestId, "requestId"));
        return start == null ? 0 : bonus(now - start, period);
    }

    /**
     * Запросы с надбавкой на тике {@code now}. Приоритет не выше {@link PriorityTable#MAX}; в {@link Aged#bonuses()} —
     * фактически добавленное (после ограничения).
     */
    public Aged apply(Collection<Request> requests, long now) {
        Objects.requireNonNull(requests, "requests");
        var result = new ArrayList<Request>(requests.size());
        var bonuses = new TreeMap<String, Integer>();
        for (var request : requests) {
            int bonus = bonus(request.id(), now);
            int priority = (int) Math.min(PriorityTable.MAX, (long) request.priority() + bonus);
            result.add(request.withPriority(priority));
            if (priority > request.priority()) bonuses.put(request.id(), priority - request.priority());
        }
        return new Aged(result, bonuses);
    }

    /**
     * Учёт по итогу плана на тике {@code now}: запрос, который склад не покрыл полностью, ждёт с первого такого тика;
     * покрытый складом полностью или исчезнувший из плана забывается.
     */
    public void update(RequestPlanner.Plan plan, long now) {
        Objects.requireNonNull(plan, "plan");
        var open = new HashSet<String>();
        for (var resolution : plan.requests()) {
            var request = resolution.request();
            if (resolution.fromStock() >= request.count()) continue;
            open.add(request.id());
            since.putIfAbsent(request.id(), now);
        }
        since.keySet().retainAll(open);
    }

    /** Ждущие запросы: ID → тик, с которого запрос не закрыт полностью; по ID. */
    public SortedMap<String, Long> waiting() { return Collections.unmodifiableSortedMap(new TreeMap<>(since)); }
}
