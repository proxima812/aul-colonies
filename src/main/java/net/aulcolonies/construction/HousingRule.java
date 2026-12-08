package net.aulcolonies.construction;

/**
 * Первое правило плана развития (этап 6, «жильё ↔ население»): поселение строит дом, когда свободных кроватей меньше
 * {@link #SPARE_BEDS}. Свободная кровать нужна ванильному размножению, поэтому без неё население не растёт.
 * Правило только решает; участок выбирает {@link PlotPlanner}, а строит житель-строитель.
 */
public final class HousingRule {
    public static final int SPARE_BEDS = 1;

    public enum Decision {
        /** Нужен дом: свободных кроватей меньше запаса. */
        BUILD,
        /** У поселения уже есть открытая стройка. */
        SITE_OPEN,
        /** Нет загруженного жителя с ролью строителя. */
        NO_BUILDER,
        /** Часть территории не загружена: кровати посчитать нельзя, решения нет. */
        UNLOADED,
        /** Кроватей хватает. */
        ENOUGH_BEDS
    }

    /** {@code residents} — взрослые жители на территории, {@code beds} — ванильные кровати с POI HOME на территории. */
    public record Input(boolean siteOpen, boolean hasBuilder, boolean territoryLoaded, int residents, int beds) {
        public Input {
            if (residents < 0 || beds < 0) throw new IllegalArgumentException("Negative count");
        }

        public int freeBeds() { return beds - residents; }
    }

    private HousingRule() {}

    /** Порядок проверок: открытая стройка, строитель, загрузка территории, кровати. */
    public static Decision decide(Input input) {
        if (input.siteOpen()) return Decision.SITE_OPEN;
        if (!input.hasBuilder()) return Decision.NO_BUILDER;
        if (!input.territoryLoaded()) return Decision.UNLOADED;
        return input.freeBeds() < SPARE_BEDS ? Decision.BUILD : Decision.ENOUGH_BEDS;
    }
}
