package net.aulcolonies.governance;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Отношение двух фракций (G17): статус, числовая оценка и последние события, которые её меняли. Чистая неизменяемая модель
 * без классов Minecraft; хранится в реестре {@link States} рядом с государствами и фракциями. Правила изменения — в
 * {@link Diplomacy}.
 *
 * <p><b>Пара</b> — ключи фракций {@link States#factionId} в порядке {@code first < second} (конструктор упорядочивает сам),
 * поэтому у пары одна запись. <b>Оценка</b> — от {@link Diplomacy#MIN_SCORE} до {@link Diplomacy#MAX_SCORE} на день
 * {@link #day}; без событий она возвращается к нулю ({@link Diplomacy#decayed}). <b>Статус</b> меняется правилом NPC-глав или
 * командой главы-игрока; {@link #since} и {@link #by} — когда и кем он установлен. <b>Предложение</b> ({@link #offer}) — союз
 * или мир от главы-игрока одной стороны, которого ждёт глава-игрок другой.
 */
public record Relation(UUID first, UUID second, int score, long day, Status status, long since, Actor by, Optional<Offer> offer,
                       List<Event> events) {
    /** Сколько последних событий (по дню и причине) хранится для объяснения. */
    public static final int MAX_EVENTS = 8;

    /** Статус отношения. */
    public enum Status {
        /** Союз: торговля со скидкой, бойцы помогают при рейде. */
        ALLIANCE,
        /** Мир: обычная торговля и переселение. */
        PEACE,
        /** Напряжённость: торговля дороже; наступает сама при низкой оценке. */
        TENSION,
        /** Вражда: ни торговли, ни переселения между фракциями. */
        HOSTILITY
    }

    /** Кто установил статус. */
    public enum Actor { RULE, PLAYER, OPERATOR }

    /** Причина изменения оценки. */
    public enum Cause {
        /** Сделка торговца между поселениями фракций (P9). */
        TRADE,
        /** Подарок складу от игрока-члена другой фракции (P6). */
        GIFT,
        /** Кража со склада игроком-членом другой фракции (P6). */
        THEFT,
        /** Помощь при рейде: игрок или боец другой фракции убил врага на территории под рейдом. */
        RAID_AID,
        /** Удар или убийство жителя или голема игроком-членом другой фракции. */
        AGGRESSION,
        /** Нарушение границ: игрок-член фракции при напряжённости или вражде вошёл на территорию. */
        BORDER,
        /** Объявление вражды главой. */
        DECLARED
    }

    /** События одного дня и одной причины складываются в одну запись. */
    public record Event(long day, Cause cause, int delta) {
        public Event { Objects.requireNonNull(cause, "cause"); }
    }

    /** Предложение союза или мира от главы-игрока фракции {@code from}. */
    public record Offer(UUID from, Status status, long day) {
        public Offer {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(status, "status");
        }

        public boolean fresh(long today) { return today - day <= States.PROPOSAL_DAYS; }
    }

    public Relation {
        Objects.requireNonNull(first, "first");
        Objects.requireNonNull(second, "second");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(by, "by");
        Objects.requireNonNull(offer, "offer");
        if (first.equals(second)) throw new IllegalArgumentException("relation of a faction with itself");
        if (first.compareTo(second) > 0) {
            var swap = first;
            first = second;
            second = swap;
        }
        score = Math.clamp(score, Diplomacy.MIN_SCORE, Diplomacy.MAX_SCORE);
        var list = new ArrayList<>(events);
        while (list.size() > MAX_EVENTS) list.removeFirst();
        events = List.copyOf(list);
        var sides = List.of(first, second);
        offer = offer.filter(value -> sides.contains(value.from()));
    }

    /** Новое отношение без событий: мир, оценка 0. */
    public static Relation of(UUID a, UUID b, long day) {
        return new Relation(a, b, 0, day, Status.PEACE, day, Actor.RULE, Optional.empty(), List.of());
    }

    public boolean involves(UUID faction) { return first.equals(faction) || second.equals(faction); }

    public boolean pair(UUID a, UUID b) { return involves(a) && involves(b) && !a.equals(b); }

    /** Другая сторона пары. */
    public UUID other(UUID faction) { return first.equals(faction) ? second : first; }

    public Relation withScore(int value, long today) { return new Relation(first, second, value, today, status, since, by, offer, events); }

    public Relation withStatus(Status value, long today, Actor actor) {
        return new Relation(first, second, score, day, value, today, actor, Optional.empty(), events);
    }

    public Relation withOffer(Optional<Offer> value) { return new Relation(first, second, score, day, status, since, by, value, events); }

    Relation withEvents(List<Event> value) { return new Relation(first, second, score, day, status, since, by, offer, value); }

    /** Ключ {@code from} заменён на {@code to} (одиночное поселение стало государством, государство распалось). */
    Relation rekey(UUID from, UUID to) {
        var a = first.equals(from) ? to : first;
        var b = second.equals(from) ? to : second;
        var moved = offer.map(value -> value.from().equals(from) ? new Offer(to, value.status(), value.day()) : value);
        return new Relation(a, b, score, day, status, since, by, moved, events);
    }
}
