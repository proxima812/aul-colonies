package net.aulcolonies.construction;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Детерминированный выбор участка под чертёж на круглой территории поселения, без Minecraft-мира.
 * Кандидаты перебираются кольцами от центра (шаг сетки — параметр), для каждой точки — преобразования в заданном порядке.
 * Первый кандидат, прошедший дешёвые запреты, рельеф, проход к дороге и окончательную проверку вызывающего, выбирается.
 * Точка установки — северо-западный нижний угол, как в {@link BlueprintTransform}; её высота — минимальная поверхность
 * под участком: нижний слой чертежа (фундамент) заменяет верхний слой грунта.
 */
public final class PlotPlanner {
    private PlotPlanner() {}

    /** Колонна мира: Y верхнего непрозрачного для движения блока (без листвы и заменяемых растений) и признак жидкости над ним. */
    public record Column(int ground, boolean liquid) {}

    public interface Terrain {
        /** {@code null} — колонна недоступна (чанк не загружен); загружать её нельзя. */
        Column column(int x, int z);
        /** Наибольший Y, на который ещё можно поставить блок. */
        int maxY();
    }

    /** Источник запрета. Для домов, дорог, складов и неизвестных структур важна только проекция XZ. */
    public enum Kind { HOUSE, ROAD, WAREHOUSE, STRUCTURE, CONTAINER, PROTECTED }

    /** Запретный объём, границы включительно. */
    public record Area(Kind kind, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        public Area {
            Objects.requireNonNull(kind, "kind");
            if (minX > maxX || minY > maxY || minZ > maxZ) throw new IllegalArgumentException("Invalid area");
        }
        public static Area block(Kind kind, int x, int y, int z) { return new Area(kind, x, y, z, x, y, z); }
        boolean intersectsXZ(int x0, int z0, int x1, int z1, int margin) {
            return minX - margin <= x1 && maxX + margin >= x0 && minZ - margin <= z1 && maxZ + margin >= z0;
        }
        boolean containsXZ(int x, int z) { return minX <= x && x <= maxX && minZ <= z && z <= maxZ; }
    }

    /** Вход: клетка двери (нижняя половина) и соседняя клетка снаружи, в локальных координатах чертежа. */
    public record Entrance(Cell door, Cell outside) {
        public Entrance {
            if (Math.abs(door.x() - outside.x()) + Math.abs(door.z() - outside.z()) != 1 || door.y() != outside.y()) {
                throw new IllegalArgumentException("Outside cell must be a horizontal neighbour of the door");
            }
        }
    }

    public record Footprint(int sizeX, int sizeY, int sizeZ, Optional<Entrance> entrance) {
        public Footprint {
            Blueprint.checkSize("footprint", sizeX, sizeY, sizeZ);
            Objects.requireNonNull(entrance, "entrance");
        }

        /** Размеры и первая нижняя половина двери, чья соседняя клетка снаружи лежит за пределами чертежа. */
        public static Footprint of(Blueprint blueprint) {
            for (int y = 0; y < blueprint.sizeY(); y++) for (int z = 0; z < blueprint.sizeZ(); z++) for (int x = 0; x < blueprint.sizeX(); x++) {
                var spec = blueprint.blockAt(x, y, z);
                if (!spec.id().endsWith("_door") || !"lower".equals(spec.properties().get("half"))) continue;
                // Сторона, куда смотрит ванильная дверь, обращена внутрь постройки: снаружи — противоположная клетка.
                var outside = switch (spec.properties().getOrDefault("facing", "")) {
                    case "north" -> new Cell(x, y, z + 1);
                    case "south" -> new Cell(x, y, z - 1);
                    case "west" -> new Cell(x + 1, y, z);
                    case "east" -> new Cell(x - 1, y, z);
                    default -> null;
                };
                if (outside != null && (outside.x() < 0 || outside.z() < 0 || outside.x() >= blueprint.sizeX() || outside.z() >= blueprint.sizeZ())) {
                    return new Footprint(blueprint.sizeX(), blueprint.sizeY(), blueprint.sizeZ(), Optional.of(new Entrance(new Cell(x, y, z), outside)));
                }
            }
            return new Footprint(blueprint.sizeX(), blueprint.sizeY(), blueprint.sizeZ(), Optional.empty());
        }
    }

