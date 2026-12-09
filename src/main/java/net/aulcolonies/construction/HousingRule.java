package net.aulcolonies.construction;

/**
 * Первое правило плана развития (этап 6, «жильё ↔ население»): поселению нужен дом, когда свободных кроватей меньше
 * {@link #SPARE_BEDS}. Свободная кровать нужна ванильному размножению, поэтому без неё население не растёт.
 * Нужда в доме ({@link #needsHousing}) не зависит от строителя: по ней планировщик рабочей силы назначает строителя,
 * поэтому {@link Decision#NO_BUILDER} — временное состояние до назначения.
 * Правило только решает; участок выбирает {@link PlotPlanner}, а строит житель-строитель.
 */
public final class HousingRule {
    public static final int SPARE_BEDS = 1;

    public enum Decision {
        /** Нужен дом и есть строитель: начать стройку. */
        BUILD,
        /** У поселения уже есть открытая стройка. */
        SITE_OPEN,
        /** Дом нужен, но загруженного жителя-строителя ещё нет: его назначит планировщик рабочей силы. */
        NO_BUILDER,
        /** Часть территории не загружена: кровати посчитать нельзя, решения нет. */
        UNLOADED,
        /** Кроватей хватает. */
        ENOUGH_BEDS
    }

    /**
     * {@code residents} — жители на территории вместе с детьми (ребёнок тоже занимает кровать), {@code beds} — ванильные
     * кровати с POI HOME на территории.
     */
    public record Input(boolean siteOpen, boolean hasBuilder, boolean territoryLoaded, int residents, int beds) {
        public Input {
            if (residents < 0 || beds < 0) throw new IllegalArgumentException("Negative count");
        }

        public int freeBeds() { return beds - residents; }
    }

    private HousingRule() {}

    /**
     * Нужно ли поселению жильё: территория загружена и свободных кроватей меньше запаса. Строитель и открытая стройка
     * не учитываются — это спрос, а не решение начать стройку.
     */
    public static boolean needsHousing(Input input) {
        return input.territoryLoaded() && input.freeBeds() < SPARE_BEDS;
    }

    /** Порядок проверок: открытая стройка, загрузка территории, кровати, строитель. */
    public static Decision decide(Input input) {
        if (input.siteOpen()) return Decision.SITE_OPEN;
        if (!input.territoryLoaded()) return Decision.UNLOADED;
        if (!needsHousing(input)) return Decision.ENOUGH_BEDS;
        return input.hasBuilder() ? Decision.BUILD : Decision.NO_BUILDER;
    }
}
