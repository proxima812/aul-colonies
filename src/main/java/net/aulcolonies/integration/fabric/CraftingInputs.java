package net.aulcolonies.integration.fabric;

import net.aulcolonies.economy.Recipe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Чистые расчёты ремесленника без классов Minecraft: какие конкретные предметы взять со склада под входы рецепта и как
 * разложить взятое по клеткам сетки верстака. Предметы — строковые ID ({@code minecraft:spruce_log}).
 */
final class CraftingInputs {
    private CraftingInputs() {}

    /**
     * Конкретные предметы на {@code crafts} изготовлений из свободного остатка {@code free}: каждый вход рецепта получает
     * {@code count × crafts} предметов своей группы. Входы с меньшим выбором обслуживаются первыми; внутри входа сначала
     * берутся предметы, подходящие меньшему числу входов, затем по ID. Разные предметы одной группы допустимы: клетка
     * сетки проверяет каждый предмет отдельно.
     * @return сколько каких предметов взять (по ID) или пусто, если остатка не хватает
     */
    static Optional<SortedMap<String, Long>> allocate(List<Recipe.Ingredient> inputs, long crafts, Map<String, Long> free) {
        if (crafts < 0) throw new IllegalArgumentException("Crafts cannot be negative");
        var taken = new TreeMap<String, Long>();
        if (crafts == 0) return Optional.of(taken);
        var demand = new HashMap<String, Integer>();
        for (var input : inputs) for (var item : input.items()) demand.merge(item, 1, Integer::sum);
        var order = new ArrayList<>(inputs);
        order.sort(Comparator.comparingInt(input -> input.items().size()));
        var left = new HashMap<String, Long>();
        free.forEach((item, count) -> left.put(item, Math.max(0, count)));
        for (var input : order) {
            long need = Math.multiplyExact((long) input.count(), crafts);
            var candidates = new ArrayList<>(input.items());
            candidates.sort(Comparator.comparingInt((String item) -> demand.get(item)).thenComparing(Comparator.naturalOrder()));
            for (var item : candidates) {
                if (need == 0) break;
                long use = Math.min(left.getOrDefault(item, 0L), need);
                if (use == 0) continue;
                left.merge(item, -use, Long::sum);
                taken.merge(item, use, Long::sum);
                need -= use;
            }
            if (need > 0) return Optional.empty();
        }
        return Optional.of(taken);
    }

    /** Наибольшее число изготовлений от 0 до {@code limit}, на которое {@link #allocate} находит предметы. */
    static long maxCrafts(List<Recipe.Ingredient> inputs, long limit, Map<String, Long> free) {
        long low = 0;
        long high = Math.max(0, limit);
        while (low < high) {
            long middle = low + (high - low + 1) / 2;
            if (allocate(inputs, middle, free).isPresent()) low = middle;
            else high = middle - 1;
        }
        return low;
    }

    /**
     * Раскладка одного изготовления по клеткам сетки. {@code slots} — для каждой клетки допустимые предметы в порядке
     * предпочтения (пустой список — пустая клетка), {@code available} — сколько каких предметов есть. Это паросочетание
     * клеток с экземплярами предметов (алгоритм Куна): раскладка находится всегда, когда она существует, в том числе
     * при пересекающихся группах. Клетки с меньшим выбором ставятся первыми, поэтому результат детерминирован.
     * @return предмет для каждой клетки ({@code null} — пустая клетка) или пусто, если предметов не хватает
     */
    static Optional<List<String>> arrange(List<List<String>> slots, Map<String, Integer> available) {
        var kinds = new TreeSet<String>();
        for (var slot : slots) kinds.addAll(slot);
        // Экземпляры предметов: каждого вида не больше числа клеток — больше в одно изготовление не уйдёт.
        var units = new ArrayList<String>();
        for (var item : kinds) {
            int copies = Math.min(Math.max(0, available.getOrDefault(item, 0)), slots.size());
            for (int copy = 0; copy < copies; copy++) units.add(item);
        }
        var order = new ArrayList<Integer>();
        for (int slot = 0; slot < slots.size(); slot++) if (!slots.get(slot).isEmpty()) order.add(slot);
        order.sort(Comparator.comparingInt(slot -> slots.get(slot).size()));
        var owner = new int[units.size()];
        Arrays.fill(owner, -1);
        for (int slot : order) {
            if (!augment(slot, new boolean[units.size()], slots, units, owner)) return Optional.empty();
        }
        var chosen = new ArrayList<String>(Collections.nCopies(slots.size(), null));
        for (int unit = 0; unit < units.size(); unit++) if (owner[unit] >= 0) chosen.set(owner[unit], units.get(unit));
        return Optional.of(Collections.unmodifiableList(chosen));
    }

    /** Увеличивающий путь от клетки: свободный экземпляр или экземпляр, чью клетку можно переложить. */
    private static boolean augment(int slot, boolean[] seen, List<List<String>> slots, List<String> units, int[] owner) {
        for (var item : slots.get(slot)) {
            for (int unit = 0; unit < units.size(); unit++) {
                if (seen[unit] || !units.get(unit).equals(item)) continue;
                seen[unit] = true;
                if (owner[unit] < 0 || augment(owner[unit], seen, slots, units, owner)) {
                    owner[unit] = slot;
                    return true;
                }
            }
        }
        return false;
    }
}