    /**
     * @param maxHeightDelta наибольший перепад поверхности под участком
     * @param houseClearance отступ от домов, складов и неизвестных структур по горизонтали
     * @param roadClearance отступ от рамок дорог по горизонтали
     * @param roadReach наибольшее число шагов от клетки перед дверью до рамки дороги по прямой
     * @param step шаг сетки кандидатов
     */
    public record Settings(int maxHeightDelta, int houseClearance, int roadClearance, int roadReach, int step,
                           int maxCandidates, int maxColumns, int maxSiteChecks) {
        public static final Settings DEFAULT = new Settings(2, 2, 1, 8, 2, 8192, 4096, 32);
        public Settings {
            if (maxHeightDelta < 0 || houseClearance < 0 || roadClearance < 0 || roadReach < 0 || step < 1
                    || maxCandidates < 1 || maxColumns < 1 || maxSiteChecks < 1) throw new IllegalArgumentException("Invalid plot settings");
        }
        public Settings withBudget(int candidates, int columns, int siteChecks) {
            return new Settings(maxHeightDelta, houseClearance, roadClearance, roadReach, step, candidates, columns, siteChecks);
        }
    }

    public record Request(Footprint footprint, List<BlueprintTransform> transforms, int centerX, int centerZ, int radius,
                          List<Area> forbidden, Settings settings) {
        private static final Comparator<Area> ORDER = Comparator.comparing(Area::kind).thenComparingInt(Area::minX)
                .thenComparingInt(Area::minZ).thenComparingInt(Area::minY).thenComparingInt(Area::maxX)
                .thenComparingInt(Area::maxZ).thenComparingInt(Area::maxY);
        public Request {
            Objects.requireNonNull(footprint, "footprint");
            Objects.requireNonNull(settings, "settings");
            transforms = List.copyOf(new LinkedHashSet<>(transforms));
            if (transforms.isEmpty()) throw new IllegalArgumentException("At least one transform is required");
            if (radius < 1 || radius > 4096) throw new IllegalArgumentException("Territory radius must be 1..4096");
            // Порядок источников не влияет на выбор: список нормализуется.
            forbidden = forbidden.stream().distinct().sorted(ORDER).toList();
        }
    }

    public enum Reason { OUTSIDE_TERRITORY, HOUSE, ROAD, WAREHOUSE, STRUCTURE, CONTAINER, PROTECTED, UNLOADED, LIQUID, SLOPE, HEIGHT,
        NO_ROAD_ACCESS, SITE_CHECK }

    /**
     * Выбранный участок. {@code x, y, z} — точка установки; {@code roadSteps} — шаги от клетки перед дверью до рамки дороги
     * ({@code -1}, если вход неизвестен или дорог в запретах нет).
     */
    public record Plot(BlueprintTransform transform, int x, int y, int z, int sizeX, int sizeY, int sizeZ,
                       long distanceSquared, int heightDelta, int roadSteps, Optional<Cell> entrance) {
        public int maxX() { return x + sizeX - 1; }
        public int maxZ() { return z + sizeZ - 1; }
    }

    /**
     * @param exhausted бюджет кандидатов, колонн или окончательных проверок исчерпан до выбора
     * @param roadsKnown в запретах есть дороги, и для чертежа известен вход: проход к дороге обязателен
     */
    public record Result(Optional<Plot> plot, Map<Reason, Integer> rejections, int candidates, int columns, int siteChecks,
                         boolean exhausted, boolean roadsKnown) {
        public Result {
            rejections = Map.copyOf(rejections);
        }
    }

    public static Result plan(Request request, Terrain terrain, Predicate<Plot> finalCheck) {
        return new Work(request, terrain, finalCheck).run();
    }

