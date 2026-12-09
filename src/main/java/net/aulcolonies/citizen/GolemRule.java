package net.aulcolonies.citizen;

/**
 * Сколько железных големов деревня собирает сама (стражник, волна 6): ни одного на хуторе меньше {@link #MIN_RESIDENTS}
 * жителей, иначе один на каждые {@link #RESIDENTS_PER_GOLEM} жителей, не меньше одного. Голем собирается ванильно из
 * четырёх железных блоков и вырезанной тыквы — только из реальных предметов склада.
 */
public final class GolemRule {
    public static final int MIN_RESIDENTS = 6;
    public static final int RESIDENTS_PER_GOLEM = 10;
    public static final int IRON_BLOCKS = 4;

    private GolemRule() {}

    public static int wanted(int residents) {
        if (residents < 0) throw new IllegalArgumentException("Negative residents");
        return residents < MIN_RESIDENTS ? 0 : Math.max(1, residents / RESIDENTS_PER_GOLEM);
    }

    /** Сколько големов собрать сейчас: нужное минус уже живущие на территории. */
    public static int shortfall(int residents, int golems) {
        return Math.max(0, wanted(residents) - Math.max(0, golems));
    }
}
