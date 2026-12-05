package net.aulcolonies.worldgen;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static net.aulcolonies.worldgen.WarehousePlanner.*;

class WarehousePlannerTest {
    private static final Existing ROAD = new Existing(new Box(-50, 62, -1, 50, 64, 1), true);

    private static class Flat implements Terrain {
        int heights;
        int columns;
        @Override public Height height(int x, int z) { heights++; return new Height(64, 64); }
        @Override public boolean supportedDryColumn(int x, int z, int floorY, int roofY) { columns++; return true; }
        @Override public int minY() { return -64; }
        @Override public int maxY() { return 319; }
    }

    @Test void flatVillageProducesThreeSeparatedSupportedSitesWithoutTouchingAnyPiece() {
        var terrain = new Flat();
        var pieces = List.of(ROAD, new Existing(new Box(-6, 63, 4, 6, 70, 16), false));
        var result = plan(1, 0, 0, 0, 0, pieces, terrain);
        assertEquals(Reason.READY, result.reason());
        assertEquals(3, result.sites().size());
        assertEquals(List.of(0, 1, 2), result.sites().stream().map(Site::slot).toList());
        for (var site : result.sites()) {
            assertEquals(63, site.floorY());
            for (var piece : pieces) assertFalse(site.box().expanded(2).intersectsXZ(piece.box()));
            assertTrue(Math.abs(Math.floorDiv(site.box().minX() - 12L, 16)) <= 8);
            assertTrue(Math.abs(Math.floorDiv(site.box().maxZ() + 12L, 16)) <= 8);
        }
        for (int i = 0; i < 3; i++) for (int j = i + 1; j < 3; j++) {
            var a = result.sites().get(i); var b = result.sites().get(j);
            assertTrue(Math.hypot(a.x() - (double) b.x(), a.z() - (double) b.z()) >= 16);
            assertFalse(a.box().expanded(2).intersectsXZ(b.box().expanded(2)));
        }
        assertEquals(terrain.heights, result.heightQueries());
        assertEquals(terrain.columns, result.columnQueries());
        assertEquals(3 * 52, result.columnQueries(), "Only the compatible triple needs detailed support checks");
    }

    @Test void sameSeedAndInputsProduceIdenticalPlanWithNoGlobalCache() {
        for (long seed : new long[]{0, 1, -1, 12345, Long.MIN_VALUE}) {
            assertEquals(plan(seed, 0, 0, 0, 0, List.of(ROAD), new Flat()),
                    plan(seed, 0, 0, 0, 0, List.of(ROAD), new Flat()));
        }
    }

    @Test void waterAndSteepSlopesAreRejectedWithoutCallingDetailedColumns() {
        var water = new Flat() {
            @Override public Height height(int x, int z) { heights++; return new Height(64, 50); }
        };
        var wet = plan(1, 0, 0, 0, 0, List.of(ROAD), water);
        assertTrue(wet.sites().isEmpty());
        assertTrue(wet.rejections().getOrDefault(Reason.WATER, 0) > 0);
        assertEquals(0, water.columns);
        var slope = new Flat() {
            @Override public Height height(int x, int z) { heights++; return new Height(64 + x, 64 + x); }
        };
        var steep = plan(1, 0, 0, 0, 0, List.of(ROAD), slope);
        assertTrue(steep.sites().isEmpty());
        assertTrue(steep.rejections().getOrDefault(Reason.TERRAIN, 0) > 0);
        assertEquals(0, slope.columns);
    }

    @Test void blockedLayoutAbsentRoadsAndUnreachableReferenceAreaDoNotQueryTerrain() {
        var terrain = new Flat();
        var blocked = plan(1, 0, 0, 0, 0, List.of(ROAD, new Existing(new Box(-100, -64, -100, 100, 320, 100), false)), terrain);
        assertTrue(blocked.sites().isEmpty());
        assertEquals(Reason.NO_SPACE, blocked.reason());
        assertEquals(Reason.NO_ENTRANCE, plan(1, 0, 0, 0, 0, List.of(), terrain).reason());
        var farRoad = new Existing(new Box(950, 62, -1, 1050, 64, 1), true);
        var far = plan(1, 0, 0, 1000, 0, List.of(farRoad), terrain);
        assertEquals(Reason.OUT_OF_RANGE, far.reason());
        assertEquals(0, terrain.heights);
    }

