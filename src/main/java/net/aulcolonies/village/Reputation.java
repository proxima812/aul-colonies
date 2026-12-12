package net.aulcolonies.village;

/**
 * Правила репутации игрока у одной деревни (P6). Чистые числа и пороги; хранение и события — в адаптере. Значения —
 * стартовые, не баланс.
 */
public final class Reputation {
    public static final int MIN = -100;
    public static final int MAX = 100;

    public static final int HIT = -10;
    public static final int KILL_VILLAGER = -50;
    public static final int KILL_GOLEM = -30;
    public static final int KILL_MONSTER = 1;
    /** Сделка, в которой игрок продал деревне нужное ей. */
    public static final int HELP_TRADE = 2;
    /** Член деревни выполнил заказ работы с доски поселения (G2). */
    public static final int ORDER_DONE = 3;
    /** За единицу стоимости (изумруд по ценам прилавка): подарок — плюс, кража — вдвое больше минус. */
    public static final int GIFT_PER_EMERALD = 1;
    public static final int THEFT_PER_EMERALD = -2;
    /** Сколько тиков взятое со склада можно вернуть, прежде чем это станет кражей (30 секунд). */
    public static final int GRACE_TICKS = 600;
    /** Первый удар жителя прощается с предупреждением; следующий прощённый — не раньше чем через игровой день. */
    public static final long WARNING_COOLDOWN = 24000;

    public enum Standing {
        OUTCAST("изгой", "outcast"), SUSPECT("подозрительный", "suspect"), NEUTRAL("нейтральный", "neutral"),
        FRIEND("друг деревни", "friend of the village"), HONORED("почётный гость", "honored guest");

        private final String label;
        private final String english;

        Standing(String label, String english) { this.label = label; this.english = english; }

        public String label() { return label; }
        public String label(boolean russian) { return russian ? label : english; }
    }

    private Reputation() {}

    public static int clamp(long value) {
        return (int) Math.max(MIN, Math.min(MAX, value));
    }

    public static Standing standing(int score) {
        if (score <= -50) return Standing.OUTCAST;
        if (score < -10) return Standing.SUSPECT;
        if (score >= 50) return Standing.HONORED;
        if (score >= 20) return Standing.FRIEND;
        return Standing.NEUTRAL;
    }

    /** Деревня торгует с игроком, пока он не изгой. */
    public static boolean trades(int score) {
        return standing(score) != Standing.OUTCAST;
    }

    /** Множитель партии, которую деревня продаёт за изумруд: друзьям больше, почётным гостям вдвое. */
    public static double sellMultiplier(int score) {
        return switch (standing(score)) {
            case HONORED -> 2.0;
            case FRIEND -> 1.5;
            default -> 1.0;
        };
    }

    /**
     * Итог окна возврата: {@code value} — чистая стоимость в изумрудах (плюс — игрок положил, минус — взял).
     * Изменение репутации округляется к нулю; мелочь дешевле изумруда не считается.
     */
    public static int settle(double value) {
        if (value >= 1) return (int) Math.floor(value) * GIFT_PER_EMERALD;
        if (value <= -1) return (int) Math.floor(-value) * THEFT_PER_EMERALD;
        return 0;
    }

    /** Стоимость предметов в изумрудах по ценам покупки прилавка: четверть стопки — один изумруд. */
    public static double value(long count, int maxStack) {
        return (double) count / Math.max(1, maxStack / 4);
    }
}