    /** Смещения сетки в круге радиуса {@code radius} по возрастанию расстояния, затем z, затем x. */
    static List<int[]> rings(int radius, int step) {
        var offsets = new ArrayList<int[]>();
        int limit = radius / step * step;
        for (int dz = -limit; dz <= limit; dz += step) for (int dx = -limit; dx <= limit; dx += step) {
            if ((long) dx * dx + (long) dz * dz <= (long) radius * radius) offsets.add(new int[]{dx, dz});
        }
        offsets.sort(Comparator.comparingLong((int[] o) -> (long) o[0] * o[0] + (long) o[1] * o[1])
                .thenComparingInt(o -> o[1]).thenComparingInt(o -> o[0]));
        return offsets;
    }

    private static final class BudgetExceeded extends RuntimeException {
        private BudgetExceeded() { super(null, null, false, false); }
    }

    private record Key(int x, int z) {}

    private static final class Work {
        private static final Column MISSING = new Column(Integer.MIN_VALUE, false);
        private final Request request;
        private final Settings settings;
        private final Terrain terrain;
        private final Predicate<Plot> finalCheck;
        private final Map<Key, Column> columns = new HashMap<>();
        private final Map<Reason, Integer> rejections = new EnumMap<>(Reason.class);
        private final List<Area> roads;
        private final List<Area> rigid;
        private final List<Area> blocks;
        private final boolean roadsKnown;
        private int candidates;
        private int siteChecks;

        private Work(Request request, Terrain terrain, Predicate<Plot> finalCheck) {
            this.request = request;
            this.settings = request.settings();
            this.terrain = Objects.requireNonNull(terrain, "terrain");
            this.finalCheck = Objects.requireNonNull(finalCheck, "finalCheck");
            this.roads = request.forbidden().stream().filter(area -> area.kind() == Kind.ROAD).toList();
            this.rigid = request.forbidden().stream().filter(area -> area.kind() == Kind.HOUSE || area.kind() == Kind.WAREHOUSE
                    || area.kind() == Kind.STRUCTURE).toList();
            this.blocks = request.forbidden().stream().filter(area -> area.kind() == Kind.CONTAINER || area.kind() == Kind.PROTECTED).toList();
            this.roadsKnown = !roads.isEmpty() && request.footprint().entrance().isPresent();
        }

        private Result result(Optional<Plot> plot, boolean exhausted) {
            return new Result(plot, rejections, candidates, columns.size(), siteChecks, exhausted, roadsKnown);
        }

        private Result run() {
            try {
                for (var offset : rings(request.radius(), settings.step())) {
                    for (var transform : request.transforms()) {
                        if (candidates >= settings.maxCandidates()) return result(Optional.empty(), true);
                        candidates++;
                        var plot = evaluate(offset[0], offset[1], transform);
                        if (plot == null) continue;
                        if (siteChecks >= settings.maxSiteChecks()) return result(Optional.empty(), true);
                        siteChecks++;
                        if (finalCheck.test(plot)) return result(Optional.of(plot), false);
                        reject(Reason.SITE_CHECK);
                    }
                }
            } catch (BudgetExceeded exceeded) {
                return result(Optional.empty(), true);
            }
            return result(Optional.empty(), false);
        }

        private void reject(Reason reason) { rejections.merge(reason, 1, Integer::sum); }

        private Column column(int x, int z) {
            var key = new Key(x, z);
            var cached = columns.get(key);
            if (cached != null) return cached == MISSING ? null : cached;
            if (columns.size() >= settings.maxColumns()) throw new BudgetExceeded();
            var column = terrain.column(x, z);
            columns.put(key, column == null ? MISSING : column);
            return column;
        }

