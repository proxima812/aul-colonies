package net.aulcolonies.governance;

import java.util.Optional;

/**
 * Одобрение мэра и отзыв (G9, docs/GOVERNANCE_PLAN.md, «Выборы», пункт «Отзыв»). Чистые правила без классов Minecraft;
 * детерминированы — без случайности, зависят только от состояния поселения.
 *
 * <p><b>Одобрение</b> — доля взрослых жителей, у которых в норме большинство показателей участка (не меньше
 * {@link #NORM_INDICATORS} из трёх): еда на складе не ниже нормы, своя кровать у жителя, очередь заказов в норме (заказов
 * на доске не больше {@link #ORDERS_PER_ADULT} на взрослого и запрос к игроку ждёт не дольше {@link #REQUEST_WAIT_DAYS}
 * дн.). Еда и очередь общие для участка (пока участок — вся деревня), кровать — у каждого жителя своя.
 *
 * <p><b>Отзыв:</b> одобрение ниже {@link #RECALL_PERCENT}% {@link #RECALL_DAYS} проверенных дня подряд вызывает досрочные
 * выборы. Пропущенный день (территория не загружена) прерывает счёт.
 */
public final class Approval {
    public static final int RECALL_PERCENT = 30;
    public static final int RECALL_DAYS = 3;
    /** Сколько из трёх показателей должно быть в норме, чтобы житель одобрял мэра. */
    public static final int NORM_INDICATORS = 2;
    /** Очередь в норме, пока заказов на доске не больше стольких на взрослого жителя. */
    public static final int ORDERS_PER_ADULT = 3;
    /** Очередь в норме, пока самый старый запрос к игроку ждёт не дольше стольких игровых дней. */
    public static final int REQUEST_WAIT_DAYS = 3;

    /** Показатели участка на день: взрослые жители, из них с кроватью, еда и очередь заказов в норме. */
    public record Survey(int adults, int housed, boolean food, boolean queue) {
        public Survey {
            adults = Math.max(0, adults);
            housed = Math.max(0, Math.min(housed, adults));
        }
    }

    /** Одобрение за день {@code day}: показатели, процент и сколько проверенных дней подряд оно ниже порога (включая этот). */
    public record State(long day, Survey survey, int percent, int lowDays) {
        public State {
            percent = Math.max(0, Math.min(100, percent));
            lowDays = Math.max(0, lowDays);
        }
    }

    private Approval() {}

    /** Очередь заказов в норме: заказов не больше {@link #ORDERS_PER_ADULT} на взрослого и запрос к игроку ждёт не дольше {@link #REQUEST_WAIT_DAYS} дн. */
    public static boolean queueInNorm(int orders, int adults, int oldestRequestDays) {
        return orders <= (long) ORDERS_PER_ADULT * Math.max(1, adults) && oldestRequestDays <= REQUEST_WAIT_DAYS;
    }

    /** Доля одобряющих взрослых жителей, 0–100 (округление вниз); без взрослых — 100: отзывать некому. */
    public static int percent(Survey survey) {
        if (survey.adults() == 0) return 100;
        int shared = (survey.food() ? 1 : 0) + (survey.queue() ? 1 : 0);
        int approving;
        if (shared >= NORM_INDICATORS) approving = survey.adults();
        else if (shared + 1 >= NORM_INDICATORS) approving = survey.housed();
        else approving = 0;
        return (int) (100L * approving / survey.adults());
    }

    /**
     * Одобрение за день {@code day} после прежнего: счёт дней ниже порога растёт, только если прежний замер был вчера.
     * Повторный замер в тот же день заменяет показатели, но не прибавляет день.
     */
    public static State next(Optional<State> previous, long day, Survey survey) {
        int percent = percent(survey);
        boolean low = percent < RECALL_PERCENT;
        int before = previous.filter(state -> state.day() == day).map(state -> state.lowDays() - (state.percent() < RECALL_PERCENT ? 1 : 0))
                .or(() -> previous.filter(state -> state.day() == day - 1).map(State::lowDays)).orElse(0);
        return new State(day, survey, percent, low ? Math.max(0, before) + 1 : 0);
    }

    /** Пора отзывать мэра: одобрение ниже порога {@link #RECALL_DAYS} дня подряд. */
    public static boolean recall(State state) {
        return state.lowDays() >= RECALL_DAYS;
    }
}
