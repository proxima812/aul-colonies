package net.aulcolonies.construction;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Random;

import static net.aulcolonies.construction.PlotPlanner.*;
import static org.junit.jupiter.api.Assertions.*;

class PlotPlannerTest {
    /** Как small_cottage: 7x6x7, дверь в южной стене (3,1,6), снаружи (3,1,7). */
    private static final Footprint COTTAGE = new Footprint(7, 6, 7, Optional.of(new Entrance(new Cell(3, 1, 6), new Cell(3, 1, 7))));
    private static final List<BlueprintTransform> ALL = List.of(new BlueprintTransform(0, false), new BlueprintTransform(1, false),
            new BlueprintTransform(2, false), new BlueprintTransform(3, false), new BlueprintTransform(0, true),
            new BlueprintTransform(1, true), new BlueprintTransform(2, true), new BlueprintTransform(3, true));

    /** Ровная поверхность; материал улицы — везде, но проход засчитывается только внутри рамки дороги. */
    private static class Flat implements Terrain {
        int calls;
        @Override public Column column(int x, int z) { calls++; return new Column(64, false, true); }
        @Override public int maxY() { return 319; }
    }

    private static Request request(Footprint footprint, List<BlueprintTransform> transforms, int radius, List<Area> forbidden, Settings settings) {
        return new Request(footprint, transforms, 0, 0, radius, forbidden, settings);
    }

    private static Result plan(List<Area> forbidden, Terrain terrain) {
        return PlotPlanner.plan(request(COTTAGE, ALL, 40, forbidden, Settings.DEFAULT), terrain, plot -> true);
    }

    @Test void emptyFlatTerritoryTakesTheCentreWithTheFirstTransform() {
        var result = plan(List.of(), new Flat());
        var plot = result.plot().orElseThrow();
        assertEquals(new BlueprintTransform(0, false), plot.transform());
        assertEquals(List.of(-3, 64, -3), List.of(plot.x(), plot.y(), plot.z()));
        assertEquals(0, plot.distanceSquared());
        assertEquals(-1, plot.roadSteps(), "Without known roads the road access is not required");
        assertEquals(Optional.of(new Cell(0, 65, 4)), plot.entrance());
        assertFalse(result.exhausted());
        assertFalse(result.roadsKnown());
        assertEquals(1, result.candidates());
    }

    @Test void housesWarehousesAndRoadsKeepTheirClearance() {
        var house = new Area(Kind.HOUSE, -6, 60, -6, 6, 70, 6);
        var warehouse = new Area(Kind.WAREHOUSE, 7, 56, -6, 13, 68, 6);
        var road = new Area(Kind.ROAD, -40, 63, 9, 40, 65, 11);
        var result = plan(List.of(house, warehouse, road), new Flat());
        var plot = result.plot().orElseThrow();
        for (var area : List.of(house, warehouse)) assertFalse(area.intersectsXZ(plot.x(), plot.z(), plot.maxX(), plot.maxZ(), 2), area.toString());
        assertFalse(road.intersectsXZ(plot.x(), plot.z(), plot.maxX(), plot.maxZ(), 1));
        assertTrue(result.rejections().get(Reason.HOUSE) > 0);
        assertTrue(result.roadsKnown());
        assertTrue(plot.roadSteps() >= 0 && plot.roadSteps() <= Settings.DEFAULT.roadReach());
        var entrance = plot.entrance().orElseThrow();
        int walkZ = entrance.z() + Integer.signum(10 - entrance.z()) * plot.roadSteps();
        assertTrue(road.containsXZ(entrance.x(), walkZ) || road.containsXZ(entrance.x() + plot.roadSteps(), entrance.z())
                || road.containsXZ(entrance.x() - plot.roadSteps(), entrance.z()), "Entrance must lead straight to the road: " + plot);
    }

    @Test void rotationTurnsTheDoorTowardsTheOnlyRoad() {
        // Дорога только к востоку от центра: дверь (по умолчанию на юге) должна повернуться на восток (turns=3).
        var road = new Area(Kind.ROAD, 8, 63, -40, 10, 65, 40);
        var plot = plan(List.of(road), new Flat()).plot().orElseThrow();
        assertEquals(3, plot.transform().turns());
        var entrance = plot.entrance().orElseThrow();
        assertEquals(plot.maxX() + 1, entrance.x(), "Door must open to the east side: " + plot);
        assertEquals(new Cell(plot.x() + 7, plot.y() + 1, plot.z() + 3), entrance);
        assertTrue(road.containsXZ(entrance.x() + plot.roadSteps(), entrance.z()));
    }

