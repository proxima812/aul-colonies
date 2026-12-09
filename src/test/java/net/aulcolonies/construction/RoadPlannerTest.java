package net.aulcolonies.construction;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.IntBinaryOperator;

import static org.junit.jupiter.api.Assertions.*;

/** Путь дороги: ямы глубиной в блок проходимы с надбавкой, глубже блока и вода — запрет. */
class RoadPlannerTest {
    /** Забор из воды поперёк пути на {@link #WALL}; в нём только проходы, заданные тестом. */
    private static final int WALL = 25;
    private static final int GROUND = 64;

    /**
     * Ровная земля 64, кроме колонн забора: вода везде, кроме указанных проходов {@code gaps} (z → верх земли).
     */
    private static PlotPlanner.Terrain wall(IntBinaryOperator gaps) {
        return new PlotPlanner.Terrain() {
            @Override public PlotPlanner.Column column(int x, int z) {
                if (x != WALL) return new PlotPlanner.Column(GROUND, false);
                int ground = gaps.applyAsInt(x, z);
                return ground < 0 ? new PlotPlanner.Column(GROUND, true) : new PlotPlanner.Column(ground, false);
            }

            @Override public int maxY() { return 319; }
        };
    }

    private static RoadPlanner.Search search(PlotPlanner.Terrain terrain) {
        // Дуга старта 0: путь начинается ровно на оси X, поэтому результат не зависит от угла.
        var settings = new RoadPlanner.Settings(1, 60000, 0, 32);
        var search = RoadPlanner.start(new RoadPlanner.Request(0, 0, 6, 50, 0, 6, List.of(), settings), terrain);
        search.step(60000);
        return search;
    }

    @Test void flatTerrainHasNoPits() {
        var search = search(wall((x, z) -> z == 0 ? GROUND : -1));
        assertEquals(RoadPlanner.Status.FOUND, search.status());
        assertTrue(search.pits().isEmpty());
    }

    @Test void onlyGapIsAPitOfOneBlock() {
        var search = search(wall((x, z) -> z == 0 ? GROUND - 1 : -1));
        assertEquals(RoadPlanner.Status.FOUND, search.status());
        var path = search.path();
        var pits = search.pits();
        assertEquals(1, pits.cardinality(), "The single pit of the wall must be on the path");
        int index = pits.nextSetBit(0);
        assertEquals(new Cell(WALL, GROUND - 1, 0), path.get(index));
        assertEquals(GROUND, path.get(index - 1).y());
        assertEquals(GROUND, path.get(index + 1).y());
    }

    @Test void pitDeeperThanOneBlockIsForbidden() {
        var search = search(wall((x, z) -> z == 0 ? GROUND - 2 : -1));
        assertEquals(RoadPlanner.Status.NO_PATH, search.status());
        assertTrue(search.path().isEmpty());
    }

    @Test void shortDetourBeatsThePit() {
        // Яма на оси и ровный проход на 2 блока в сторону: обход дешевле засыпки.
        var search = search(wall((x, z) -> z == 0 ? GROUND - 1 : z == 2 ? GROUND : -1));
        assertEquals(RoadPlanner.Status.FOUND, search.status());
        assertTrue(search.pits().isEmpty(), "A short detour must cost less than filling the pit");
        assertTrue(search.path().stream().anyMatch(cell -> cell.x() == WALL && cell.z() == 2));
    }

    @Test void longDetourLosesToThePit() {
        // Ровный проход далеко в стороне: обход дороже ямы.
        var search = search(wall((x, z) -> z == 0 ? GROUND - 1 : z == 12 ? GROUND : -1));
        assertEquals(RoadPlanner.Status.FOUND, search.status());
        assertEquals(1, search.pits().cardinality());
        assertTrue(search.path().stream().anyMatch(cell -> cell.x() == WALL && cell.z() == 0 && cell.y() == GROUND - 1));
    }

    @Test void stepDownIsNotAPit() {
        // Спуск на блок без подъёма: клетки ниже предыдущей, но не ниже следующей — не яма.
        var terrain = new PlotPlanner.Terrain() {
            @Override public PlotPlanner.Column column(int x, int z) { return new PlotPlanner.Column(x < 25 ? GROUND : GROUND - 1, false); }

            @Override public int maxY() { return 319; }
        };
        var search = search(terrain);
        assertEquals(RoadPlanner.Status.FOUND, search.status());
        assertTrue(search.pits().isEmpty());
    }

    @Test void existingStreetInADipIsNotFilled() {
        var terrain = new PlotPlanner.Terrain() {
            @Override public PlotPlanner.Column column(int x, int z) {
                if (x != WALL) return new PlotPlanner.Column(GROUND, false);
                return z == 0 ? new PlotPlanner.Column(GROUND - 1, false, true) : new PlotPlanner.Column(GROUND, true);
            }

            @Override public int maxY() { return 319; }
        };
        var search = search(terrain);
        assertEquals(RoadPlanner.Status.FOUND, search.status());
        assertTrue(search.pits().isEmpty(), "A finished street is walked as it is, not filled");
    }
}
