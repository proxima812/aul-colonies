package net.aulcolonies.governance;

import java.util.ArrayList;

/**
 * Правила дипломатии между фракциями (G17): как события меняют оценку, как NPC-глава (раис-житель государства или мэр-житель
 * одиночной деревни) решает о статусе и что статус меняет в игре. Чистые детерминированные правила без классов Minecraft;
 * объяснение — по тем же порогам в адаптере {@code VillageDiplomacy}.
 *
 * <p><b>Решение NPC</b> ({@link #rule}) раз в день по оценке, с запасом между порогами, чтобы статус не мигал:
 * <ul>
 *   <li>союз — когда обе стороны с NPC-главой и оценка не ниже {@link #ALLY_SCORE}; NPC-глава разрывает союз (мир), если
 *   оценка упала ниже {@link #BREAK_SCORE};</li>
 *   <li>вражду NPC-глава объявляет сам при оценке не выше {@link #HOSTILE_SCORE}; мир после вражды двум NPC-главам — с
 *   {@link #PEACE_SCORE}; если у стороны глава-игрок, вражда держится до мира по командам;</li>
 *   <li>напряжённость наступает сама при мире и оценке не выше {@link #TENSION_SCORE} и уходит выше {@link #CALM_SCORE},
 *   кто бы ни был главой.</li>
 * </ul>
 * Глава-игрок предлагает союз или мир командой; NPC-глава другой стороны соглашается по {@link #accepts}.
 */
public final class Diplomacy {
    public static final int MIN_SCORE = -100;
    public static final int MAX_SCORE = 100;
    /** Без событий оценка возвращается к нулю на столько очков в игровой день. */
    public static final int DECAY_PER_DAY = 1;
    public static final int ALLY_SCORE = 50;
    public static final int BREAK_SCORE = 20;
    public static final int TENSION_SCORE = -20;
    public static final int CALM_SCORE = -10;
    public static final int HOSTILE_SCORE = -50;
    public static final int PEACE_SCORE = -20;
    /** NPC-глава принимает союз от главы-игрока с такой оценки. */
    public static final int ALLY_ACCEPT = 30;
    /** NPC-глава принимает мир после вражды от главы-игрока с такой оценки. */
    public static final int PEACE_ACCEPT = -30;

    /** Изменения оценки за событие. */
    public static final int TRADE = 2;
    public static final int RAID_AID = 2;
    public static final int BORDER = -2;
    public static final int HIT = -3;
    public static final int KILL_GOLEM = -10;
    public static final int KILL_VILLAGER = -15;
    public static final int DECLARE = -10;

    private Diplomacy() {}

    /** Предел суммы изменений одной причины за игровой день (по модулю; 0 — без предела). */
    public static int cap(Relation.Cause cause) {
        return switch (cause) {
            case TRADE, GIFT -> 10;
            case RAID_AID -> 20;
            case BORDER -> 6;
            case THEFT -> 30;
            case AGGRESSION, DECLARED -> 0;
        };
    }

    /** Оценка через {@code days} дней без событий: к нулю на {@link #DECAY_PER_DAY} в день. */
    public static int decayed(int score, long days) {
        if (days <= 0 || score == 0) return score;
        long step = Math.min(Math.abs((long) score), days * DECAY_PER_DAY);
        return (int) (score > 0 ? score - step : score + step);
    }

    /** Отношение на сегодня: оценка с убыванием, устаревшее предложение снято. */
    public static Relation settle(Relation relation, long today) {
        var next = relation.day() >= today ? relation : relation.withScore(decayed(relation.score(), today - relation.day()), today);
        return next.offer().filter(offer -> !offer.fresh(today)).isPresent() ? next.withOffer(java.util.Optional.empty()) : next;
    }

