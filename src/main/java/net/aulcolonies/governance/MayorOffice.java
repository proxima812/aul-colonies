package net.aulcolonies.governance;

import java.util.Collection;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Должность мэра деревни (G1): кто её занимает. До выборов (G3) мэр назначается без голосования: действующий мэр
 * остаётся, пока он взрослый житель поселения; иначе должность сразу занимает взрослый житель с наибольшей оценкой.
 * Оценка пока — детерминированное смешение UUID поселения и жителя: одинакова между рестартами и у разных поселений
 * различается. Репутацию по вкладу (G2) она заменит позже. Чистая логика без классов Minecraft.
 */
public final class MayorOffice {
    /** Житель поселения: UUID и взрослый ли (дети должность не занимают). */
    public record Candidate(UUID id, boolean adult) {
        public Candidate { Objects.requireNonNull(id, "id"); }
    }

    private MayorOffice() {}

    /** Мэр поселения после проверки; пусто, если взрослых жителей нет. */
    public static Optional<UUID> appoint(UUID village, Optional<UUID> current, Collection<Candidate> residents) {
        Objects.requireNonNull(village, "village");
        Objects.requireNonNull(current, "current");
        if (current.isPresent() && residents.stream().anyMatch(candidate -> candidate.adult() && candidate.id().equals(current.get()))) {
            return current;
        }
        UUID best = null;
        long bestScore = Long.MIN_VALUE;
        for (var candidate : residents) {
            if (!candidate.adult()) continue;
            long score = score(village, candidate.id());
            if (best == null || score > bestScore || (score == bestScore && candidate.id().compareTo(best) < 0)) {
                best = candidate.id();
                bestScore = score;
            }
        }
        return Optional.ofNullable(best);
    }

    /** Оценка жителя для должности в поселении: смешение битов UUID (SplitMix64), без случайности. */
    public static long score(UUID village, UUID resident) {
        long x = village.getMostSignificantBits() ^ Long.rotateLeft(village.getLeastSignificantBits(), 31)
                ^ resident.getMostSignificantBits() * 0x9E3779B97F4A7C15L ^ resident.getLeastSignificantBits();
        x = (x ^ (x >>> 30)) * 0xBF58476D1CE4E5B9L;
        x = (x ^ (x >>> 27)) * 0x94D049BB133111EBL;
        return x ^ (x >>> 31);
    }
}
