package net.aulcolonies.village;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static net.aulcolonies.village.Zone.Kind.NO_BUILD;
import static net.aulcolonies.village.Zone.Kind.NO_CUT;
import static org.junit.jupiter.api.Assertions.*;

/** Зоны знамён (P4): имена на двух языках, покрытие точки, пересечение прямоугольника, запреты рубки и работ. */
class ZoneTest {
    @Test void parsesRussianAndEnglishNamesIgnoringCaseAndEdgeSpaces() {
        for (var name : List.of("не рубить", "Заповедник", "  НЕ РУБИТЬ ", "no cutting", "No Cutting", "RESERVE", "reserve\t"))
            assertEquals(Optional.of(NO_CUT), Zone.parse(name), name);
        for (var name : List.of("не строить", "Поле", "ПОЛЕ", " no building ", "Field", "FIELD"))
            assertEquals(Optional.of(NO_BUILD), Zone.parse(name), name);
    }

    @Test void ignoresUnknownEmptyAndNullNames() {
        assertEquals(Optional.empty(), Zone.parse(null));
        assertEquals(Optional.empty(), Zone.parse(""));
        assertEquals(Optional.empty(), Zone.parse("   "));
        assertEquals(Optional.empty(), Zone.parse("не  рубить"), "Inner spaces are not normalised");
        assertEquals(Optional.empty(), Zone.parse("fields"));
        assertEquals(Optional.empty(), Zone.parse("Лесопилка"));
    }

    @Test void coversSquareWithInclusiveBorder() {
        var zone = new Zone(NO_CUT, 100, -50, Zone.RADIUS);
        assertEquals(8, Zone.RADIUS);
        assertTrue(zone.covers(100, -50));
        assertTrue(zone.covers(108, -42), "Corner is inside");
        assertTrue(zone.covers(92, -58), "Opposite corner is inside");
        assertFalse(zone.covers(109, -50));
        assertFalse(zone.covers(91, -50));
        assertFalse(zone.covers(100, -41));
        assertFalse(zone.covers(100, -59));
    }

    @Test void zeroRadiusCoversOnlyTheBannerColumn() {
        var zone = new Zone(NO_BUILD, 5, 5, 0);
        assertTrue(zone.covers(5, 5));
        assertFalse(zone.covers(6, 5));
        assertFalse(zone.covers(5, 4));
    }

    @Test void coversDoesNotOverflowAtIntegerLimits() {
        var zone = new Zone(NO_CUT, Integer.MAX_VALUE, Integer.MIN_VALUE, 8);
        assertTrue(zone.covers(Integer.MAX_VALUE - 8, Integer.MIN_VALUE + 8));
        assertFalse(zone.covers(Integer.MIN_VALUE, Integer.MAX_VALUE), "Wrap-around must not make a far point covered");
        assertFalse(zone.intersects(Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE + 1, Integer.MAX_VALUE));
    }

    @Test void rejectsNegativeRadiusAndNullKind() {
        assertThrows(IllegalArgumentException.class, () -> new Zone(NO_CUT, 0, 0, -1));
        assertThrows(NullPointerException.class, () -> new Zone(null, 0, 0, 1));
    }

    @Test void intersectsRectangleIncludingTouchingEdges() {
        var zone = new Zone(NO_BUILD, 0, 0, 8);
        assertTrue(zone.intersects(-2, -2, 2, 2), "Rectangle inside");
        assertTrue(zone.intersects(-100, -100, 100, 100), "Rectangle contains the zone");
        assertTrue(zone.intersects(8, 8, 20, 20), "Touching corner cell counts");
        assertTrue(zone.intersects(-20, 0, -8, 0), "Touching west edge counts");
        assertFalse(zone.intersects(9, 0, 20, 5), "East of the zone");
        assertFalse(zone.intersects(-20, 0, -9, 5), "West of the zone");
        assertFalse(zone.intersects(0, 9, 5, 20), "South of the zone");
        assertFalse(zone.intersects(0, -20, 5, -9), "North of the zone");
        assertFalse(zone.intersects(9, 9, 20, 20), "Diagonal miss");
    }

    @Test void noCutOnlyLooksAtNoCutZones() {
        var field = new Zone(NO_BUILD, 0, 0, 8);
        var reserve = new Zone(NO_CUT, 100, 100, 8);
        var zones = List.of(field, reserve);
        assertFalse(Zone.noCut(zones, 0, 0), "A no-build zone does not forbid felling");
        assertTrue(Zone.noCut(zones, 100, 108));
        assertFalse(Zone.noCut(zones, 100, 109));
        assertFalse(Zone.noCut(List.of(), 0, 0));
    }

    @Test void blocksWorkForAnyZoneKind() {
        var field = new Zone(NO_BUILD, 0, 0, 8);
        var reserve = new Zone(NO_CUT, 100, 100, 8);
        var zones = List.of(field, reserve);
        assertTrue(Zone.blocksWork(zones, 5, 5, 12, 12), "Touches the field");
        assertTrue(Zone.blocksWork(zones, 90, 90, 92, 92), "Touches the reserve: no building there either");
        assertFalse(Zone.blocksWork(zones, 30, 30, 40, 40));
        assertFalse(Zone.blocksWork(List.of(), 0, 0, 1, 1));
    }
}
