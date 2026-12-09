package net.aulcolonies.governance;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ElectionTest {
    private static final UUID VILLAGE = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static UUID id(int n) { return new UUID(0x1234L * n, 0xABCDL + n); }

    private static List<MayorOffice.Candidate> adults(int count) {
        var list = new ArrayList<MayorOffice.Candidate>();
        for (int n = 1; n <= count; n++) list.add(new MayorOffice.Candidate(id(n), true));
        return list;
    }

    @Test void ratingsAreDeterministicAndInRange() {
        for (int n = 1; n <= 200; n++) {
            int rating = Election.rating(VILLAGE, id(n));
            assertTrue(rating >= 0 && rating < 1024, "rating " + rating);
            assertEquals(rating, Election.rating(VILLAGE, id(n)));
        }
        assertNotEquals(Election.rating(VILLAGE, id(1)), Election.rating(new UUID(7, 7), id(1)), "different villages rate differently");
    }

    @Test void ballotHasIncumbentAndThreeBestResidentsWithoutChildren() {
        var residents = new ArrayList<>(adults(12));
        residents.add(new MayorOffice.Candidate(id(99), false));
        var incumbent = id(5);
        var ballot = Election.contenders(VILLAGE, Optional.of(incumbent), 1, residents, List.of());
        assertEquals(4, ballot.size());
        assertTrue(ballot.stream().anyMatch(c -> c.id().equals(incumbent)), "incumbent always stands");
        assertTrue(ballot.stream().noneMatch(c -> c.id().equals(id(99))), "a child never stands");
        var others = ballot.stream().filter(c -> !c.id().equals(incumbent)).map(Election.Contender::id).toList();
        var expected = adults(12).stream().map(MayorOffice.Candidate::id).filter(candidate -> !candidate.equals(incumbent))
                .sorted(java.util.Comparator.comparingInt((UUID u) -> Election.rating(VILLAGE, u)).reversed().thenComparing(u -> u)).limit(3).toList();
        assertEquals(java.util.Set.copyOf(expected), java.util.Set.copyOf(others), "the three highest-rated others");
    }

    @Test void tenureRaisesIncumbentRatingAndIsCapped() {
        var incumbent = id(3);
        int base = Election.rating(VILLAGE, incumbent);
        var one = Election.contenders(VILLAGE, Optional.of(incumbent), 1, adults(5), List.of());
        var many = Election.contenders(VILLAGE, Optional.of(incumbent), 50, adults(5), List.of());
        assertEquals(base + Election.TENURE_BONUS, one.stream().filter(c -> c.id().equals(incumbent)).findFirst().orElseThrow().rating());
        assertEquals(base + Election.MAX_TENURE_TERMS * Election.TENURE_BONUS, many.stream().filter(c -> c.id().equals(incumbent)).findFirst().orElseThrow().rating());
        var none = Election.contenders(VILLAGE, Optional.empty(), 5, adults(5), List.of());
        assertEquals(base, none.stream().filter(c -> c.id().equals(incumbent)).findFirst().map(Election.Contender::rating).orElse(base));
    }

    @Test void playersStandOnlyWithEnoughReputation() {
        var friend = new Election.Player(id(50), "Alex", 20);
        var neutral = new Election.Player(id(51), "Bob", 19);
        var honored = new Election.Player(id(52), "Cy", 100);
        var ballot = Election.contenders(VILLAGE, Optional.empty(), 0, adults(2), List.of(friend, neutral, honored));
        assertEquals(java.util.Set.of(id(50), id(52), id(1), id(2)), ballot.stream().map(Election.Contender::id).collect(java.util.stream.Collectors.toSet()));
        assertEquals(200, ballot.stream().filter(c -> c.id().equals(id(50))).findFirst().orElseThrow().rating());
        assertEquals(1000, ballot.stream().filter(c -> c.id().equals(id(52))).findFirst().orElseThrow().rating());
        assertTrue(ballot.stream().filter(c -> c.id().equals(id(50))).findFirst().orElseThrow().player());
    }

    @Test void incumbentPlayerKeepsTenureBonus() {
        var mayor = new Election.Player(id(60), "Mayor", 30);
        var ballot = Election.contenders(VILLAGE, Optional.of(id(60)), 2, adults(1), List.of(mayor));
        assertEquals(300 + 2 * Election.TENURE_BONUS, ballot.stream().filter(c -> c.id().equals(id(60))).findFirst().orElseThrow().rating());
    }

    @Test void residentVotesAreDeterministicAndSpreadAcrossContenders() {
        var contenders = Election.contenders(VILLAGE, Optional.empty(), 0, adults(12), List.of());
        var firstRun = new ArrayList<UUID>();
        var seen = new java.util.HashSet<UUID>();
        for (int n = 1; n <= 12; n++) {
            var vote = Election.residentVote(VILLAGE, 3, id(n), contenders);
            firstRun.add(vote);
            seen.add(vote);
            assertEquals(vote, Election.residentVote(VILLAGE, 3, id(n), contenders));
        }
        assertTrue(seen.size() > 1, "residents do not vote as one bloc: " + seen.size());
        for (int n = 1; n <= 200; n++) {
            int swing = Election.swing(VILLAGE, 1, id(n), id(n + 1));
            assertTrue(Math.abs(swing) <= Election.VOTE_SWING, "swing " + swing);
        }
        boolean differs = false;
        for (int term = 1; term <= 20; term++) differs |= Election.swing(VILLAGE, term, id(1), id(2)) != Election.swing(VILLAGE, term + 1, id(1), id(2));
        assertTrue(differs, "the term number changes the adjustment");
    }

    @Test void countGivesEveryAdultResidentOneVoteAndIgnoresChildren() {
        var residents = new ArrayList<>(adults(9));
        residents.add(new MayorOffice.Candidate(id(90), false));
        var contenders = Election.contenders(VILLAGE, Optional.empty(), 0, residents, List.of());
        var result = Election.count(VILLAGE, 2, residents, contenders, Map.of()).orElseThrow();
        assertEquals(9, result.ranking().stream().mapToInt(Election.Tally::votes).sum());
        assertTrue(result.ranking().stream().allMatch(tally -> tally.playerVotes() == 0));
        assertEquals(result, Election.count(VILLAGE, 2, residents, contenders, Map.of()).orElseThrow(), "same input, same outcome");
    }

    @Test void playerVotesAddAndOnlyForOnTheBallot() {
        var candidate = new Election.Player(id(70), "Alex", 50);
        var residents = adults(4);
        var contenders = Election.contenders(VILLAGE, Optional.empty(), 0, residents, List.of(candidate));
        var withoutPlayers = Election.count(VILLAGE, 1, residents, contenders, Map.of()).orElseThrow();
        var votes = Map.of(id(71), id(70), id(72), id(70), id(73), id(70), id(74), id(999));
        var result = Election.count(VILLAGE, 1, residents, contenders, votes).orElseThrow();
        var tally = result.ranking().stream().filter(t -> t.candidate().equals(id(70))).findFirst().orElseThrow();
        assertEquals(3, tally.playerVotes(), "three valid player votes, the one for a non-candidate is ignored");
        assertEquals(withoutPlayers.ranking().stream().mapToInt(Election.Tally::votes).sum() + 3, result.ranking().stream().mapToInt(Election.Tally::votes).sum());
    }

    @Test void enoughPlayerVotesElectAPlayerAndDeputyIsTheBestResident() {
        var candidate = new Election.Player(id(70), "Alex", 40);
        var residents = adults(4);
        var contenders = Election.contenders(VILLAGE, Optional.empty(), 0, residents, List.of(candidate));
        var votes = new java.util.HashMap<UUID, UUID>();
        for (int n = 100; n < 110; n++) votes.put(id(n), id(70));
        var result = Election.count(VILLAGE, 1, residents, contenders, votes).orElseThrow();
        assertEquals(id(70), result.winner().candidate());
        assertTrue(result.winner().player());
        var deputy = result.deputy().orElseThrow();
        assertEquals(result.ranking().stream().skip(1).filter(t -> !t.player()).findFirst().orElseThrow().candidate(), deputy);
        assertNotEquals(id(70), deputy);
    }

    @Test void deputyOfAResidentWinnerIsTheNextResident() {
        var residents = adults(10);
        var contenders = Election.contenders(VILLAGE, Optional.empty(), 0, residents, List.of());
        var result = Election.count(VILLAGE, 4, residents, contenders, Map.of()).orElseThrow();
        assertEquals(result.ranking().get(1).candidate(), result.deputy().orElseThrow());
        assertNotEquals(result.winner().candidate(), result.deputy().orElseThrow());
    }

    @Test void tieGoesToTheSmallerUuid() {
        var a = new UUID(0, 1);
        var b = new UUID(0, 2);
        // Ни один житель не голосует, игроки делят голоса поровну: побеждает меньший UUID.
        var contenders = List.of(new Election.Contender(b, true, 500), new Election.Contender(a, true, 100));
        var votes = Map.of(id(1), a, id(2), b);
        var result = Election.count(VILLAGE, 1, List.of(), contenders, votes).orElseThrow();
        assertEquals(a, result.winner().candidate());
        assertEquals(List.of(a, b), result.ranking().stream().map(Election.Tally::candidate).toList());
    }

    @Test void noContendersNoResult() {
        assertTrue(Election.count(VILLAGE, 1, List.of(), List.of(), Map.of()).isEmpty());
        assertTrue(Election.contenders(VILLAGE, Optional.empty(), 0, List.of(new MayorOffice.Candidate(id(1), false)), List.of()).isEmpty());
    }

    @Test void scheduleFollowsTheSevenDayTerm() {
        assertEquals(7, Election.TERM_DAYS);
        assertEquals(17, Election.electionDay(10));
        assertFalse(Election.votingOpen(10, 15));
        assertTrue(Election.votingOpen(10, 16), "the voting window is the day before the election");
        assertFalse(Election.votingOpen(10, 17));
        assertFalse(Election.due(10, 16));
        assertTrue(Election.due(10, 17));
        assertTrue(Election.due(10, 40), "a missed election day is held at the next check");
        assertEquals(3, Election.daysToVoting(10, 13));
        assertEquals(0, Election.daysToVoting(10, 16));
        assertEquals(0, Election.daysToVoting(10, 30));
        assertTrue(Election.canStand(20));
        assertFalse(Election.canStand(19));
    }
}
