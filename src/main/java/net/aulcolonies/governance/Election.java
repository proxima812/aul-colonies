package net.aulcolonies.governance;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Выборы мэра деревни (G3, упрощённый вариант): кандидаты, оценки, голоса жителей и игроков, подсчёт и расписание срока.
 * Чистая логика без классов Minecraft; хранение и сообщения — в адаптере {@code VillageElections}.
 *
 * <p><b>Кандидаты:</b> действующий мэр (житель или игрок), до {@link #MAX_RESIDENT_CANDIDATES} других взрослых жителей с
 * наибольшей оценкой и игроки, заявившие кандидатуру при репутации не ниже {@link #MIN_PLAYER_REPUTATION}. Оценка жителя —
 * {@link MayorOffice#score} в шкале 0–1023, у действующего мэра плюс стаж ({@link #TENURE_BONUS} за срок подряд); оценка
 * игрока — репутация у деревни × {@link #REPUTATION_WEIGHT} (тоже плюс стаж, если он действующий мэр).
 *
 * <p><b>Голоса:</b> каждый взрослый житель голосует за кандидата с наибольшей суммой оценки и детерминированной поправки
 * от (поселение, номер срока, избиратель, кандидат) размахом ±{@link #VOTE_SWING}: без случайности и одинаково после
 * рестарта, но жители расходятся во мнениях, поэтому голоса игроков способны изменить исход. Игрок голосует один раз на
 * UUID, вес его голоса — один голос жителя. Ничья — меньший UUID.
 *
 * <p><b>Срок:</b> {@link #TERM_DAYS} игровых дней; выборы — в первый день следующего срока, окно голосования игроков —
 * последний день текущего.
 */
public final class Election {
    public static final int TERM_DAYS = 7;
    public static final int MAX_RESIDENT_CANDIDATES = 3;
    public static final int MIN_PLAYER_REPUTATION = 20;
    /** Очков оценки за каждый срок подряд у действующего мэра. */
    public static final int TENURE_BONUS = 40;
    public static final int MAX_TENURE_TERMS = 5;
    /** Очков оценки за единицу репутации игрока (репутация до 100 — до 1000 очков, как шкала жителей 0–1023). */
    public static final int REPUTATION_WEIGHT = 10;
    /** Размах поправки голоса жителя: от −VOTE_SWING до +VOTE_SWING. */
    public static final int VOTE_SWING = 250;
    /**
     * Мэр-игрок, которого не было на сервере больше стольких игровых дней, уступает действия NPC-заместителю — и. о. (G10).
     */
    public static final int ABSENCE_DAYS = 3;

    /**
     * Сколько полных игровых дней мэра-игрока нет: {@code today - seen}, где {@code seen} — последний день, когда он был на
     * сервере; не меньше нуля.
     */
    public static long absentDays(long seen, long today) { return Math.max(0, today - seen); }

    /** Мэр-игрок отсутствует дольше {@link #ABSENCE_DAYS} дней: за него действует и. о. (G10). */
    public static boolean absent(long seen, long today) { return absentDays(seen, today) > ABSENCE_DAYS; }

    /** Игрок, который может быть кандидатом: имя для вывода и репутация у деревни. */
    public record Player(UUID id, String name, int reputation) {
        public Player { Objects.requireNonNull(id, "id"); Objects.requireNonNull(name, "name"); }
    }

    /** Кандидат на бюллетене: житель или игрок и его оценка. */
    public record Contender(UUID id, boolean player, int rating) {
        public Contender { Objects.requireNonNull(id, "id"); }
    }

    /** Итог кандидата: голоса жителей и игроков. */
    public record Tally(UUID candidate, boolean player, int rating, int residentVotes, int playerVotes) {
        public int votes() { return residentVotes + playerVotes; }
    }

    /** Итог выборов: места по убыванию голосов (при равенстве — меньший UUID). */
    public record Result(List<Tally> ranking) {
        public Result { ranking = List.copyOf(ranking); }

        public Tally winner() { return ranking.getFirst(); }

        /** Заместитель: лучший по голосам житель после победителя — действует за мэра-игрока и заменяет выбывшего мэра-жителя. */
        public Optional<UUID> deputy() {
            return ranking.stream().skip(1).filter(tally -> !tally.player()).map(Tally::candidate).findFirst();
        }
    }

    private Election() {}

    /** Оценка жителя 0–1023: старшие 10 бит {@link MayorOffice#score}. */
    public static int rating(UUID village, UUID resident) {
        return (int) (MayorOffice.score(village, resident) >>> 54);
    }

    public static int tenureBonus(int streak) {
        return Math.max(0, Math.min(streak, MAX_TENURE_TERMS)) * TENURE_BONUS;
    }

    public static boolean canStand(int reputation) {
        return reputation >= MIN_PLAYER_REPUTATION;
    }

    /**
     * Бюллетень: действующий мэр (если он взрослый житель или игрок с достаточной репутацией), до трёх других взрослых
     * жителей с наибольшей оценкой и все допустимые игроки. Порядок — по убыванию оценки, затем по UUID.
     *
     * @param incumbent действующий мэр, если он есть
     * @param streak    сколько сроков подряд он уже у власти (для надбавки к оценке)
     */
    public static List<Contender> contenders(UUID village, Optional<UUID> incumbent, int streak,
                                             Collection<MayorOffice.Candidate> residents, Collection<Player> players) {
        Objects.requireNonNull(village, "village");
        Objects.requireNonNull(incumbent, "incumbent");
        int bonus = tenureBonus(streak);
        var byId = new HashMap<UUID, Contender>();
        for (var player : players) {
            if (!canStand(player.reputation())) continue;
            int rating = Math.min(player.reputation(), 100) * REPUTATION_WEIGHT + (incumbent.filter(player.id()::equals).isPresent() ? bonus : 0);
            byId.putIfAbsent(player.id(), new Contender(player.id(), true, rating));
        }
        var adults = residents.stream().filter(MayorOffice.Candidate::adult).map(MayorOffice.Candidate::id).distinct().toList();
        if (incumbent.isPresent() && adults.contains(incumbent.get())) {
            byId.put(incumbent.get(), new Contender(incumbent.get(), false, rating(village, incumbent.get()) + bonus));
        }
        adults.stream().filter(id -> !byId.containsKey(id))
                .map(id -> new Contender(id, false, rating(village, id)))
                .sorted(ORDER).limit(MAX_RESIDENT_CANDIDATES).forEach(contender -> byId.put(contender.id(), contender));
        return byId.values().stream().sorted(ORDER).toList();
    }

    private static final Comparator<Contender> ORDER = Comparator.comparingInt(Contender::rating).reversed().thenComparing(Contender::id);

    /** За кого голосует житель: наибольшая сумма оценки и поправки; при равенстве меньший UUID. */
    public static UUID residentVote(UUID village, int term, UUID voter, Collection<Contender> contenders) {
        UUID best = null;
        long bestValue = Long.MIN_VALUE;
        for (var contender : contenders) {
            long value = contender.rating() + swing(village, term, voter, contender.id());
            if (best == null || value > bestValue || (value == bestValue && contender.id().compareTo(best) < 0)) {
                best = contender.id();
                bestValue = value;
            }
        }
        return Objects.requireNonNull(best, "contenders");
    }

    /** Поправка голоса от (поселение, срок, избиратель, кандидат): −VOTE_SWING…+VOTE_SWING, детерминированно. */
    public static int swing(UUID village, int term, UUID voter, UUID candidate) {
        long x = village.getMostSignificantBits() ^ Long.rotateLeft(village.getLeastSignificantBits(), 17)
                ^ term * 0x9E3779B97F4A7C15L ^ Long.rotateLeft(voter.getMostSignificantBits(), 23) * 0xC2B2AE3D27D4EB4FL
                ^ voter.getLeastSignificantBits() ^ candidate.getMostSignificantBits() * 0x165667B19E3779F9L
                ^ Long.rotateLeft(candidate.getLeastSignificantBits(), 41);
        x = (x ^ (x >>> 30)) * 0xBF58476D1CE4E5B9L;
        x = (x ^ (x >>> 27)) * 0x94D049BB133111EBL;
        x ^= x >>> 31;
        return (int) Math.floorMod(x, 2L * VOTE_SWING + 1) - VOTE_SWING;
    }

    /**
     * Подсчёт: голоса всех взрослых жителей по {@link #residentVote} плюс голоса игроков ({@code голосующий → кандидат}; один
     * на UUID, голос за не-кандидата не засчитывается). Пусто, если кандидатов нет.
     */
    public static Optional<Result> count(UUID village, int term, Collection<MayorOffice.Candidate> residents,
                                         Collection<Contender> contenders, Map<UUID, UUID> playerVotes) {
        if (contenders.isEmpty()) return Optional.empty();
        var resident = new HashMap<UUID, Integer>();
        residents.stream().filter(MayorOffice.Candidate::adult).map(MayorOffice.Candidate::id).distinct()
                .forEach(voter -> resident.merge(residentVote(village, term, voter, contenders), 1, Integer::sum));
        var players = new HashMap<UUID, Integer>();
        playerVotes.values().stream().filter(candidate -> contenders.stream().anyMatch(contender -> contender.id().equals(candidate)))
                .forEach(candidate -> players.merge(candidate, 1, Integer::sum));
        var ranking = new ArrayList<Tally>();
        for (var contender : contenders) {
            ranking.add(new Tally(contender.id(), contender.player(), contender.rating(),
                    resident.getOrDefault(contender.id(), 0), players.getOrDefault(contender.id(), 0)));
        }
        ranking.sort(Comparator.comparingInt(Tally::votes).reversed().thenComparing(Tally::candidate));
        return Optional.of(new Result(ranking));
    }

    // Расписание: срок начинается в игровой день startDay и длится TERM_DAYS дней.

    /** Игровой день выборов — первый день следующего срока. */
    public static long electionDay(long startDay) {
        return startDay + TERM_DAYS;
    }

    /** Выборы пора проводить: наступил день выборов (или он пропущен, пока территория была не загружена). */
    public static boolean due(long startDay, long day) {
        return day >= electionDay(startDay);
    }

    /** Окно голосования игроков — игровой день перед выборами. */
    public static boolean votingOpen(long startDay, long day) {
        return day == electionDay(startDay) - 1;
    }

    /** Через сколько игровых дней откроется окно голосования (0 — открыто или уже пора). */
    public static long daysToVoting(long startDay, long day) {
        return Math.max(0, electionDay(startDay) - 1 - day);
    }
}
