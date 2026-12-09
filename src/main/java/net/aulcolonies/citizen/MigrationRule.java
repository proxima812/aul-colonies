package net.aulcolonies.citizen;

/**
 * Переселение (рост без спавна): деревня принимает жителя, если у неё есть свободные кровати сверх одной (одну оставляем
 * размножению) и еды на складе не меньше нормы. Отдаёт жителя переполненная деревня: свободных кроватей нет, а взрослых
 * больше {@link #DONOR_MIN_ADULTS}. Бездомный житель вне территорий уходит в ближайшую принимающую деревню.
 */
public final class MigrationRule {
    public static final int DONOR_MIN_ADULTS = 4;
    /** Переселенцев в деревню за одну проверку плана развития. */
    public static final int PER_CHECK = 1;

    private MigrationRule() {}

    public static boolean accepts(int freeBeds, long food, long foodNorm) {
        return freeBeds >= 2 && food >= foodNorm;
    }

    public static boolean donates(int freeBeds, int adults) {
        return freeBeds <= 0 && adults > DONOR_MIN_ADULTS;
    }
}
