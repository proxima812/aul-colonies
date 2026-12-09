package net.aulcolonies.economy;

import net.aulcolonies.citizen.Profession;

import java.util.Comparator;
import java.util.Objects;

/**
 * Заказ работы для профессии: добыть или изготовить {@code count} предметов {@code item}. Заказы — производные данные
 * плана запросов поселения: пересчитываются периодически и не сохраняются. Больший {@code priority} выполняется раньше.
 * {@code recipe} — ID рецепта для изготовления (пусто для добычи), {@code reason} — понятное игроку объяснение.
 */
public record WorkOrder(String id, Profession profession, ItemSpec item, long count, int priority, String recipe, String reason) {
    /** Приоритет по убыванию, затем ID: порядок не зависит от порядка публикации. */
    public static final Comparator<WorkOrder> ORDER = Comparator.comparingInt(WorkOrder::priority).reversed()
            .thenComparing(WorkOrder::id);

    public WorkOrder {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(profession, "profession");
        Objects.requireNonNull(item, "item");
        Objects.requireNonNull(recipe, "recipe");
        Objects.requireNonNull(reason, "reason");
        if (id.isBlank()) throw new IllegalArgumentException("Work order ID must not be blank");
        if (count <= 0) throw new IllegalArgumentException("Work order count must be positive");
    }

    /**
     * То же заявление поселения: совпадают все поля, кроме приоритета. Приоритет меняют команда и старение запросов, а
     * новое количество, предмет, рецепт или пояснение означает, что план заново посчитал нужду.
     */
    public boolean sameDeclaration(WorkOrder other) {
        return other != null && id.equals(other.id) && profession == other.profession && item.equals(other.item)
                && count == other.count && recipe.equals(other.recipe) && reason.equals(other.reason);
    }
}
