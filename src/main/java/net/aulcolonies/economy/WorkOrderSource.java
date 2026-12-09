package net.aulcolonies.economy;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.village.VillageId;

import java.util.List;

/** Откуда работник узнаёт, что поселению нужно от его профессии. */
public interface WorkOrderSource {
    /** Источник без заказов, ни одно поселение не управляется. */
    WorkOrderSource EMPTY = new WorkOrderSource() {
        @Override public List<WorkOrder> orders(VillageId village, Profession profession) { return List.of(); }

        @Override public boolean managed(VillageId village) { return false; }
    };

    /** Заказы профессии в поселении в порядке {@link WorkOrder#ORDER}. */
    List<WorkOrder> orders(VillageId village, Profession profession);

    /**
     * Поселение управляется планом запросов: тогда отсутствие заказов значит «ничего не нужно». Пока план для поселения
     * ни разу не публиковался, работник ведёт себя как до появления заказов.
     */
    boolean managed(VillageId village);

    /**
     * Номер последней публикации заказов: растёт с каждой публикацией. Работник помечает им сделанное по заказу, чтобы
     * отличать сделанное до нового заявления и после него ({@link #declaredAt}). У источника без публикаций — 0.
     */
    default long revision() { return 0; }

    /**
     * Номер публикации, с которой действует текущее заявление заказа {@code orderId} в поселении. Новое количество,
     * предмет, рецепт или пояснение — новое заявление ({@link WorkOrder#sameDeclaration}); повторная публикация того же
     * заявления и смена приоритета номер не меняют. 0, если заказа нет или источник не ведёт номера.
     */
    default long declaredAt(VillageId village, String orderId) { return 0; }

    /**
     * Работник сообщает, что заказ на {@code item} сейчас не выполнить: нет деревьев нужной породы, овец, семян, места для
     * карьера или нужного в нём (A30). План на время ({@code WorkOrderBoard.UNAVAILABLE_TICKS}) перестаёт ждать этот
     * предмет от добычи и показывает его как запрос к игроку. У источника без учёта — ничего.
     */
    default void unavailable(VillageId village, ItemSpec item, String reason, long now) {}
}