    /**
     * Событие: оценка меняется на {@code delta}, но сумма одной причины за день не выходит за {@link #cap}; события дня и
     * причины складываются в одну запись. Ничего не изменилось — то же отношение.
     */
    public static Relation record(Relation relation, Relation.Cause cause, int delta, long today) {
        var settled = settle(relation, today);
        if (delta == 0) return settled;
        var events = new ArrayList<>(settled.events());
        int index = -1;
        for (int at = 0; at < events.size(); at++) {
            var event = events.get(at);
            if (event.day() == today && event.cause() == cause) index = at;
        }
        int before = index < 0 ? 0 : events.get(index).delta();
        int limit = cap(cause);
        int total = limit == 0 ? before + delta : Math.clamp((long) before + delta, -limit, limit);
        int applied = total - before;
        if (applied == 0) return settled;
        int score = Math.clamp((long) settled.score() + applied, MIN_SCORE, MAX_SCORE);
        if (index >= 0) events.remove(index);
        events.add(new Relation.Event(today, cause, total));
        return settled.withScore(score, today).withEvents(events);
    }

    /**
     * Статус на сегодня по правилу NPC-глав ({@code firstNpc}, {@code secondNpc} — глава стороны NPC). Оценка берётся из
     * отношения, уже приведённого к сегодняшнему дню ({@link #settle}).
     */
    public static Relation.Status rule(Relation relation, boolean firstNpc, boolean secondNpc) {
        int score = relation.score();
        boolean anyNpc = firstNpc || secondNpc;
        boolean bothNpc = firstNpc && secondNpc;
        return switch (relation.status()) {
            case HOSTILITY -> bothNpc && score >= PEACE_SCORE ? calm(score) : Relation.Status.HOSTILITY;
            case ALLIANCE -> anyNpc && score < BREAK_SCORE ? calm(score) : Relation.Status.ALLIANCE;
            case PEACE, TENSION -> {
                if (anyNpc && score <= HOSTILE_SCORE) yield Relation.Status.HOSTILITY;
                if (bothNpc && score >= ALLY_SCORE) yield Relation.Status.ALLIANCE;
                if (relation.status() == Relation.Status.PEACE) yield score <= TENSION_SCORE ? Relation.Status.TENSION : Relation.Status.PEACE;
                yield score > CALM_SCORE ? Relation.Status.PEACE : Relation.Status.TENSION;
            }
        };
    }

    /** Мир или напряжённость по оценке — статус после разрыва союза или окончания вражды. */
    public static Relation.Status calm(int score) {
        return score <= TENSION_SCORE ? Relation.Status.TENSION : Relation.Status.PEACE;
    }

    /** Согласится ли NPC-глава на предложение главы-игрока: союз — с {@link #ALLY_ACCEPT}, мир — с {@link #PEACE_ACCEPT}. */
    public static boolean accepts(Relation.Status wanted, int score) {
        return switch (wanted) {
            case ALLIANCE -> score >= ALLY_ACCEPT;
            case PEACE -> score >= PEACE_ACCEPT;
            default -> false;
        };
    }

    /**
     * Цена сделки торговца (P9) в изумрудах: {@code count} предметов партиями по {@code batch} за изумруд; союз — на четверть
     * дешевле, напряжённость — в полтора раза дороже, не меньше одного изумруда; вражда — сделки нет ({@code -1}).
     */
    public static int price(long count, int batch, Relation.Status status) {
        long numerator = switch (status) {
            case ALLIANCE -> 3;
            case PEACE -> 4;
            case TENSION -> 6;
            case HOSTILITY -> -1;
        };
        if (numerator < 0) return -1;
        return (int) Math.max(1, count * numerator / (4L * Math.max(1, batch)));
    }

    /** Торгуют ли поселения фракций с этим статусом. */
    public static boolean trades(Relation.Status status) { return status != Relation.Status.HOSTILITY; }

    /** Переселяются ли жители между фракциями с этим статусом. */
    public static boolean migrates(Relation.Status status) { return status != Relation.Status.HOSTILITY; }

    /** Помогают ли бойцы при рейде у этой фракции. */
    public static boolean aids(Relation.Status status) { return status == Relation.Status.ALLIANCE; }

    /** Запись можно не хранить: мир, оценка 0, без предложения и без событий за последнюю неделю. */
    public static boolean idle(Relation relation, long today) {
        return relation.status() == Relation.Status.PEACE && relation.score() == 0 && relation.offer().isEmpty()
                && relation.events().stream().allMatch(event -> today - event.day() > State.WEEK_DAYS);
    }
}