        private Plot evaluate(int dx, int dz, BlueprintTransform transform) {
            var footprint = request.footprint();
            int sizeX = transform.turns() % 2 == 0 ? footprint.sizeX() : footprint.sizeZ();
            int sizeZ = transform.turns() % 2 == 0 ? footprint.sizeZ() : footprint.sizeX();
            int x0 = request.centerX() + dx - sizeX / 2, z0 = request.centerZ() + dz - sizeZ / 2;
            int x1 = x0 + sizeX - 1, z1 = z0 + sizeZ - 1;
            long distance = (long) dx * dx + (long) dz * dz;
            if (!inside(x0, z0) || !inside(x1, z0) || !inside(x0, z1) || !inside(x1, z1)) { reject(Reason.OUTSIDE_TERRITORY); return null; }
            for (var area : request.forbidden()) {
                int margin = switch (area.kind()) {
                    case HOUSE, WAREHOUSE, STRUCTURE -> settings.houseClearance();
                    case ROAD -> settings.roadClearance();
                    case CONTAINER, PROTECTED -> -1;
                };
                if (margin >= 0 && area.intersectsXZ(x0, z0, x1, z1, margin)) { reject(Reason.valueOf(area.kind().name())); return null; }
            }
            int minimum = Integer.MAX_VALUE, maximum = Integer.MIN_VALUE;
            for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) {
                var column = column(x, z);
                if (column == null) { reject(Reason.UNLOADED); return null; }
                if (column.liquid()) { reject(Reason.LIQUID); return null; }
                minimum = Math.min(minimum, column.ground());
                maximum = Math.max(maximum, column.ground());
                if ((long) maximum - minimum > settings.maxHeightDelta()) { reject(Reason.SLOPE); return null; }
            }
            int y = minimum;
            if ((long) y + footprint.sizeY() - 1 > terrain.maxY()) { reject(Reason.HEIGHT); return null; }
            // Контейнеры и защищённые блоки мешают только внутри объёма постройки и в слое опоры под ним.
            for (var area : blocks) {
                if (area.intersectsXZ(x0, z0, x1, z1, 0) && area.minY() <= y + footprint.sizeY() - 1 && area.maxY() >= y - 1) {
                    reject(Reason.valueOf(area.kind().name())); return null;
                }
            }
            Optional<Cell> entrance = Optional.empty();
            int roadSteps = -1;
            if (footprint.entrance().isPresent()) {
                var local = footprint.entrance().orElseThrow();
                var door = transform.apply(local.door(), footprint.sizeX(), footprint.sizeZ());
                var outside = transform.apply(local.outside(), footprint.sizeX(), footprint.sizeZ());
                entrance = Optional.of(new Cell(x0 + outside.x(), y + outside.y(), z0 + outside.z()));
                if (roadsKnown) {
                    roadSteps = walkToRoad(x0 + outside.x(), z0 + outside.z(), outside.x() - door.x(), outside.z() - door.z(),
                            y + local.door().y() - 1);
                    if (roadSteps < 0) { reject(Reason.NO_ROAD_ACCESS); return null; }
                }
            }
            return new Plot(transform, x0, y, z0, sizeX, footprint.sizeY(), sizeZ, distance, maximum - minimum, roadSteps, entrance);
        }

        /** Прямой проход от клетки перед дверью наружу: без жидкости, ступеньки не выше блока, не через дома и склады. */
        private int walkToRoad(int x, int z, int dirX, int dirZ, int floor) {
            int previous = floor;
            for (int step = 0; step <= settings.roadReach(); step++) {
                int cx = x + dirX * step, cz = z + dirZ * step;
                for (var area : rigid) if (area.containsXZ(cx, cz)) return -1;
                var column = column(cx, cz);
                if (column == null || column.liquid() || Math.abs((long) column.ground() - previous) > 1) return -1;
                previous = column.ground();
                for (var road : roads) if (road.containsXZ(cx, cz)) return step;
            }
            return -1;
        }

        private boolean inside(int x, int z) {
            long dx = (long) x - request.centerX(), dz = (long) z - request.centerZ();
            return dx * dx + dz * dz <= (long) request.radius() * request.radius();
        }
    }
}
