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
    /** Сдача по заказу (G8): очков за изумруд стоимости сданного по ценам прилавка (см. {@link #contribution}). */
    public static final int CONTRIBUTION_PER_EMERALD = 1;
    /** Сколько игровых дней без вклада репутация держится, прежде чем начать убывать (G8). */
    public static final long DECAY_GRACE_DAYS = 3;
    /** На сколько очков за игровой день репутация приближается к нулю после передышки (G8). */
    public static final int DECAY_PER_DAY = 1;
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

    /**
     * Репутация за сдачу по заказу (G8), соразмерно вкладу: {@link #CONTRIBUTION_PER_EMERALD} за каждый целый изумруд
     * стоимости, считая нарастающим итогом по заявке ({@code before} — уже сдано по ней). Так мелкие сдачи по одному
     * предмету дают в сумме столько же, сколько одна большая, и не больше.
     */
    public static int contribution(long before, long amount, int maxStack) {
        if (amount <= 0 || before < 0) return 0;
        long per = net.aulcolonies.economy.MarketPlan.buyBatch(maxStack);
        long emeralds = (before + amount) / per - before / per;
        return (int) Math.min(MAX - MIN, emeralds * CONTRIBUTION_PER_EMERALD);
    }

    /**
     * Репутация после {@code idleDays} игровых дней без вклада (G8): первые {@link #DECAY_GRACE_DAYS} дня держится, затем
     * каждый день приближается к нулю на {@link #DECAY_PER_DAY} — и плюс, и минус; ноль не переходит.
     */
    public static int decayed(int score, long idleDays) {
        long steps = Math.max(0, idleDays - DECAY_GRACE_DAYS);
        if (steps == 0 || score == 0) return score;
        long amount = steps >= Integer.MAX_VALUE / DECAY_PER_DAY ? Integer.MAX_VALUE : steps * DECAY_PER_DAY;
        return score > 0 ? (int) Math.max(0, score - amount) : (int) Math.min(0, score + amount);
    }

    /**
     * День отсчёта убывания после изменения репутации (G8): вклад (рост) начинает отсчёт заново с {@code today}; потеря
     * сохраняет набранный простой, чтобы удар или кража не останавливали убывание.
     */
    public static long since(long previous, long today, int delta) {
        if (delta > 0) return today;
        return today - Math.min(Math.max(0, today - previous), DECAY_GRACE_DAYS);
    }

    /** Стоимость предметов в изумрудах по ценам покупки прилавка: четверть стопки — один изумруд. */
    public static double value(long count, int maxStack) {
        return (double) count / Math.max(1, maxStack / 4);
    }
}
