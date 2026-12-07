package net.aulcolonies.construction;

import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * Прогресс стройки как чистая функция от шагов {@link BuildOrder} и проверки «клетка уже как в чертеже».
 * Состояние прогресса не хранится: после выгрузки или рестарта оно заново считывается из мира.
 */
public final class BuildProgress {
    private BuildProgress() {}

    /** Предметы, которые ещё нужны для незавершённых клеток; стоимость клетки — та же, что в {@link MaterialList}. */
    public static SortedMap<String, Integer> remaining(List<BuildOrder.Step> steps, List<BlockTraits> traits,
                                                      Predicate<BuildOrder.Step> done) {
        var result = new TreeMap<String, Integer>();
        for (var step : steps) {
            var trait = traits.get(step.paletteIndex());
            if (trait.count() == 0 || done.test(step)) continue;
            result.merge(trait.item(), trait.count(), Integer::sum);
        }
        return result;
    }

    /** Индекс первого незавершённого шага начиная с {@code from}; {@code -1}, если до конца всё готово. */
    public static int next(List<BuildOrder.Step> steps, int from, Predicate<BuildOrder.Step> done) {
        for (int index = Math.max(0, from); index < steps.size(); index++) {
            if (!done.test(steps.get(index))) return index;
        }
        return -1;
    }

    /** Число завершённых шагов: для отображения прогресса. */
    public static int completed(List<BuildOrder.Step> steps, Predicate<BuildOrder.Step> done) {
        int count = 0;
        for (var step : steps) if (done.test(step)) count++;
        return count;
    }
}
