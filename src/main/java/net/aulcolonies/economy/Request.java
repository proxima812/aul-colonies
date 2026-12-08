package net.aulcolonies.economy;

import java.util.Comparator;
import java.util.Objects;

/**
 * Запрос поселения в предметах — производные данные плана: пересчитывается из источников (нехватка открытой стройки,
 * нормы запаса) и не сохраняется. {@code requester} — владелец, как в журнале резервов ({@code task:build:<id>},
 * {@code need:food}). {@code id} стабилен: у запроса верхнего уровня — владелец и ключ предмета
 * ({@link #idOf(String, ItemSpec)}), у дочернего (вход рецепта) — ID родителя и номер входа.
 *
 * <p>{@code norm} — норма запаса: предметы должны лежать на складе, а не расходоваться. Норма — цель производства, а не
 * резерв: она не отнимает остаток у запросов расхода и разрешается после них ({@link RequestPlanner}).
 */
public record Request(String id, String requester, NeedKind kind, ItemSpec item, long count, int priority, boolean norm) {
    /** Приоритет по убыванию, затем ID: порядок не зависит от порядка поступления. */
    public static final Comparator<Request> ORDER = Comparator.comparingInt(Request::priority).reversed()
            .thenComparing(Request::id);

    public Request {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(requester, "requester");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(item, "item");
        if (id.isBlank() || requester.isBlank()) throw new IllegalArgumentException("Request IDs must not be blank");
        if (count <= 0) throw new IllegalArgumentException("Request count must be positive");
        PriorityTable.requireValid(priority);
    }

    /** Запрос расхода: предметы заберёт задача (например, строитель). */
    public static Request consume(String requester, NeedKind kind, ItemSpec item, long count, int priority) {
        return new Request(idOf(requester, item), requester, kind, item, count, priority, false);
    }

    /** Норма запаса: сколько предметов поселение хочет держать на складе. */
    public static Request stockNorm(String requester, NeedKind kind, ItemSpec item, long count, int priority) {
        return new Request(idOf(requester, item), requester, kind, item, count, priority, true);
    }

    /** ID запроса верхнего уровня: владелец и ключ предмета, например {@code task:build:<id>/minecraft:oak_planks}. */
    public static String idOf(String requester, ItemSpec item) { return requester + "/" + item.key(); }

    /** Тот же запрос с другим приоритетом, например с надбавкой за ожидание ({@link RequestAging}). */
    public Request withPriority(int priority) {
        return priority == this.priority ? this : new Request(id, requester, kind, item, count, priority, norm);
    }

    /** Вход рецепта: тот же владелец, категория и приоритет; входы всегда расходуются. */
    Request input(int index, ItemSpec input, long amount) {
        return new Request(id + ">" + index, requester, kind, input, amount, priority, false);
    }
}
