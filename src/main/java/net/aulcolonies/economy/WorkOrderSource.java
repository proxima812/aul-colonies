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
}
