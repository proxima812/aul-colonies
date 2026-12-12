package net.aulcolonies.citizen;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/** Выбор следующего рейса после кормления. Возраст заявки относится только к текущей сессии. */
public final class DeliveryPlanner {
    private DeliveryPlanner() {}

    public enum Kind { CONSTRUCTION, PICKUP }

    public record Offer(Kind kind, String id, long since, double distanceSquared) {
        long priority(long now) {
            return (kind == Kind.CONSTRUCTION ? 1 : 0) + Math.min(10, Math.max(0, now - since) / 200);
        }
    }

    public static Optional<Offer> next(List<Offer> offers, long now) {
        return offers.stream().min(Comparator.<Offer>comparingLong(offer -> offer.priority(now)).reversed()
                .thenComparingLong(Offer::since).thenComparingDouble(Offer::distanceSquared)
                .thenComparing(Offer::id));
    }
}
