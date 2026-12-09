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

    /** Чего не хватает до запаса: {@code spareBeds − freeBeds}, не меньше нуля. */
    public static int shortage(Input input) {
        return Math.max(0, input.spareBeds() - input.freeBeds());
    }

    /** Жилой чертёж из библиотеки: ID и число кроватей. */
    public record House(String id, int beds) {}

    /**
     * Порядок попыток жилых чертежей (R6, разнообразие): сначала самые вместительные из тех, что не больше нужного
     * ({@code max(2, нехватка)}), затем меньшие, затем остальные по возрастанию. Среди равных по кроватям чертёж
     * чередуется по {@code built} — числу уже построенных домов, — чтобы деревня не состояла из одинаковых домов.
     */
    public static java.util.List<String> housingOrder(java.util.Collection<House> houses, int shortage, int built) {
        int wanted = Math.max(2, shortage);
        var fitting = new java.util.TreeMap<Integer, java.util.List<String>>(java.util.Comparator.reverseOrder());
        var larger = new java.util.TreeMap<Integer, java.util.List<String>>();
        for (var house : houses) {
            if (house.beds() < 1) continue;
            (house.beds() <= wanted ? fitting : larger).computeIfAbsent(house.beds(), ignored -> new java.util.ArrayList<>()).add(house.id());
        }
        var order = new java.util.ArrayList<String>();
        for (var group : java.util.List.of(fitting, larger)) {
            for (var ids : group.values()) {
                var sorted = new java.util.ArrayList<>(ids);
                java.util.Collections.sort(sorted);
                java.util.Collections.rotate(sorted, -Math.floorMod(built, sorted.size()));
                order.addAll(sorted);
            }
        }
        return order;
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