    @Test void roadAccessNeedsStreetMaterialInsideTheRoadFrame() {
        // Рамка дороги z 9..13, но сама тропа только на z=12: шаги считаются до тропы.
        var road = new Area(Kind.ROAD, -40, 63, 9, 40, 65, 13);
        var house = new Area(Kind.HOUSE, -40, 60, -40, 40, 70, -2);
        var path = new Flat() { @Override public Column column(int x, int z) { calls++; return new Column(64, false, z == 12); } };
        var plot = plan(List.of(road, house), path).plot().orElseThrow();
        var entrance = plot.entrance().orElseThrow();
        assertEquals(12, entrance.z() + plot.roadSteps(), "Walk must end on the street material: " + plot);
        var noPath = new Flat() { @Override public Column column(int x, int z) { calls++; return new Column(64, false, false); } };
        var fallback = PlotPlanner.plan(request(COTTAGE, ALL, 20, List.of(road, house), Settings.DEFAULT), noPath, p -> true);
        assertTrue(fallback.rejections().get(Reason.NO_ROAD_ACCESS) > 0);
        assertTrue(fallback.roadsKnown());
        var nearest = fallback.plot().orElseThrow();
        assertEquals(-1, nearest.roadSteps(), "Without street material the nearest plot is chosen as a fallback");
        assertFalse(fallback.exhausted());
        var unreachable = PlotPlanner.plan(request(COTTAGE, ALL, 20, List.of(road, house), Settings.DEFAULT), noPath, p -> false);
        assertTrue(unreachable.plot().isEmpty());
        assertEquals(Settings.DEFAULT.maxSiteChecks(), unreachable.siteChecks(), "Fallback checks share the SiteCheck budget");
    }

    @Test void transformsSwapDimensionsAndMirrorMovesTheEntrance() {
        var footprint = new Footprint(9, 4, 5, Optional.of(new Entrance(new Cell(1, 1, 4), new Cell(1, 1, 5))));
        var turned = PlotPlanner.plan(request(footprint, List.of(new BlueprintTransform(1, false)), 40, List.of(), Settings.DEFAULT),
                new Flat(), plot -> true).plot().orElseThrow();
        assertEquals(List.of(5, 9), List.of(turned.sizeX(), turned.sizeZ()));
        var plain = PlotPlanner.plan(request(footprint, List.of(BlueprintTransform.IDENTITY), 40, List.of(), Settings.DEFAULT),
                new Flat(), plot -> true).plot().orElseThrow();
        var mirrored = PlotPlanner.plan(request(footprint, List.of(new BlueprintTransform(0, true)), 40, List.of(), Settings.DEFAULT),
                new Flat(), plot -> true).plot().orElseThrow();
        assertEquals(plain.x() + 1, plain.entrance().orElseThrow().x());
        assertEquals(mirrored.x() + 7, mirrored.entrance().orElseThrow().x());
    }

    @Test void liquidSlopeAndUnloadedColumnsAreRejected() {
        var water = new Flat() { @Override public Column column(int x, int z) { calls++; return new Column(62, true); } };
        var wet = PlotPlanner.plan(request(COTTAGE, ALL, 20, List.of(), Settings.DEFAULT), water, plot -> true);
        assertTrue(wet.plot().isEmpty());
        assertFalse(wet.exhausted(), "Radius 20 fits into the default budget: " + wet);
        assertTrue(wet.rejections().get(Reason.LIQUID) > 0);

        var slope = new Flat() { @Override public Column column(int x, int z) { calls++; return new Column(64 + x, false); } };
        var steep = plan(List.of(), slope);
        assertTrue(steep.plot().isEmpty());
        assertTrue(steep.rejections().get(Reason.SLOPE) > 0);
        var tolerant = PlotPlanner.plan(request(COTTAGE, ALL, 40, List.of(), new Settings(6, 2, 1, 8, 2, 8192, 4096, 8)), slope, plot -> true);
        var plot = tolerant.plot().orElseThrow();
        assertEquals(6, plot.heightDelta());
        assertEquals(64 + plot.x(), plot.y(), "Origin sits on the lowest surface column");

        var half = new Flat() { @Override public Column column(int x, int z) { calls++; return x < 0 ? null : new Column(64, false); } };
        var loaded = plan(List.of(), half);
        assertTrue(loaded.plot().orElseThrow().x() >= 0);
        assertTrue(loaded.rejections().get(Reason.UNLOADED) > 0);
    }

    @Test void containersAndProtectedBlocksMatterOnlyInsideTheVolume() {
        var chest = Area.block(Kind.CONTAINER, 0, 65, 0);
        var blocked = plan(List.of(chest), new Flat()).plot().orElseThrow();
        assertTrue(blocked.distanceSquared() > 0);
        var deepLog = Area.block(Kind.PROTECTED, 0, 40, 0);
        assertEquals(0, plan(List.of(deepLog), new Flat()).plot().orElseThrow().distanceSquared());
        var supportLog = Area.block(Kind.PROTECTED, 0, 63, 0);
        var result = plan(List.of(supportLog), new Flat());
        assertTrue(result.plot().orElseThrow().distanceSquared() > 0);
        assertTrue(result.rejections().get(Reason.PROTECTED) > 0);
    }