    @Test void entranceRequiresAContinuousDryWalkableGradeToRoad() {
        var cliff = new Flat() {
            @Override public Height height(int x, int z) {
                heights++;
                int y = Math.abs(z) <= 1 ? 70 : 64;
                return new Height(y, y);
            }
        };
        var result = plan(1, 0, 0, 0, 0, List.of(ROAD), cliff);
        assertTrue(result.sites().isEmpty());
        assertTrue(result.rejections().getOrDefault(Reason.NO_ENTRANCE, 0) > 0);
        assertEquals(0, cliff.columns);
    }

    @Test void threeOrNoneAndAllWorkCountersStayInsideBudgetsWhenSupportFails() {
        var unsupported = new Flat() {
            @Override public boolean supportedDryColumn(int x, int z, int floorY, int roofY) { columns++; return false; }
        };
        var result = plan(9, 0, 0, 0, 0, List.of(ROAD), unsupported);
        assertTrue(result.sites().isEmpty());
        assertTrue(result.rejections().getOrDefault(Reason.SUPPORT, 0) > 0);
        assertTrue(result.candidates() <= MAX_CANDIDATES);
        assertTrue(result.heightQueries() <= MAX_HEIGHT_QUERIES);
        assertTrue(result.columnQueries() <= MAX_COLUMN_QUERIES);
        assertThrows(IllegalArgumentException.class, () -> new Result(List.of(new Site(0, 63, 0, 0, 0)), Reason.READY, java.util.Map.of(), 1, 1, 1));
    }

    @Test void alternativesRecoverAValidTripleWhenAnEarlyMiddleSiteWouldBlockIt() {
        // Доступны x=0/8/16/32: жадный выбор x=8 мешает x=0 и x=16, но тройка 0/16/32 существует.
        var terrain = new Flat() {
            private boolean supportedX(int x) {
                return (x >= 0 && x <= 6) || (x >= 8 && x <= 14) || (x >= 16 && x <= 22) || (x >= 32 && x <= 38);
            }
            @Override public Height height(int x, int z) { heights++; return new Height(64, supportedX(x) ? 64 : 50); }
            @Override public boolean supportedDryColumn(int x, int z, int floorY, int roofY) { columns++; return supportedX(x) && z >= 7 && z <= 14; }
        };
        for (long seed = 0; seed < 16; seed++) {
            var result = plan(seed, 0, 0, 3, 3, List.of(ROAD), terrain);
            assertEquals(Reason.READY, result.reason(), "Seed " + seed + " " + result.rejections());
            assertEquals(List.of(0, 16, 32), result.sites().stream().map(Site::x).sorted().toList());
        }
    }

    @Test void insufficientRoomForThreeNeverReturnsAPartialPlan() {
        var oneIsland = new Flat() {
            @Override public boolean supportedDryColumn(int x, int z, int floorY, int roofY) { columns++; return x >= -3 && x <= 8 && z >= 3 && z <= 14; }
        };
        var result = plan(1, 0, 0, 0, 0, List.of(ROAD), oneIsland);
        assertNotEquals(Reason.READY, result.reason());
        assertTrue(result.sites().isEmpty());
    }

    @Test void twoDryPadsCannotSpendTheSupportBudgetWithoutAThird() {
        var twoPads = new Flat() {
            @Override public Height height(int x, int z) {
                heights++;
                boolean pad = (x >= -3 && x <= 3 || x >= 29 && x <= 35) && z >= 2 && z <= 11;
                return z >= -1 && z <= 1 || pad ? new Height(64, 64) : new Height(64, 52);
            }
        };
        var result = plan(12345, 0, 0, 0, 0, List.of(ROAD), twoPads);
        assertTrue(result.sites().isEmpty());
        assertTrue(result.rejections().getOrDefault(Reason.WATER, 0) > 0);
        assertEquals(0, twoPads.columns);
    }

    @Test void shiftedGridFindsAThirdDryPadBetweenPrimaryGridPositions() {
        var threePads = new Flat() {
            @Override public Height height(int x, int z) {
                heights++;
                boolean pad = (x >= -3 && x <= 3 || x >= 17 && x <= 23 || x >= 39 && x <= 45) && z >= 2 && z <= 11;
                return z >= -1 && z <= 1 || pad ? new Height(64, 64) : new Height(64, 52);
            }
        };
        var result = plan(12345, 0, 0, 0, 0, List.of(ROAD), threePads);
        assertEquals(Reason.READY, result.reason());
        assertEquals(List.of(-3, 17, 39), result.sites().stream().map(Site::x).sorted().toList());
        assertEquals(3 * 52, result.columnQueries());
        assertTrue(result.candidates() <= MAX_CANDIDATES);
        assertTrue(result.heightQueries() <= MAX_HEIGHT_QUERIES);
    }
}
