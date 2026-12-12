package net.aulcolonies.construction;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Путь дороги между двумя поселениями по сетке колонн мира, без классов Minecraft. Шаг — один блок по X или Z (полоса
 * шириной 1 без разрывов по углам), A* с ценой: шаг, перепад высоты на блок дороже, готовая улица дешевле. Запрещены
 * жидкость (вода не засыпается и не мостится — дорога обходит), перепад больше {@link Settings#maxClimb}, запретные объёмы
 * (дома, склады, структуры, контейнеры, защищённые блоки, зоны игрока; объёмы улиц {@link PlotPlanner.Kind#ROAD} не
 * мешают), незагруженные колонны и клетки внутри своей территории глубже края.
 *
 * <p>Яма — клетка пути ровно на один блок ниже и предыдущей, и следующей клетки пути: через неё путь пройти может, но с
 * дополнительной ценой {@link #PIT} (строитель засыпает её землёй со склада, {@link Search#pits}). Яма глубже блока даёт
 * перепад больше {@link Settings#maxClimb} и остаётся запретом.
 *
 * <p>Старт — колонны на краю своей территории в дуге {@link Settings#startArc} градусов в сторону соседа; цель — первая
 * колонна внутри территории соседа. Поиск ограничен рамкой вокруг обеих территорий и бюджетом раскрытых узлов
 * {@link Settings#maxNodes}; {@link Search#step} продолжает его порциями, поэтому вызывающий делит работу по тикам.
 */
public final class RoadPlanner {
    private RoadPlanner() {}

    /** Цена шага по ровной земле; перепад на блок прибавляет {@link #CLIMB}, готовая улица стоит {@link #STREET}. */
    static final int STEP = 10;
    static final int CLIMB = 10;
    static final int STREET = 6;
    /** Надбавка за яму глубиной в блок (сверх шагов и перепадов): засыпка тратит землю со склада и время строителя. */
    static final int PIT = 30;

    /**
     * @param maxClimb  наибольший перепад высоты между соседними клетками (житель перешагивает один блок)
     * @param maxNodes  бюджет раскрытых узлов на весь поиск
     * @param startArc  полуширина дуги стартовых колонн на краю своей территории, градусы
     * @param margin    запас рамки поиска вокруг обеих территорий, блоки
     */
    public record Settings(int maxClimb, int maxNodes, int startArc, int margin) {
        public static final Settings DEFAULT = new Settings(1, 60000, 60, 32);

        public Settings {
            if (maxClimb < 0 || maxNodes < 1 || startArc < 0 || startArc > 180 || margin < 0) {
                throw new IllegalArgumentException("Invalid road settings");
            }
        }
    }

    /** Дорога от края территории {@code from} к краю территории {@code to}. */
    public record Request(int fromX, int fromZ, int fromRadius, int toX, int toZ, int toRadius, List<PlotPlanner.Area> forbidden,
                          Settings settings) {
        public Request {
            if (fromRadius <= 0 || toRadius <= 0) throw new IllegalArgumentException("Territory radius must be positive");
            forbidden = List.copyOf(forbidden);
            Objects.requireNonNull(settings, "settings");
        }
    }

    public enum Status { RUNNING, FOUND, NO_PATH, EXHAUSTED }

    public static Search start(Request request, PlotPlanner.Terrain terrain) {
        return new Search(request, terrain);
    }

    private record Node(int x, int z, int g, double f) {}

    private static final Comparator<Node> ORDER = Comparator.comparingDouble(Node::f).thenComparingInt(Node::x).thenComparingInt(Node::z);

    /** Поиск, который продолжается порциями; не потокобезопасен. */
    public static final class Search {
        private final Request request;
        private final PlotPlanner.Terrain terrain;
        private final Map<Long, List<PlotPlanner.Area>> buckets = new HashMap<>();
        private final Map<Long, PlotPlanner.Column> columns = new HashMap<>();
        private final Set<Long> unloaded = new HashSet<>();
        private final Map<Long, Integer> best = new HashMap<>();
        private final Map<Long, Long> parent = new HashMap<>();
        private final Set<Long> closed = new HashSet<>();
        private final PriorityQueue<Node> open = new PriorityQueue<>(ORDER);
        private final int minX, minZ, maxX, maxZ;
        private Status status = Status.RUNNING;
        private List<Cell> path = List.of();
        private BitSet pits = new BitSet();
        private int explored;

        private Search(Request request, PlotPlanner.Terrain terrain) {
            this.request = request;
            this.terrain = Objects.requireNonNull(terrain, "terrain");
            int margin = request.settings().margin();
            minX = Math.min(request.fromX() - request.fromRadius(), request.toX() - request.toRadius()) - margin;
            maxX = Math.max(request.fromX() + request.fromRadius(), request.toX() + request.toRadius()) + margin;
            minZ = Math.min(request.fromZ() - request.fromRadius(), request.toZ() - request.toRadius()) - margin;
            maxZ = Math.max(request.fromZ() + request.fromRadius(), request.toZ() + request.toRadius()) + margin;
            for (var area : request.forbidden()) {
                if (area.kind() == PlotPlanner.Kind.ROAD || area.maxX() < minX || area.minX() > maxX || area.maxZ() < minZ || area.minZ() > maxZ) continue;
                for (int cz = Math.max(area.minZ(), minZ) >> 4; cz <= Math.min(area.maxZ(), maxZ) >> 4; cz++) {
                    for (int cx = Math.max(area.minX(), minX) >> 4; cx <= Math.min(area.maxX(), maxX) >> 4; cx++) {
                        buckets.computeIfAbsent(key(cx, cz), ignored -> new ArrayList<>()).add(area);
                    }
                }
            }
            seed();
        }

        public Status status() { return status; }

        /** Клетки дороги от края своей территории до первой клетки территории соседа; Y — верхний блок земли. */
        public List<Cell> path() { return path; }

        /**
         * Номера клеток {@link #path} — ям глубиной в блок: клетка ниже и предыдущей, и следующей. Её Y — верх дна ямы;
         * засыпанная клетка — блок над ним.
         */
        public BitSet pits() { return (BitSet) pits.clone(); }

        public boolean bridge(Cell cell) { return columns.get(key(cell.x(), cell.z())).bridge(); }

        public int explored() { return explored; }

        /** Незагруженных колонн встречено: причина, если путь не найден. */
        public int unloaded() { return unloaded.size(); }

        /** Раскрывает не больше {@code nodes} узлов; возвращает состояние поиска. */
        public Status step(int nodes) {
            for (int left = nodes; left > 0 && status == Status.RUNNING; left--) {
                if (open.isEmpty()) { status = Status.NO_PATH; break; }
                if (explored >= request.settings().maxNodes()) { status = Status.EXHAUSTED; break; }
                var node = open.poll();
                long key = key(node.x(), node.z());
                if (!closed.add(key) || best.getOrDefault(key, Integer.MAX_VALUE) < node.g()) continue;
                explored++;
                if (!columns.get(key).bridge() && goal(node.x(), node.z())) {
                    path = trace(key);
                    markPits();
                    status = Status.FOUND;
                    break;
                }
                int ground = columns.get(key).ground();
                expand(node, ground, 1, 0);
                expand(node, ground, -1, 0);
                expand(node, ground, 0, 1);
                expand(node, ground, 0, -1);
            }
            return status;
        }

        private void seed() {
            double base = Math.atan2(request.toZ() - request.fromZ(), request.toX() - request.fromX());
            double arc = Math.toRadians(request.settings().startArc());
            int radius = request.fromRadius();
            double step = 1.0 / radius;
            var seen = new HashSet<Long>();
            for (double offset = -arc; offset <= arc + 1e-9; offset += step) {
                int x = request.fromX() + (int) Math.round(Math.cos(base + offset) * radius);
                int z = request.fromZ() + (int) Math.round(Math.sin(base + offset) * radius);
                long key = key(x, z);
                if (!seen.add(key) || column(x, z) == null || columns.get(key).bridge() || !open(x, z)) continue;
                int h = heuristic(x, z);
                best.put(key, 0);
                open.add(new Node(x, z, 0, h));
            }
            if (open.isEmpty()) status = Status.NO_PATH;
        }

        private void expand(Node from, int ground, int dx, int dz) {
            int x = from.x() + dx, z = from.z() + dz;
            if (x < minX || x > maxX || z < minZ || z > maxZ) return;
            long key = key(x, z);
            if (closed.contains(key)) return;
            var column = column(x, z);
            if (column == null || !open(x, z)) return;
            int climb = Math.abs(column.ground() - ground);
            if (climb > request.settings().maxClimb()) return;
            // Яма: текущая клетка на блок ниже своей предыдущей и на блок ниже следующей (готовая улица не засыпается).
            Long before = parent.get(key(from.x(), from.z()));
            boolean pit = before != null && !columns.get(key(from.x(), from.z())).road()
                    && ground == columns.get(before).ground() - 1 && column.ground() == ground + 1;
            int g = from.g() + (column.bridge() ? 3 * STEP : column.road() ? STREET : STEP) + climb * CLIMB + (pit ? PIT : 0);
            if (g >= best.getOrDefault(key, Integer.MAX_VALUE)) return;
            best.put(key, g);
            parent.put(key, key(from.x(), from.z()));
            open.add(new Node(x, z, g, g + heuristic(x, z)));
        }

        /** Колонна проходима: не жидкость, не запретный объём, не глубже края своей территории. */
        private boolean open(int x, int z) {
            var column = columns.get(key(x, z));
            if (column == null || column.liquid()) return false;
            if (distanceSq(x, z, request.fromX(), request.fromZ()) < (long) (request.fromRadius() - 1) * (request.fromRadius() - 1)) return false;
            var areas = buckets.get(key(x >> 4, z >> 4));
            if (areas != null) for (var area : areas) if (area.containsXZ(x, z)) return false;
            return true;
        }

        private PlotPlanner.Column column(int x, int z) {
            long key = key(x, z);
            if (unloaded.contains(key)) return null;
            var column = columns.get(key);
            if (column != null) return column;
            column = terrain.column(x, z);
            if (column == null) unloaded.add(key);
            else columns.put(key, column);
            return column;
        }

        private boolean goal(int x, int z) {
            return distanceSq(x, z, request.toX(), request.toZ()) <= (long) request.toRadius() * request.toRadius();
        }

        /** Расстояние до края территории соседа в цене ровного шага. */
        private int heuristic(int x, int z) {
            double distance = Math.sqrt(distanceSq(x, z, request.toX(), request.toZ())) - request.toRadius();
            return (int) Math.max(0, Math.round(distance * STEP));
        }

        private void markPits() {
            pits = new BitSet();
            for (int i = 1; i < path.size() - 1; i++) {
                var cell = path.get(i);
                if (columns.get(key(cell.x(), cell.z())).road()) continue;
                if (cell.y() == path.get(i - 1).y() - 1 && cell.y() == path.get(i + 1).y() - 1) pits.set(i);
            }
        }

        private List<Cell> trace(long end) {
            var result = new ArrayList<Cell>();
            Long key = end;
            while (key != null) {
                int x = (int) (key >> 32), z = (int) (long) key;
                result.add(new Cell(x, columns.get(key).ground(), z));
                key = parent.get(key);
            }
            Collections.reverse(result);
            return List.copyOf(result);
        }
    }

    private static long distanceSq(int x, int z, int cx, int cz) {
        long dx = x - cx, dz = z - cz;
        return dx * dx + dz * dz;
    }

    private static long key(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }
}
