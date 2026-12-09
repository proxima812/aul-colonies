package net.aulcolonies.village;

import java.util.Optional;

/**
 * Уровень поселения — видимая цель развития для деревни и игрока: по числу жителей и домов, построенных модом (меток
 * построек). Пороги — стартовые значения, не баланс. Уровень пока только показывается; открывать по нему чертежи и
 * должности — следующий шаг.
 */
public enum VillageTier {
    HAMLET("хутор", 0, 0),
    VILLAGE("деревня", 6, 1),
    LARGE_VILLAGE("село", 12, 3),
    TOWN("город", 25, 6);

    private final String label;
    private final int residents;
    private final int buildings;

    VillageTier(String label, int residents, int buildings) {
        this.label = label;
        this.residents = residents;
        this.buildings = buildings;
    }

    public String label() { return label; }
    public int residents() { return residents; }
    public int buildings() { return buildings; }

    public static VillageTier of(int residents, int buildings) {
        var result = HAMLET;
        for (var tier : values()) if (residents >= tier.residents && buildings >= tier.buildings) result = tier;
        return result;
    }

    public Optional<VillageTier> next() {
        return ordinal() + 1 < values().length ? Optional.of(values()[ordinal() + 1]) : Optional.empty();
    }

    /** Что осталось до следующего уровня словами, например «до села: жителей 8/12, домов 1/3». */
    public static String progress(int residents, int buildings) {
        var current = of(residents, buildings);
        return current.next().map(next -> "до уровня «" + next.label + "»: жителей " + residents + "/" + next.residents
                + ", домов " + buildings + "/" + next.buildings).orElse("высший уровень");
    }
}
