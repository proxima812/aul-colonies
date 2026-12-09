package net.aulcolonies.construction;

/**
 * Первое правило плана развития (этап 6, «жильё ↔ население»): поселению нужен дом, когда свободных кроватей меньше
 * запаса {@link #spareBeds(int)}. Свободная кровать нужна ванильному размножению, поэтому без неё население не растёт.
 * Запас растёт вместе с населением (план роста, docs/GROWTH_PLAN.md, R1): большое поселение рождает несколько детей
 * одновременно, и дом начинается заранее, пока кровати ещё есть, а не после того, как размножение остановилось.
 * Нужда в доме ({@link #needsHousing}) не зависит от строителя: по ней планировщик рабочей силы назначает строителя,
 * поэтому {@link Decision#NO_BUILDER} — временное состояние до назначения.
 * Правило только решает; участок выбирает {@link PlotPlanner}, а строит житель-строитель.
 */
public final class HousingRule {
    /** Наименьший запас свободных кроватей: маленькому поселению хватает одной. */
    public static final int SPARE_BEDS = 1;
    /** Ещё одна свободная кровать в запасе на каждые столько жителей (вместе с детьми). Начальное значение, не баланс. */
    public static final int RESIDENTS_PER_SPARE_BED = 4;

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

        /** Запас свободных кроватей для этого населения. */
        public int spareBeds() { return HousingRule.spareBeds(residents); }
    }

    private HousingRule() {}

    /**
     * Запас свободных кроватей: {@link #SPARE_BEDS}, но не меньше одной кровати на каждые {@link #RESIDENTS_PER_SPARE_BED}
     * жителей с округлением вверх (2 жителя — 1, 8 — 2, 12 — 3).
     */
    public static int spareBeds(int residents) {
        if (residents < 0) throw new IllegalArgumentException("Negative residents");
        return Math.max(SPARE_BEDS, Math.ceilDiv(residents, RESIDENTS_PER_SPARE_BED));
    }

    /** Кроватей в большом доме (R6) — его стоит строить, когда нехватка не меньше этого числа. */
    public static final int FAMILY_HOUSE_BEDS = 4;
    /** Нехватка кроватей, с которой выгоднее большой дом, чем малый на две кровати. */
    public static final int FAMILY_HOUSE_SHORTAGE = 2;

    /** Чего не хватает до запаса: {@code spareBeds − freeBeds}, не меньше нуля. */
    public static int shortage(Input input) {
        return Math.max(0, input.spareBeds() - input.freeBeds());
    }

    /** Большой дом (R6), если не хватает хотя бы {@link #FAMILY_HOUSE_SHORTAGE} кроватей; иначе малый. */
    public static boolean familyHouse(Input input) {
        return shortage(input) >= FAMILY_HOUSE_SHORTAGE;
    }

    /**
     * Нужно ли поселению жильё: территория загружена и свободных кроватей меньше запаса. Строитель и открытая стройка
     * не учитываются — это спрос, а не решение начать стройку.
     */
    public static boolean needsHousing(Input input) {
        return input.territoryLoaded() && input.freeBeds() < input.spareBeds();
    }

    /** Порядок проверок: открытая стройка, загрузка территории, кровати, строитель. */
    public static Decision decide(Input input) {
        if (input.siteOpen()) return Decision.SITE_OPEN;
        if (!input.territoryLoaded()) return Decision.UNLOADED;
        if (!needsHousing(input)) return Decision.ENOUGH_BEDS;
        return input.hasBuilder() ? Decision.BUILD : Decision.NO_BUILDER;
    }
}
