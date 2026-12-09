package net.aulcolonies.citizen;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Кому из жителей поселения и сколько еды дать, чтобы ванильное размножение дало нового жителя. Чистая логика без классов
 * Minecraft; факты 1.21.11 проверены по байткоду {@code Villager} и {@code VillagerMakeLove}:
 *
 * <ul>
 *   <li>житель готов к размножению ({@code Villager.canBreed}), когда {@code foodLevel} плюс очки еды в инвентаре не меньше
 *       {@link #THRESHOLD}, он взрослый, не спит и не ждёт после прошлого рождения ({@code getAge() == 0});</li>
 *   <li>очки дают только {@link #FOOD_POINTS}: хлеб 4, морковь, картофель и свёкла по 1; другая еда не считается;</li>
 *   <li>при рождении оба родителя сначала съедают еду до порога, и только потом ищется свободная достижимая кровать в
 *       48 блоках. Нет кровати — еда съедена, а ребёнка нет.</li>
 * </ul>
 *
 * Отсюда правило: не кормить, если свободных кроватей нет; кормить по двое (пара — два готовых жителя), а жителя, который
 * уже готов и ждёт пару, дополнить одним накормленным; на каждую пару — одна свободная кровать, включая пары, которые уже
 * готовы сами. Еда — хлеб раньше овощей и не больше нужного до порога (хлеб не делится, поэтому перебор не больше 3 очков).
 */
public final class FeedingRule {
    /** {@code Villager.BREEDING_FOOD_THRESHOLD}. */
    public static final int THRESHOLD = 12;
    public static final String BREAD = "minecraft:bread";
    private static final List<String> VEGETABLES = List.of("minecraft:beetroot", "minecraft:carrot", "minecraft:potato");
    private static final int BREAD_POINTS = 4;
    /** Очки еды размножения ({@code Villager.FOOD_POINTS}) в порядке предпочтения: хлеб, затем овощи по ID. */
    public static final SequencedMap<String, Integer> FOOD_POINTS = Collections.unmodifiableSequencedMap(foodPoints());
    /** Хлеба «сколько угодно» для расчёта спроса: столько не бывает на складе, а сумма не переполняет {@code long}. */
    private static final long UNLIMITED = Integer.MAX_VALUE;

    private static SequencedMap<String, Integer> foodPoints() {
        var points = new LinkedHashMap<String, Integer>();
        points.put(BREAD, BREAD_POINTS);
        for (var vegetable : VEGETABLES) points.put(vegetable, 1);
        return points;
    }

    /**
     * Житель поселения: {@code food} — еда размножения в инвентаре (ID → число), {@code freeSlots} — пустые клетки
     * инвентаря, {@code cooldown} — взрослый ждёт после прошлого рождения ({@code getAge() > 0}).
     */
    public record Resident(String id, boolean adult, boolean cooldown, int foodLevel, Map<String, Integer> food, int freeSlots) {
        public Resident {
            Objects.requireNonNull(id, "id");
            if (id.isBlank()) throw new IllegalArgumentException("Resident ID must not be blank");
            if (freeSlots < 0) throw new IllegalArgumentException("Negative free slots");
            var copy = new TreeMap<String, Integer>();
            for (var entry : food.entrySet()) {
                if (!FOOD_POINTS.containsKey(entry.getKey())) throw new IllegalArgumentException("Not a breeding food: " + entry.getKey());
                if (entry.getValue() < 0) throw new IllegalArgumentException("Negative food count: " + entry.getKey());
                if (entry.getValue() > 0) copy.put(entry.getKey(), entry.getValue());
            }
            food = Collections.unmodifiableSortedMap(copy);
        }

        /** Очки еды в инвентаре. */
        public int points() {
            long total = 0;
            for (var entry : food.entrySet()) total += (long) entry.getValue() * FOOD_POINTS.get(entry.getKey());
            return (int) Math.min(Integer.MAX_VALUE, total);
        }

        /** Сколько очков не хватает до порога; {@code foodLevel} бывает отрицательным после прерванного рождения. */
        public int deficit() { return (int) Math.max(0, (long) THRESHOLD - foodLevel - points()); }

        /** Может стать родителем: взрослый и не ждёт после прошлого рождения. */
        public boolean eligible() { return adult && !cooldown; }
    }

    /**
     * Вход правила. {@code freeBeds} — свободные кровати территории (кровати минус все жители вместе с детьми; может быть
     * отрицательным), {@code available} — еда, которую можно взять со склада (остаток минус чужие резервы).
     */
    public record Input(List<Resident> residents, int freeBeds, Map<String, Long> available) {
        public Input {
            residents = List.copyOf(residents);
            var ids = new HashSet<String>();
            for (var resident : residents) {
                if (!ids.add(resident.id())) throw new IllegalArgumentException("Duplicate resident " + resident.id());
            }
            var copy = new TreeMap<String, Long>();
            available.forEach((item, count) -> {
                if (count < 0) throw new IllegalArgumentException("Negative stock: " + item);
                if (FOOD_POINTS.containsKey(item) && count > 0) copy.put(item, count);
            });
            available = Collections.unmodifiableSortedMap(copy);
        }
    }

    /** Еда одному жителю: ID предмета → число. */
    public record Gift(String resident, SortedMap<String, Integer> items) {
        public Gift {
            Objects.requireNonNull(resident, "resident");
            items = Collections.unmodifiableSortedMap(new TreeMap<>(items));
        }

        public int points() {
            int total = 0;
            for (var entry : items.entrySet()) total += entry.getValue() * FOOD_POINTS.get(entry.getKey());
            return total;
        }
    }

    /** Одна поездка курьера: пара жителей или один житель, который дополняет уже готового. */
    public record Batch(List<Gift> gifts) {
        public Batch { gifts = List.copyOf(gifts); }

        /** Вся еда поездки по ID предмета. */
        public SortedMap<String, Long> items() {
            var result = new TreeMap<String, Long>();
            for (var gift : gifts) gift.items().forEach((item, count) -> result.merge(item, (long) count, Long::sum));
            return result;
        }
    }

    /** Поездки в порядке выполнения; пусто — с причиной. */
    public record Plan(List<Batch> batches, String reason) {
        public Plan {
            batches = List.copyOf(batches);
            Objects.requireNonNull(reason, "reason");
        }
    }

    private FeedingRule() {}

    /**
     * Порядок: жители, которым нужно меньше еды, раньше; при равенстве — меньший ID. Сначала дополняется готовый житель
     * без пары, затем пары, пока есть свободные кровати и еда на обоих. Результат не зависит от порядка входа.
     */
    public static Plan plan(Input input) {
        Objects.requireNonNull(input, "input");
        int ready = 0;
        var hungry = new ArrayList<Resident>();
        for (var resident : input.residents()) {
            if (!resident.eligible()) continue;
            if (resident.deficit() == 0) ready++;
            else hungry.add(resident);
        }
        hungry.sort(Comparator.comparingInt(Resident::deficit).thenComparing(Resident::id));
        if (input.freeBeds() <= 0) return new Plan(List.of(), "нет свободных кроватей");
        // Каждая уже готовая пара займёт одну свободную кровать.
        int beds = input.freeBeds() - ready / 2;
        if (beds <= 0) return new Plan(List.of(), "свободные кровати займут уже готовые пары");
        var stock = new HashMap<>(input.available());
        var batches = new ArrayList<Batch>();
        if (ready % 2 == 1) {
            var gift = firstServable(hungry, stock);
            if (gift != null) {
                take(stock, gift);
                hungry.removeIf(resident -> resident.id().equals(gift.resident()));
                batches.add(new Batch(List.of(gift)));
                beds--;
            }
        }
        while (beds > 0) {
            var first = firstServable(hungry, stock);
            if (first == null) break;
            var rest = new HashMap<>(stock);
            take(rest, first);
            var others = hungry.stream().filter(resident -> !resident.id().equals(first.resident())).toList();
            var second = firstServable(others, rest);
            if (second == null) break;
            take(rest, second);
            stock = rest;
            hungry.removeIf(resident -> resident.id().equals(first.resident()) || resident.id().equals(second.resident()));
            batches.add(new Batch(List.of(first, second)));
            beds--;
        }
        if (!batches.isEmpty()) return new Plan(batches, "");
        // Почему никого не кормим: если бы еды было сколько угодно, нашлись бы получатели?
        int needed = ready % 2 == 1 ? 1 : 2;
        var unlimited = Map.of(BREAD, UNLIMITED);
        long receivers = hungry.stream().filter(resident -> gift(resident, unlimited).isPresent()).count();
        return new Plan(List.of(), receivers >= needed ? "не хватает еды на складе" : "некого кормить");
    }

    /**
     * Осталась ли свободная кровать для поездки, жители которой — {@code batch}: пары уже готовых жителей вне поездки займут
     * свободные кровати первыми, как в {@link #plan}. Курьер проверяет это перед каждой передачей еды: пока он шёл, кровать
     * мог занять другой житель, а еда без кровати была бы съедена без ребёнка.
     */
    public static boolean bedLeft(List<Resident> residents, int freeBeds, Set<String> batch) {
        Objects.requireNonNull(batch, "batch");
        int ready = 0;
        for (var resident : residents) {
            if (resident.eligible() && resident.deficit() == 0 && !batch.contains(resident.id())) ready++;
        }
        return (long) freeBeds - ready / 2 >= 1;
    }

    /**
     * Сколько хлеба нужно, чтобы накормить всех, кого позволяют свободные кровати, если бы хлеба на складе было сколько
     * угодно: спрос плана запросов. Овощи не учитываются — курьер тоже берёт хлеб раньше овощей.
     */
    public static long breadDemand(List<Resident> residents, int freeBeds) {
        var plan = plan(new Input(residents, freeBeds, Map.of(BREAD, UNLIMITED)));
        long bread = 0;
        for (var batch : plan.batches()) bread += batch.items().getOrDefault(BREAD, 0L);
        return bread;
    }

    /** Еда жителю на весь его недостаток из {@code available} с учётом свободных клеток; пусто — дать нельзя. */
    public static Optional<Gift> gift(Resident resident, Map<String, Long> available) {
        return gift(resident.deficit(), available, resident.freeSlots(), resident.food().keySet())
                .map(items -> new Gift(resident.id(), items));
    }

    /**
     * Набор еды на {@code deficit} очков. Варианты по очереди: хлеб, пока нужно 4 очка и больше, остаток — овощами по
     * одному очку (если овощей не хватает — ещё один хлеб); только хлеб; только овощи. Из выполнимых выбирается вариант с
     * наименьшим перебором (при равенстве — первый). Новый вид предмета занимает свободную клетку; вид, который уже лежит у
     * жителя ({@code held}), докладывается в его стопку. Пусто, если еды не хватает или наборы не помещаются.
     */
    public static Optional<SortedMap<String, Integer>> gift(int deficit, Map<String, Long> available, int freeSlots, Set<String> held) {
        if (deficit <= 0) return Optional.empty();
        SortedMap<String, Integer> best = null;
        int bestOver = Integer.MAX_VALUE;
        for (var candidate : Arrays.asList(mixed(deficit, available), breadOnly(deficit, available), vegetablesOnly(deficit, available))) {
            if (candidate == null) continue;
            long newKinds = candidate.keySet().stream().filter(item -> !held.contains(item)).count();
            if (newKinds > freeSlots) continue;
            int over = points(candidate) - deficit;
            if (over < bestOver) {
                best = candidate;
                bestOver = over;
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Что дать из {@code available}, если полного набора нет: хлеб, пока нужно 4 очка и больше, затем овощи, затем ещё хлеб —
     * сколько есть, но не больше нужного с перебором меньше одного хлеба.
     */
    public static SortedMap<String, Integer> partial(int deficit, Map<String, Long> available) {
        var result = new TreeMap<String, Integer>();
        if (deficit <= 0) return result;
        long bread = available.getOrDefault(BREAD, 0L);
        int whole = (int) Math.min(deficit / BREAD_POINTS, bread);
        int rest = deficit - whole * BREAD_POINTS;
        for (var vegetable : VEGETABLES) {
            int take = (int) Math.min(rest, available.getOrDefault(vegetable, 0L));
            if (take > 0) result.put(vegetable, take);
            rest -= take;
        }
        int extra = (int) Math.min(Math.ceilDiv(rest, BREAD_POINTS), bread - whole);
        if (whole + extra > 0) result.put(BREAD, whole + extra);
        return result;
    }

    private static SortedMap<String, Integer> mixed(int deficit, Map<String, Long> available) {
        var result = partial(deficit, available);
        return points(result) >= deficit ? result : null;
    }

    private static SortedMap<String, Integer> breadOnly(int deficit, Map<String, Long> available) {
        int bread = Math.ceilDiv(deficit, BREAD_POINTS);
        if (available.getOrDefault(BREAD, 0L) < bread) return null;
        var result = new TreeMap<String, Integer>();
        result.put(BREAD, bread);
        return result;
    }

    private static SortedMap<String, Integer> vegetablesOnly(int deficit, Map<String, Long> available) {
        var result = new TreeMap<String, Integer>();
        int rest = deficit;
        for (var vegetable : VEGETABLES) {
            int take = (int) Math.min(rest, available.getOrDefault(vegetable, 0L));
            if (take > 0) result.put(vegetable, take);
            rest -= take;
        }
        return rest == 0 ? result : null;
    }

    private static int points(Map<String, Integer> items) {
        int total = 0;
        for (var entry : items.entrySet()) total += entry.getValue() * FOOD_POINTS.get(entry.getKey());
        return total;
    }

    /** Первый по порядку житель, которого можно накормить из {@code stock}. */
    private static Gift firstServable(List<Resident> hungry, Map<String, Long> stock) {
        for (var resident : hungry) {
            var gift = gift(resident, stock);
            if (gift.isPresent()) return gift.get();
        }
        return null;
    }

    private static void take(Map<String, Long> stock, Gift gift) {
        gift.items().forEach((item, count) -> stock.merge(item, -(long) count, Long::sum));
    }
}