    @Test void territoryBoundsTheWholeFootprint() {
        assertTrue(PlotPlanner.plan(request(COTTAGE, ALL, 5, List.of(), Settings.DEFAULT), new Flat(), plot -> true).plot().isPresent());
        var tight = PlotPlanner.plan(request(COTTAGE, ALL, 3, List.of(), Settings.DEFAULT), new Flat(), plot -> true);
        assertTrue(tight.plot().isEmpty());
        assertEquals(tight.candidates(), tight.rejections().get(Reason.OUTSIDE_TERRITORY));
        var house = new Area(Kind.HOUSE, -6, 60, -6, 6, 70, 6);
        var plot = PlotPlanner.plan(request(COTTAGE, ALL, 20, List.of(house), Settings.DEFAULT), new Flat(), p -> true).plot().orElseThrow();
        for (int x : new int[]{plot.x(), plot.maxX()}) for (int z : new int[]{plot.z(), plot.maxZ()}) assertTrue(x * x + z * z <= 400);
    }

    @Test void finalCheckFailureMovesToTheNextCandidate() {
        var result = PlotPlanner.plan(request(COTTAGE, ALL, 40, List.of(), Settings.DEFAULT.withBudget(8192, 4096, 9)), new Flat(),
                plot -> plot.distanceSquared() > 0);
        assertTrue(result.plot().orElseThrow().distanceSquared() > 0);
        assertEquals(8, result.rejections().get(Reason.SITE_CHECK), "All eight transforms at the centre fail the final check");
        assertEquals(9, result.siteChecks());
    }

    @Test void resultIsDeterministicAndIgnoresSourceOrder() {
        var areas = new ArrayList<Area>();
        var random = new Random(7);
        for (int i = 0; i < 40; i++) {
            int x = random.nextInt(60) - 30, z = random.nextInt(60) - 30;
            areas.add(new Area(i % 3 == 0 ? Kind.ROAD : Kind.HOUSE, x, 60, z, x + random.nextInt(8), 70, z + random.nextInt(8)));
        }
        var first = plan(areas, new Flat());
        Collections.shuffle(areas, new Random(99));
        var second = plan(areas, new Flat());
        assertEquals(first, second);
        assertEquals(first, plan(areas, new Flat()));
    }

    @Test void budgetsStopTheSearch() {
        var house = new Area(Kind.HOUSE, -30, 60, -30, 30, 70, 30);
        var candidates = PlotPlanner.plan(request(COTTAGE, ALL, 40, List.of(house), Settings.DEFAULT.withBudget(5, 4096, 8)), new Flat(), p -> true);
        assertTrue(candidates.plot().isEmpty() && candidates.exhausted());
        assertEquals(5, candidates.candidates());

        var terrain = new Flat() { @Override public Column column(int x, int z) { calls++; return new Column(64 + (x & 7) * (z & 3), false); } };
        var columns = PlotPlanner.plan(request(COTTAGE, ALL, 40, List.of(), Settings.DEFAULT.withBudget(8192, 100, 8)), terrain, p -> true);
        assertTrue(columns.plot().isEmpty() && columns.exhausted());
        assertEquals(100, columns.columns());
        assertEquals(100, terrain.calls, "Each column is queried at most once");

        var checks = PlotPlanner.plan(request(COTTAGE, ALL, 40, List.of(), Settings.DEFAULT.withBudget(8192, 4096, 3)), new Flat(), p -> false);
        assertTrue(checks.plot().isEmpty() && checks.exhausted());
        assertEquals(3, checks.siteChecks());
    }

    @Test void footprintFindsTheDoorAndItsOutsideCell() {
        var palette = List.of(BlockSpec.parse("air"), BlockSpec.parse("oak_planks"),
                BlockSpec.parse("oak_door[facing=east,half=lower]"), BlockSpec.parse("oak_door[facing=east,half=upper]"));
        // 3x2x3: дверь в западной стене (0, 0, 1), смотрит на восток, значит снаружи — запад.
        var cells = new byte[]{1, 1, 1, 2, 0, 1, 1, 1, 1, 1, 1, 1, 3, 0, 1, 1, 1, 1};
        var footprint = Footprint.of(new Blueprint("test:door", 3, 2, 3, palette, cells));
        assertEquals(Optional.of(new Entrance(new Cell(0, 0, 1), new Cell(-1, 0, 1))), footprint.entrance());
        var noDoor = Footprint.of(new Blueprint("test:box", 1, 1, 1, List.of(BlockSpec.parse("stone")), new byte[]{0}));
        assertTrue(noDoor.entrance().isEmpty());
    }

    @Test void ringsStartAtTheCentreAndStayInsideTheRadius() {
        var rings = rings(10, 2);
        assertArrayEquals(new int[]{0, 0}, rings.getFirst());
        for (int i = 1; i < rings.size(); i++) {
            var a = rings.get(i - 1); var b = rings.get(i);
            assertTrue(a[0] * a[0] + a[1] * a[1] <= b[0] * b[0] + b[1] * b[1]);
            assertTrue(b[0] * b[0] + b[1] * b[1] <= 100);
        }
    }
}
