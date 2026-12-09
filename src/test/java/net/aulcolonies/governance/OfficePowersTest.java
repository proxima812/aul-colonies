package net.aulcolonies.governance;

import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class OfficePowersTest {
    private static final UUID MAYOR = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private static final UUID OTHER = UUID.fromString("00000000-0000-0000-0000-00000000000b");

    @Test void playerMayorHasEveryPower() {
        for (var power : OfficePowers.Power.values()) assertTrue(OfficePowers.allows(Optional.of(MAYOR), MAYOR, power), power.name());
        assertEquals(java.util.Set.of(OfficePowers.Power.values()), OfficePowers.mayorPowers());
    }

    @Test void otherPlayersAndResidentMayorsGrantNothing() {
        for (var power : OfficePowers.Power.values()) {
            assertFalse(OfficePowers.allows(Optional.of(MAYOR), OTHER, power), "another player must not govern: " + power);
            assertFalse(OfficePowers.allows(Optional.empty(), MAYOR, power), "no player mayor: " + power);
        }
    }
}
