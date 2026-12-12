package net.aulcolonies.citizen;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/** Единое определение роли: ID для сохранения, ключ перевода и цвет тега. */
public enum Profession {
    UNASSIGNED(0xAAAAAA, "Unassigned"),
    BUILDER(0xFFAA00, "Builder"),
    FARMER(0x55FF55, "Farmer"),
    LUMBERJACK(0x00AA00, "Lumberjack"),
    CRAFTER(0x55FFFF, "Crafter"),
    COURIER(0xFF55FF, "Courier"),
    SMELTER(0xFF5555, "Smelter"),
    QUARRYMAN(0x5555FF, "Quarryman"),
    SHEPHERD(0xFFFFFF, "Shepherd"),
    HEALER(0xF06B92, "Healer"),
    HERDER(0xC38B56, "Herder"),
    KEEPER(0xD6AC78, "Warehouse keeper"),
    MINER(0x8596B8, "Miner"),
    GUARD(0xAA0000, "Guard"),
    MERCHANT(0xFFD700, "Merchant"),
    /** Алхимик (M6): варит ванильные зелья на варочной стойке территории. */
    ALCHEMIST(0x9B59D0, "Alchemist"),
    /** Переселенец (P11): временная закреплённая роль основателя дочерней деревни. */
    SETTLER(0xC08040, "Settler"),
    /** Разведчик (J4): обходит окрестности и заполняет карту находок для нового поселения. */
    SCOUT(0x7FB069, "Scout"),
    /** Воин (M3): бой ближнего боя на территории; основа боевых ролей (лучник, маг, всадник). */
    WARRIOR(0xC0C0C0, "Warrior"),
    /** Лучник (M5): стреляет из лука стрелами со склада по врагам на территории. */
    ARCHER(0x6B8E23, "Archer"),
    /** Маг-колдун (M7): в бою бросает взрывные зелья со склада — вред во врагов, лечение и силу в своих бойцов. */
    MAGE(0x3F51B5, "Mage");

    private final int color;
    private final String englishName;

    Profession(int color, String englishName) {
        this.color = color;
        this.englishName = englishName;
    }

    public String id() { return name().toLowerCase(Locale.ROOT); }
    public int color() { return color; }
    public String englishName() { return englishName; }
    public String translationKey() { return "profession.aul_colonies." + id(); }

    public static Optional<Profession> byId(String id) {
        return Arrays.stream(values()).filter(profession -> profession.id().equals(id)).findFirst();
    }
}
