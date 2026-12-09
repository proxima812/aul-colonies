package net.aulcolonies.governance;

import net.aulcolonies.economy.NeedKind;
import net.aulcolonies.economy.PriorityTable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MayorPolicyTest {
    private static final UUID VILLAGE = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Test void foodShortageAndNoFreeBedsRaisePrioritiesWithReasons() {
        var mayor = mayorWith(MayorPolicy.Character.TRADER);
        var decision = MayorPolicy.decide(mayor, new MayorPolicy.Input(6, 0, 3, 24, 40, 40, false, false, 0));
        assertEquals(Map.of(NeedKind.FOOD, 200, NeedKind.CONSTRUCTION, 100), decision.adjustments());
        assertEquals(2, decision.reasons().size(), decision.reasons().toString());
        var table = MayorPolicy.apply(PriorityTable.DEFAULTS, decision);
        assertEquals(500, table.priority(NeedKind.FOOD));
        assertEquals(200, table.priority(NeedKind.CONSTRUCTION));
        assertEquals(200, table.priority(NeedKind.WOOD));
    }

    @Test void characterStrengthensItsOwnConcernAndCalmVillageHasNoAdjustments() {
        var steward = MayorPolicy.decide(mayorWith(MayorPolicy.Character.STEWARD), new MayorPolicy.Input(4, 1, 0, 16, 40, 32, false, false, 0));
        assertEquals(Map.of(NeedKind.FOOD, 200), steward.adjustments(), "+200 + 50 is capped at the maximum adjustment");
        var cautious = MayorPolicy.decide(mayorWith(MayorPolicy.Character.CAUTIOUS), new MayorPolicy.Input(4, 1, 20, 16, 10, 32, false, false, 0));
        assertEquals(Map.of(NeedKind.WOOD, 50), cautious.adjustments());
        var calm = MayorPolicy.decide(mayorWith(MayorPolicy.Character.BUILDER), new MayorPolicy.Input(4, 2, 20, 16, 40, 32, false, false, 5));
        assertTrue(calm.adjustments().isEmpty());
        assertEquals(List.of("запрос к игроку ждёт 5 дн.: поселению нужна помощь"), calm.reasons());
        assertSame(PriorityTable.DEFAULTS, MayorPolicy.apply(PriorityTable.DEFAULTS, calm));
    }

    @Test void officeKeepsTheMayorAndFillsAVacancyDeterministically() {
        var a = UUID.fromString("00000000-0000-0000-0000-00000000000a");
        var b = UUID.fromString("00000000-0000-0000-0000-00000000000b");
        var child = UUID.fromString("00000000-0000-0000-0000-00000000000c");
        var residents = List.of(new MayorOffice.Candidate(a, true), new MayorOffice.Candidate(b, true), new MayorOffice.Candidate(child, false));
        assertEquals(Optional.of(b), MayorOffice.appoint(VILLAGE, Optional.of(b), residents), "The acting mayor stays");
        var appointed = MayorOffice.appoint(VILLAGE, Optional.of(child), residents).orElseThrow();
        assertNotEquals(child, appointed, "Children do not hold the office");
        assertEquals(appointed, MayorOffice.appoint(VILLAGE, Optional.empty(), List.of(residents.get(1), residents.get(0))).orElseThrow(),
                "Order of residents does not matter");
        assertTrue(MayorOffice.appoint(VILLAGE, Optional.empty(), List.of(new MayorOffice.Candidate(child, false))).isEmpty());
    }

    /** Первый UUID с нужным характером. */
    private static UUID mayorWith(MayorPolicy.Character character) {
        for (long i = 1; ; i++) {
            var id = new UUID(0, i);
            if (MayorPolicy.character(id) == character) return id;
        }
    }
}
